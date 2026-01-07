package com.example.voice.upload

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.*
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.work.WorkManager
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.WorkInfo
import com.example.voice.ui.components.VoiceTopAppBar
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.text.DecimalFormat
import kotlin.math.abs
import kotlin.math.max

/* ---------- design palette for the upload ui ---------- */
// these colors emphasize the upload action using the apps red token
// a slightly darker red is used for active actions and accents
// a light container is used to provide a subtle background for controls
private val UploadRed = Color(0xFFE53935)
private val UploadRedDark = Color(0xFFCC1F1A)
private val UploadRedContainer = mix(UploadRed, Color.White, 0.88f)

/* ---------- simple models ---------- */
// recstate describes the recorder ui lifecycle
// idle means no recording exists, recording means actively capturing audio
// paused means recording is paused and review means the user can play or publish
private enum class RecState { Idle, Recording, Paused, Review }

/* ---------- constants ---------- */
// maximum recording length enforced by the ui and recorder to keep memos short
// enforcing this in both ui and recorder protects against accidental long recordings
private const val MAX_MS = 15_000L // 15 seconds cap

/* workmanager unique work prefix so uploads can be observed and cancelled by doc id */
/* note: keep this in sync with MemoUploadWorker.UNIQUE_UPLOAD_PREFIX to avoid orphaned work */
const val UNIQUE_UPLOAD_PREFIX = "memo-upload-"   // shared with worker

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadScreen(innerPadding: PaddingValues = PaddingValues()) {
    val base = MaterialTheme.colorScheme

    // we create a "red-emphasis" scheme locally so the Upload screen feels action-oriented
    // this does not mutate global theme; it only wraps this screen subtree
    val redScheme = base.copy(
        primary = UploadRed,
        onPrimary = Color.White,
        primaryContainer = UploadRedContainer,
        onPrimaryContainer = UploadRedDark,
        secondary = UploadRed,
        onSecondary = Color.White,
        secondaryContainer = UploadRedContainer,
        onSecondaryContainer = UploadRedDark
    )

    MaterialTheme(colorScheme = redScheme) {
        val context = LocalContext.current
        val vm: UploadViewModel = viewModel()
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()

        // initialize WorkManager once for this screen
        // (the returned instance isn't used directly here, but ensures WorkManager is ready)
        remember { WorkManager.getInstance(context) }

        // permissions
        // request microphone permission at entry, update micGranted when user responds
        // we request only RECORD_AUDIO; storage is written to app cache dir so no storage permission is needed
        var micGranted by remember { mutableStateOf(false) }
        val permLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { res ->
            micGranted = res[Manifest.permission.RECORD_AUDIO] == true
        }
        LaunchedEffect(Unit) {
            permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
        }

        // ui state
        // state encapsulates the recorder lifecycle
        // ampLevel is a smoothed audio level 0 to 1 used for waveform rendering
        // elapsedMs is the visible recorded duration that increments while recording
        var state by remember { mutableStateOf(RecState.Idle) }
        var ampLevel by remember { mutableFloatStateOf(0f) }  // 0..1
        var elapsedMs by remember { mutableLongStateOf(0L) }
        var baseAccumulated by remember { mutableLongStateOf(0L) }
        var startTickMs by remember { mutableLongStateOf(0L) }
        var outputFile by remember { mutableStateOf<File?>(null) }

        // observe viewmodel state flows for title description and upload progress
        // these are the only persisted fields on this screen; everything else is ephemeral ui state
        val title by vm.title.collectAsState()
        val desc by vm.desc.collectAsState()
        val activeDocId by vm.activeDocId.collectAsState()
        val workProgress by vm.workProgress.collectAsState()
        val workState by vm.workState.collectAsState()

        // react to background upload completion/failure
        // this gives immediate feedback and clears the active upload id so we don't show stale progress
        LaunchedEffect(workState) {
            if (workState == null) return@LaunchedEffect
            if (workState == androidx.work.WorkInfo.State.FAILED) {
                scope.launch { snackbar.showSnackbar("Upload failed") }
                vm.clearActiveUpload()
            } else if (workState == androidx.work.WorkInfo.State.SUCCEEDED) {
                scope.launch { snackbar.showSnackbar("Upload finished") }
                vm.clearActiveUpload()
            }
        }

        // recorder implementation selection
        // prefer aac m4a path for small files and wide device compatibility
        // recorder exposes a simple interface so the ui can start pause resume and stop
        // note: the WAV recorder exists for troubleshooting / future export use, but ui currently uses AAC
        val recorder = remember {
            Recorder.AacM4a(context) { msg ->
                scope.launch { snackbar.showSnackbar(msg) }
            }
        }
        // always stop on dispose so we don't leave a mic session open if user navigates away mid-recording
        DisposableEffect(recorder) {
            onDispose { runCatching { recorder.stop() } }
        }

        // preview player state, used during review mode to play back the recording
        // MediaPlayer is used for simplicity; ExoPlayer is overkill for local temp playback here
        var player by remember { mutableStateOf<MediaPlayer?>(null) }
        var playReady by remember { mutableStateOf(false) }
        var playing by remember { mutableStateOf(false) }
        var playPosMs by remember { mutableLongStateOf(0L) }
        var playDurMs by remember { mutableLongStateOf(1L) }

        // waveform history holds recent amplitude samples for visualization
        // max wave points limits memory and keeps the visualization performant
        val waveHistory = remember { mutableStateListOf<Float>() }
        val maxWavePoints = 128

        /* ----- helpers ----- */

        // helper to stop recording and move to review state
        // stop() should finalize the file and release mic resources in the recorder implementation
        fun stopRecording() {
            recorder.stop()
            state = RecState.Review
        }

        fun startRecording() {
            // reset player state to avoid playing an old recording while capturing a new one
            player?.release()
            player = null
            playReady = false
            playing = false
            playPosMs = 0L
            playDurMs = 1L

            // create a fresh file in cache dir; we do not reuse paths to avoid stale data
            val file = createOutputFile(context, false)

            // recorder.start returns boolean so the ui can fail gracefully without crashing
            val started = recorder.start(file)
            if (started) {
                outputFile = file
                baseAccumulated = 0L
                elapsedMs = 0L
                waveHistory.clear()
                state = RecState.Recording
            } else {
                // best effort cleanup if recorder failed after file creation
                file.delete()
                scope.launch { snackbar.showSnackbar("Couldn’t start recorder.") }
            }
        }

        // pause recording keeps the partial audio on disk and allows resume
        // elapsedMs continues from baseAccumulated when resumed
        fun pauseRecording() {
            runCatching { recorder.pause() }
            baseAccumulated = elapsedMs
            state = RecState.Paused
        }

        fun resumeRecording() {
            runCatching { recorder.resume() }
            state = RecState.Recording
        }

        // delete recording clears temporary files and resets ui state
        // cancel() is used to discard recorder state immediately (even if mid-write)
        fun deleteRecording() {
            recorder.cancel()
            outputFile?.delete()
            outputFile = null
            ampLevel = 0f
            elapsedMs = 0L
            baseAccumulated = 0L
            waveHistory.clear()
            state = RecState.Idle

            // also clear preview player state
            player?.release()
            player = null
            playReady = false
            playing = false
            playPosMs = 0L
            playDurMs = 1L
        }

        // toggle preview playback when reviewing the recorded file
        // playback is only meaningful in Review state, but we keep the helper generic
        fun togglePlay() {
            val mp = player ?: return
            if (playing) {
                runCatching { mp.pause() }
                playing = false
            } else {
                runCatching { mp.start() }
                playing = true
            }
        }

        // seek preview player to a fraction between 0 and 1 of the track length
        // slider operates on fraction to avoid depending on exact duration formatting logic
        fun seekToFraction(f: Float) {
            val mp = player ?: return
            val pos = (playDurMs * f.coerceIn(0f, 1f)).toInt()
            runCatching { mp.seekTo(pos) }
            playPosMs = pos.toLong()
        }

        // publish in background by enqueuing a workmanager task
        // this keeps the upload running even if the user leaves the app
        fun publishInBackground() {
            val file = outputFile
            if (file == null || !file.exists()) {
                scope.launch { snackbar.showSnackbar("No recording to publish.") }
                return
            }
            if (elapsedMs <= 0L) {
                scope.launch { snackbar.showSnackbar("Recording is empty.") }
                return
            }

            // Enqueue background upload
            // viewmodel is responsible for converting this into MemoUploadWorker.enqueue and observing progress
            vm.enqueueUpload(
                filePath = file.absolutePath,
                durationMs = elapsedMs,
                isWav = false,
                isPublic = true
            )

            // move to Idle to avoid accidental re-use of the same file handle
            // the file will be deleted by the worker in finally{}; we also drop our reference immediately
            state = RecState.Idle
            outputFile = null

            scope.launch { snackbar.showSnackbar("Uploading in background… you can leave this page.") }
        }

        // poll audio level and update elapsed ms while recording
        // auto stop when reaching maximum length to enforce short memo constraint
        // we use SystemClock.elapsedRealtime so time is monotonic and not affected by wall-clock changes
        LaunchedEffect(state) {
            if (state == RecState.Recording) {
                startTickMs = SystemClock.elapsedRealtime()
                while (state == RecState.Recording) {
                    ampLevel = recorder.level01()
                    elapsedMs = baseAccumulated + (SystemClock.elapsedRealtime() - startTickMs)

                    // append sample and keep list bounded to avoid unbounded memory growth
                    waveHistory += ampLevel.coerceIn(0f, 1f)
                    if (waveHistory.size > maxWavePoints) {
                        repeat(waveHistory.size - maxWavePoints) { waveHistory.removeAt(0) }
                    }

                    // enforce max duration; stopRecording() transitions to Review
                    if (elapsedMs >= MAX_MS) stopRecording()

                    delay(60)
                }
            }
        }

        // while paused, let the waveform visualization gently decay so ui looks natural
        // this is purely cosmetic and does not affect audio data
        LaunchedEffect(state) {
            if (state == RecState.Paused) {
                repeat(10) {
                    waveHistory += (ampLevel * 0.6f).coerceIn(0f, 1f)
                    if (waveHistory.size > maxWavePoints) waveHistory.removeAt(0)
                    delay(70)
                }
            }
        }

        // update preview position while media player is playing
        // polling avoids needing a handler/callback and is "good enough" for short clips
        LaunchedEffect(playing, player) {
            while (playing && player != null) {
                playPosMs = runCatching { player!!.currentPosition.toLong() }.getOrDefault(0L)
                delay(80)
            }
        }

        // load media player when entering review mode
        // prepare() is synchronous; with small cached files this is fine and keeps logic simple
        LaunchedEffect(state, outputFile) {
            if (state == RecState.Review && outputFile?.exists() == true) {
                player?.release()

                val mp = MediaPlayer()
                mp.setDataSource(outputFile!!.absolutePath)
                mp.prepare()

                // completion resets the playing flag and pins pos to end for slider accuracy
                mp.setOnCompletionListener {
                    playing = false
                    playPosMs = mp.duration.toLong()
                }

                player = mp
                playDurMs = mp.duration.toLong().coerceAtLeast(1L)
                playPosMs = 0L
                playReady = true
                playing = false
            }
        }

        // always release player on screen dispose to avoid leaking audio focus/resources
        DisposableEffect(Unit) {
            onDispose {
                player?.release()
                player = null
            }
        }

        /* ---------- centered layout ---------- */
        val bg = Brush.verticalGradient(
            listOf(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.14f),
                MaterialTheme.colorScheme.surface
            )
        )

        Scaffold(
            topBar = {
                VoiceTopAppBar(
                    title = "Upload",
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(containerColor = Color.Transparent),
                    titleContent = {
                        Text("Upload")

                        // live indicator while recording so the user can't miss the active mic state
                        if (state == RecState.Recording) {
                            Spacer(Modifier.width(10.dp))
                            Box(
                                Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary)
                            )
                        }
                    }
                )
            },
            snackbarHost = { SnackbarHost(snackbar) }
        ) { pad ->
            Box(
                Modifier
                    .fillMaxSize()
                    .background(bg)
                    .padding(pad)
                    .padding(innerPadding)
            ) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(Modifier.height(16.dp))

                    Column(
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // card 1 memo visualizer and timeline
                        // shows waveform progress and a scrubber in review mode
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(22.dp),
                            tonalElevation = 2.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        when (state) {
                                            RecState.Recording -> "Recording…"
                                            RecState.Paused -> "Paused"
                                            RecState.Review -> "Review your memo"
                                            RecState.Idle -> "Record a voice memo"
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text(
                                            formatMs(elapsedMs),
                                            style = MaterialTheme.typography.headlineSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                        Text(
                                            "Max 00:15",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        )
                                    }
                                }

                                // render the collected waveform history so the user can see audio levels
                                VoiceWaveform(
                                    history = waveHistory,
                                    accent = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(72.dp)
                                )

                                // progress is based on elapsedMs, not file size, so it stays stable across encoders
                                LinearProgressIndicator(
                                    progress = { (elapsedMs.toFloat() / MAX_MS.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                    trackColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.12f),
                                    color = MaterialTheme.colorScheme.primary
                                )

                                // display approximate file size to give user feedback about recording size
                                // size is read directly from disk; for tiny files this is effectively free
                                val sizeKb = outputFile?.let {
                                    DecimalFormat("#,###").format((it.length() / 1024L))
                                } ?: "0"
                                Text(
                                    "$sizeKb KB • AAC",
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.75f),
                                    style = MaterialTheme.typography.bodySmall
                                )

                                if (state == RecState.Review && outputFile?.exists() == true && playReady) {
                                    Spacer(Modifier.height(4.dp))
                                    val fraction =
                                        (playPosMs.toFloat() / playDurMs.toFloat()).coerceIn(0f, 1f)

                                    // slider is interactive; it seeks immediately to keep control feeling responsive
                                    Slider(
                                        value = fraction,
                                        onValueChange = { seekToFraction(it) },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            formatMs(playPosMs),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.9f)
                                        )
                                        Text(
                                            formatMs(playDurMs),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.9f)
                                        )
                                    }
                                }
                            }
                        }

                        // card 2 record control area with large action button and secondary actions
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(22.dp),
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                ControlsRow(
                                    state = state,
                                    micGranted = micGranted,
                                    elapsed = elapsedMs,
                                    onRecord = ::startRecording,
                                    onPause = ::pauseRecording,
                                    onResume = ::resumeRecording,
                                    onStop = ::stopRecording,
                                    onDelete = ::deleteRecording,
                                    playReady = playReady,
                                    playing = playing,
                                    onTogglePlay = { togglePlay() }
                                )
                            }
                        }

                        // card 3 metadata and publish controls
                        // show upload progress when a background upload is active for the current doc id
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(22.dp),
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                Modifier.padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(
                                    Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = title,
                                        onValueChange = { vm.setTitle(it) },
                                        label = { Text("Title") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = desc,
                                        onValueChange = { vm.setDesc(it) },
                                        label = { Text("Description (optional)") },
                                        minLines = 3,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }

                                // canPublish checks required ui conditions before allowing publish
                                // we intentionally require Review state so we never upload a file still being written
                                val canPublish = state == RecState.Review &&
                                        title.text.isNotBlank() &&
                                        outputFile?.exists() == true

                                val publishLabel = when {
                                    state != RecState.Review || outputFile?.exists() != true -> "Finish recording to publish"
                                    title.text.isBlank() -> "Add a title to publish"
                                    else -> "Publish"
                                }

                                Button(
                                    onClick = { if (canPublish) publishInBackground() },
                                    enabled = canPublish,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(publishLabel)
                                }

                                // background upload status (if an upload is active)
                                // we hide the row when finished/failed/cancelled because snackbars handle those outcomes
                                if (
                                    activeDocId != null && workState != null &&
                                    workState != WorkInfo.State.SUCCEEDED &&
                                    workState != WorkInfo.State.FAILED &&
                                    workState != WorkInfo.State.CANCELLED
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text("Uploading… $workProgress%", style = MaterialTheme.typography.bodyMedium)
                                        LinearProgressIndicator(
                                            progress = { (workProgress / 100f).coerceIn(0f, 1f) },
                                            modifier = Modifier.width(160.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }
}

/* -------------------- UI pieces -------------------- */

@Composable
private fun VoiceWaveform(
    history: List<Float>,
    accent: Color,
    modifier: Modifier = Modifier
) {
    // baseline provides a reference line, making small amplitudes still visually meaningful
    val baseLine = accent.copy(alpha = 0.25f)

    Canvas(modifier) {
        val w = size.width
        val h = size.height

        drawLine(
            color = baseLine,
            start = androidx.compose.ui.geometry.Offset(0f, h / 2f),
            end = androidx.compose.ui.geometry.Offset(w, h / 2f),
            strokeWidth = 2f
        )

        if (history.isEmpty()) return@Canvas

        // step spacing is derived from width and history length
        // coerceAtLeast keeps bars visible even when history is long
        val step = (w / (history.size.coerceAtLeast(1))).coerceAtLeast(3f)
        val half = h / 2f
        val maxBar = h * 0.42f
        val stroke = Stroke(width = step * 0.55f, cap = StrokeCap.Round)

        history.forEachIndexed { i, a0 ->
            val a = a0.coerceIn(0f, 1f)
            val x = i * step + step / 2f
            val bar = (a * maxBar).coerceAtLeast(2f)

            drawLine(
                color = accent,
                start = androidx.compose.ui.geometry.Offset(x, half - bar),
                end = androidx.compose.ui.geometry.Offset(x, half + bar),
                strokeWidth = stroke.width,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
private fun VisibilityChip(selected: Boolean, label: String, onClick: () -> Unit) {
    // small pill toggle used for future "public/private" UI variants
    // currently not wired into publishInBackground() which publishes public=true
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    ) {
        Text(label, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp))
    }
}

@Composable
private fun ControlsRow(
    state: RecState,
    micGranted: Boolean,
    elapsed: Long,
    onRecord: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit,
    playReady: Boolean = false,
    playing: Boolean = false,
    onTogglePlay: () -> Unit = {}
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        // Large centered circular record control with progress ring
        // the ring communicates time remaining without needing to read the timer
        when (state) {
            RecState.Idle -> {
                RecordButton(
                    icon = Icons.Filled.Mic,
                    label = "Record",
                    progress = 0f,
                    enabled = micGranted,
                    color = MaterialTheme.colorScheme.primary,
                    onClick = onRecord
                )
            }
            RecState.Recording -> {
                RecordButton(
                    icon = Icons.Filled.Pause,
                    label = "Pause",
                    progress = (elapsed.toFloat() / MAX_MS.toFloat()).coerceIn(0f, 1f),
                    enabled = true,
                    color = UploadRedDark,
                    onClick = onPause
                )
            }
            RecState.Paused -> {
                RecordButton(
                    icon = Icons.Filled.PlayArrow,
                    label = "Resume",
                    progress = (elapsed.toFloat() / MAX_MS.toFloat()).coerceIn(0f, 1f),
                    enabled = true,
                    color = MaterialTheme.colorScheme.primary,
                    onClick = onResume
                )

                // Extra caption under the resume button for clarity
                Spacer(Modifier.height(6.dp))
                Text(
                    "Resume recording",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            RecState.Review -> {
                RecordButton(
                    icon = Icons.Filled.Replay,
                    label = "Re-record",
                    progress = 0f,
                    enabled = true,
                    color = MaterialTheme.colorScheme.primary,
                    onClick = onDelete
                )
            }
        }

        // Secondary actions
        // stop finalizes the file and moves into Review; delete discards file and resets state
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            when (state) {
                RecState.Recording, RecState.Paused -> {
                    OutlinedButton(onClick = onStop) { Text("Stop") }
                    TextButton(onClick = onDelete) { Text("Delete") }
                }
                RecState.Idle -> {
                    // disabled placeholders keep layout stable across states
                    OutlinedButton(onClick = { /* disabled */ }, enabled = false) { Text("Stop") }
                    TextButton(onClick = { /* disabled */ }, enabled = false) { Text("Delete") }
                }
                RecState.Review -> {
                    // Playback control to quickly re-listen to the audio
                    // we gate by playReady so we don't crash if player isn't initialized yet
                    FilledTonalButton(onClick = { if (playReady) onTogglePlay() }) {
                        Text(if (playing) "Pause" else "Play")
                    }
                    OutlinedButton(onClick = onStop) { Text("Stop") }
                    TextButton(onClick = onDelete) { Text("Delete") }
                }
            }
        }
    }
}

@Composable
private fun RecordButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    progress: Float,
    enabled: Boolean,
    color: Color,
    onClick: () -> Unit
) {
    Box(contentAlignment = Alignment.Center) {
        // outer ring: "filled" ring when progress>0, soft ring when idle
        if (progress > 0f) {
            CircularProgressIndicator(
                progress = { progress },
                modifier = Modifier.size(96.dp),
                strokeWidth = 8.dp,
                color = color
            )
        } else {
            CircularProgressIndicator(
                progress = { 1f },
                modifier = Modifier.size(96.dp),
                strokeWidth = 8.dp,
                color = color.copy(alpha = 0.14f),
                trackColor = Color.Transparent
            )
        }

        // Big circular icon button
        // enabled=false is used when mic permission isn't granted yet
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier
                .size(84.dp)
                .clip(CircleShape)
                .background(color),
        ) {
            Icon(
                icon,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(36.dp)
            )
        }

        // Label below
        // we anchor it below the button using padding so it stays aligned for all states
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(top = 104.dp)
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/* -------------------- Recorder implementations -------------------- */
private interface IRecorder {
    fun start(file: File): Boolean
    fun pause()
    fun resume()
    fun stop()
    fun cancel()

    /** 0..1 smoothed UI level */
    fun level01(): Float
}

private object Recorder {
    /** AAC/M4A via MediaRecorder */
    class AacM4a(
        private val context: Context,
        private val onError: (String) -> Unit
    ) : IRecorder {
        private var mr: MediaRecorder? = null
        private var started = false
        private var meter = 0f

        override fun start(file: File): Boolean {
            // always stop any prior session before creating a new recorder instance
            // MediaRecorder is stateful; reuse mistakes here can cause IllegalStateException
            stop()
            return try {
                val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    MediaRecorder(context)
                } else {
                    @Suppress("DEPRECATION")
                    MediaRecorder()
                }.apply {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                    setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(128_000)
                    setAudioSamplingRate(44_100)
                    setAudioChannels(1)
                    setOutputFile(file.absolutePath)
                    setOnErrorListener { _, what, extra ->
                        onError("Recorder error ($what, $extra)")
                    }
                    prepare()
                    start()
                }
                mr = r
                started = true
                meter = 0f
                true
            } catch (e: Exception) {
                // failure here should not crash UI; we surface a message and ensure resources are released
                started = false
                onError("AAC start failed: ${e.localizedMessage ?: e.javaClass.simpleName}")
                mr?.reset()
                mr?.release()
                mr = null
                false
            }
        }

        override fun pause() {
            // pause/resume are available on Android N+; your minSdk likely satisfies this
            if (started) mr?.pause()
        }

        override fun resume() {
            if (started) mr?.resume()
        }

        override fun stop() {
            // stop can throw if recorder was never started or already stopped; guard with started + runCatching
            if (started) runCatching { mr?.stop() }
            mr?.reset()
            mr?.release()
            mr = null
            started = false
        }

        override fun cancel() {
            // for MediaRecorder, cancel is equivalent to stop from a resource perspective
            // (file deletion is handled by caller when needed)
            stop()
        }

        override fun level01(): Float {
            // maxAmplitude returns 0..32767-ish; we normalize and smooth for stable UI
            val raw = ((mr?.maxAmplitude ?: 0) / 32767f).coerceIn(0f, 1f)
            meter = (meter * 0.85f) + (raw * 0.15f)
            // small floor subtraction makes silence look like silence rather than a tiny constant bar
            return max(0f, meter - 0.05f)
        }
    }

    /** PCM WAV via AudioRecord */
    class PcmWav(
        private val onError: (String) -> Unit
    ) : IRecorder {
        private var ar: AudioRecord? = null
        private var writer: RandomAccessFile? = null
        private var writeThread: Thread? = null
        @Volatile private var running = false
        @Volatile private var paused = false
        private var dataBytes: Long = 0
        private var lastMeter = 0f
        private var sampleRate = chooseInputSampleRate()

        @SuppressLint("MissingPermission")
        override fun start(file: File): Boolean {
            // AudioRecord path is useful for deterministic PCM capture and can be used for analysis/ML features
            // this is not currently selected by the UI, but remains as a robust alternative implementation
            stop()
            return try {
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf == AudioRecord.ERROR || minBuf == AudioRecord.ERROR_BAD_VALUE) {
                    onError("AudioRecord buffer size invalid")
                    return false
                }

                val bufSize = max(minBuf * 2, 4096)
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    onError("AudioRecord init failed")
                    rec.release()
                    return false
                }

                val raf = RandomAccessFile(file, "rw")
                // header is written with a placeholder length; we patch it in finalizeWav()
                writeWavHeader(raf, sampleRate, 0)

                ar = rec
                writer = raf
                running = true
                paused = false
                dataBytes = 0
                lastMeter = 0f

                val buf = ShortArray(bufSize / 2)
                rec.startRecording()

                // write loop runs on a dedicated thread so UI remains smooth and recording is not blocked
                writeThread = Thread {
                    try {
                        while (running) {
                            val n = rec.read(buf, 0, buf.size)
                            if (n > 0) {
                                // compute peak for level meter
                                var peak = 0
                                for (i in 0 until n) {
                                    val v = abs(buf[i].toInt())
                                    if (v > peak) peak = v
                                }
                                val raw = (peak / 32767f).coerceIn(0f, 1f)
                                lastMeter = (lastMeter * 0.8f) + (raw * 0.2f)

                                // if paused, we keep sampling for meter but do not write PCM to disk
                                if (!paused) {
                                    for (i in 0 until n) {
                                        val s = buf[i].toInt()
                                        raf.write(s and 0xFF)
                                        raf.write((s ushr 8) and 0xFF)
                                    }
                                    dataBytes += n * 2L
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        // swallow errors: audio device disconnects and short reads can happen on some devices
                    } finally {
                        try { rec.stop() } catch (_: Throwable) {}
                        rec.release()
                        // finalize header so the WAV file is valid for other players
                        finalizeWav(raf, sampleRate, dataBytes)
                        raf.close()
                    }
                }.also { it.start() }

                true
            } catch (e: Exception) {
                onError("WAV start failed: ${e.localizedMessage ?: e.javaClass.simpleName}")
                false
            }
        }

        override fun pause() { paused = true }
        override fun resume() { paused = false }

        override fun stop() {
            // stop signals the thread to exit and waits briefly for it to finalize the file
            running = false
            writeThread?.join(500)
            writeThread = null
            ar = null
            writer = null
        }

        override fun cancel() {
            // cancel stops capture but attempts minimal cleanup; caller may delete file if desired
            val w = writer
            running = false
            writeThread?.join(500)
            writeThread = null
            try { w?.close() } catch (_: Throwable) {}
        }

        override fun level01(): Float = max(0f, lastMeter - 0.03f)
    }
}

/* -------------------- helpers -------------------- */
private fun isProbablyEmulator(): Boolean {
    // heuristic used for device-specific workarounds if needed later
    // not currently used by this screen, but can help when diagnosing AudioRecord/MediaRecorder quirks
    val f = Build.FINGERPRINT?.lowercase() ?: ""
    val m = Build.MODEL?.lowercase() ?: ""
    val p = Build.PRODUCT?.lowercase() ?: ""
    val b = Build.BRAND?.lowercase() ?: ""
    return ("generic" in f || "emulator" in f || "ranchu" in f || "goldfish" in f
            || "sdk" in p || "google_sdk" in p || "emulator" in m || "genymotion" in b)
}

private fun chooseInputSampleRate(): Int {
    // some devices reject 44100 on AudioRecord input; probe common rates and pick first supported
    val candidates = intArrayOf(48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000)
    for (sr in candidates) {
        val min = AudioRecord.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (min != AudioRecord.ERROR && min != AudioRecord.ERROR_BAD_VALUE) return sr
    }
    return 16000
}

private fun writeWavHeader(
    raf: RandomAccessFile,
    sampleRate: Int,
    dataLen: Long
) {
    // standard PCM WAV header (RIFF/WAVE) with little-endian fields
    // dataLen is patched at the end so players can seek correctly
    val channels = 1
    val bitsPerSample = 16
    val byteRate = sampleRate * channels * bitsPerSample / 8

    raf.seek(0)
    raf.writeBytes("RIFF")
    raf.writeIntLE(36 + dataLen.toInt())
    raf.writeBytes("WAVE")
    raf.writeBytes("fmt ")
    raf.writeIntLE(16) // PCM
    raf.writeShortLE(1)
    raf.writeShortLE(channels.toShort())
    raf.writeIntLE(sampleRate)
    raf.writeIntLE(byteRate)
    raf.writeShortLE((channels * bitsPerSample / 8).toShort())
    raf.writeShortLE(bitsPerSample.toShort())
    raf.writeBytes("data")
    raf.writeIntLE(dataLen.toInt())
}

private fun finalizeWav(
    raf: RandomAccessFile,
    sampleRate: Int,
    dataLen: Long
) {
    // rewrite header with the final data length; keeps the file valid for external players/tools
    writeWavHeader(raf, sampleRate, dataLen)
}

private fun RandomAccessFile.writeIntLE(v: Int) {
    // write int in little-endian order
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
    write((v ushr 16) and 0xFF)
    write((v ushr 24) and 0xFF)
}

private fun RandomAccessFile.writeShortLE(v: Short) {
    // write short in little-endian order
    val i = v.toInt()
    write(i and 0xFF)
    write((i ushr 8) and 0xFF)
}

private fun createOutputFile(context: Context, wav: Boolean): File {
    // recordings are stored in cache so the OS can reclaim space if needed
    // upload worker deletes the file after upload; deleteRecording() deletes when user discards
    val dir = File(context.cacheDir, "recordings").apply { mkdirs() }
    val name = "memo_${System.currentTimeMillis()}.${if (wav) "wav" else "m4a"}"
    return File(dir, name)
}

private fun formatMs(ms: Long): String {
    // mm:ss formatter for small durations
    val totalSec = (ms / 1000).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

private fun mix(a: Color, b: Color, fraction: Float): Color {
    // lightweight color blend helper to derive container shades without extra dependencies
    val t = fraction.coerceIn(0f, 1f)
    fun lerp(x: Float, y: Float) = x + (y - x) * t
    return Color(
        red = lerp(a.red, b.red),
        green = lerp(a.green, b.green),
        blue = lerp(a.blue, b.blue),
        alpha = lerp(a.alpha, b.alpha)
    )
}