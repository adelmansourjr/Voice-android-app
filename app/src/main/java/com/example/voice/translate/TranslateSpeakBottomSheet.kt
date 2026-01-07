package com.example.voice.translate

// bottom sheet ui for the translate and speak feature
// this file coordinates ui state playback and network interactions
// comments in this file explain the design choices and implementation intent
// comments follow the user's formatting rules, all lowercase and no periods
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.voice.home.MediaCache
import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.model.Memo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TranslateSpeakSheet(
    memo: Memo,
    onDismiss: () -> Unit
) {
    val tag = "TranslateSpeakSheet"
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    // modal sheet state is configured to skip partially expanded state
    // reason, reduce ui complexity and reduce edge cases in player lifecycle
    // this choice simplifies state transitions for playing and stopping audio
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // selected translation target and voice gender are ui level choices
    // they are part of the cache key so switching them invalidates cached tts
    // keeping them in ui state allows immediate feedback when the user selects options
    var target by remember { mutableStateOf(TranslateTargetLanguage.English) }
    var gender by remember { mutableStateOf(TranslateVoiceGender.Auto) }

    // result state for the translate call, managed in ui to render fields
    // busy indicates a network or disk operation is in progress
    // transcript, detectedlang and translation are set from cached or network responses
    var busy by remember { mutableStateOf(false) }
    var transcript by remember { mutableStateOf<String?>(null) }
    var detectedLang by remember { mutableStateOf<String?>(null) }
    var translation by remember { mutableStateOf<String?>(null) }

    // ttsfile stores the file produced from decoded base64 tts
    // storing a file rather than raw bytes reduces memory pressure
    // file based caching is compatible with the exoplayer cache pipeline
    var ttsFile by remember { mutableStateOf<File?>(null) }
    // exoplayer instance is created once per composition and uses a cache enabled media source factory
    // using a shared media cache avoids duplicate network downloads for the same url
    // building the player here keeps lifecycle tied to the composition and sheet disposal
    val player = remember {
        val msFactory = DefaultMediaSourceFactory(MediaCache.buildCacheDataSourceFactory(ctx))
        ExoPlayer.Builder(ctx).setMediaSourceFactory(msFactory).build()
    }
    var playing by remember { mutableStateOf(false) }

    // playbacksource tracks whether the currently playing audio is original or translated tts
    // this drives visible labels in the ui and determines which media item to play
    var playbackSource by remember { mutableStateOf<PlaybackSource?>(null) }
    var durationMs by remember { mutableStateOf(0L) }
    var positionMs by remember { mutableStateOf(0L) }
    var seeking by remember { mutableStateOf(false) }
    var seekMs by remember { mutableStateOf(0f) }

    var originalUrl by remember { mutableStateOf<String?>(null) }
    var originalUrlLoading by remember { mutableStateOf(false) }

    // player listener keeps ui state in sync with the internal exoplayer state
    // onIsPlayingChanged is used to update the play button instantly
    // onPlaybackStateChanged updates duration and position and handles ended state
    val listener = remember {
        object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playing = isPlaying
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val d = player.duration
                durationMs = if (d > 0) d else 0L
                positionMs = player.currentPosition.coerceAtLeast(0L)
                if (playbackState == androidx.media3.common.Player.STATE_ENDED) {
                    playing = false
                }
            }
        }
    }

    // attach the listener and ensure the player is released when the sheet is disposed
    // releasing the player frees audio focus and native resources, prevent leaks
    DisposableEffect(Unit) {
        player.addListener(listener)
        onDispose {
            runCatching { player.removeListener(listener) }
            runCatching { player.release() }
        }
    }

    fun stopPlayback() {
        runCatching { player.stop() }
        playing = false
    }

    fun setAndPlay(item: MediaItem, source: PlaybackSource) {
        stopPlayback()
        playbackSource = source
        positionMs = 0L
        seekMs = 0f
        player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = true
        playing = true
    }

    // listener handled by DisposableEffect

    // resolve a playable url for the original memo audio
    // resolution may perform network checks or signed url retrieval from storage
    // result is cached in ui state so repeated ui actions do not re resolve the url
    LaunchedEffect(memo.id) {
        originalUrlLoading = true
        try {
            originalUrl = VoiceRepo.resolvePlayableUrl(memo)
        } catch (e: Throwable) {
            Log.w(tag, "Failed to resolve original audio URL", e)
            originalUrl = null
        } finally {
            originalUrlLoading = false
        }
    }

    // prefill ui from cache when memo or selection options change
    // cache first strategy provides fast feedback and enables offline replay
    // when cached result exists we avoid the network and play immediately
    LaunchedEffect(memo.id, memo.storagePath, memo.audioUrl, target, gender) {
        if (busy) return@LaunchedEffect

        val cached = runCatching {
            TranslateSpeakCache.get(
                context = ctx,
                memo = memo,
                target = target,
                gender = gender
            )
        }.getOrNull()

        if (cached == null) {
            // clear stale result when switching options, this prevents mismatched playback
            transcript = null
            detectedLang = null
            translation = null
            ttsFile = null
            if (playbackSource == PlaybackSource.TTS) {
                stopPlayback()
                playbackSource = null
            }
        } else {
            // populate ui with cached values and allow immediate playback
            transcript = cached.transcript
            detectedLang = cached.detectedLang
            translation = cached.translation
            ttsFile = cached.audioFile
        }
    }

    // keep ui position in sync while playing and not seeking
    // update loop runs while playing and not seeking with a quarter second tick
    LaunchedEffect(playing, seeking, playbackSource) {
        while (playing && !seeking) {
            positionMs = player.currentPosition.coerceAtLeast(0L)
            val d = player.duration
            durationMs = if (d > 0) d else 0L
            delay(250)
        }
        if (!seeking) {
            positionMs = player.currentPosition.coerceAtLeast(0L)
            val d = player.duration
            durationMs = if (d > 0) d else 0L
        }
    }

    // runtranslate executes the translate speak pipeline with a cache first strategy
    // high level steps, cache check, original audio resolution, network rpc, cache store, playback
    // this function is triggered by the user button and runs on a coroutine scope
    // errors are presented to the user using snackbar for simple feedback
    fun runTranslate() {
        scope.launch {
            busy = true
            try {
                Log.d(tag, "runTranslate memoId=${memo.id} hasAudioUrl=${!memo.audioUrl.isNullOrBlank()} hasStoragePath=${!memo.storagePath.isNullOrBlank()}")

                // Cache-first: allow re-listen without hitting the API (even offline).
                val cached = TranslateSpeakCache.get(ctx, memo, target, gender)
                if (cached != null) {
                    transcript = cached.transcript
                    detectedLang = cached.detectedLang
                    translation = cached.translation
                    ttsFile = cached.audioFile
                    setAndPlay(MediaItem.fromUri(cached.audioFile.toUri()), PlaybackSource.TTS)
                    return@launch
                }

                val url = originalUrl ?: VoiceRepo.resolvePlayableUrl(memo).also { originalUrl = it }
                if (url.isNullOrBlank()) {
                    Log.w(tag, "resolvePlayableUrl returned null/blank for memoId=${memo.id}")
                    snack.showSnackbar(
                        "Can't access audio URL (likely no internet/DNS, or private Storage URL)."
                    )
                    return@launch
                }

                Log.d(tag, "resolved audioUrl=${url.take(160)}")

                val result = TranslateSpeakRepository.translateSpeak(
                    context = ctx,
                    audioUrl = url,
                    target = target,
                    gender = gender
                )

                val stored = TranslateSpeakCache.put(ctx, memo, target, gender, result)
                transcript = stored.transcript
                detectedLang = stored.detectedLang
                translation = stored.translation
                ttsFile = stored.audioFile
                setAndPlay(MediaItem.fromUri(stored.audioFile.toUri()), PlaybackSource.TTS)
            } catch (e: Throwable) {
                stopPlayback()
                Log.e(tag, "Translate failed", e)
                snack.showSnackbar(e.message ?: "Translate failed")
            } finally {
                busy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            stopPlayback()
            onDismiss()
        },
        sheetState = sheetState
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Translate & Speak",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = {
                    stopPlayback()
                    onDismiss()
                }) {
                    Icon(Icons.Filled.Close, contentDescription = "Close")
                }
            }

            SnackbarHost(hostState = snack)

            Spacer(Modifier.height(8.dp))

            Text("Target language", color = MaterialTheme.colorScheme.onSurfaceVariant)
            // the list of language chips is scrollable to support many languages without crowding
            // each chip updates the target state which serves as part of the cache key
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
            ) {
                TranslateTargetLanguage.entries.forEach { lang ->
                    FilterChip(
                        selected = target == lang,
                        onClick = { target = lang },
                        label = { Text(lang.label) }
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            Text("Voice", color = MaterialTheme.colorScheme.onSurfaceVariant)
            // voice selection allows auto or specific gendered voices
            // many tts backends ignore gender when set to auto, but it is included here to allow future voice options
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                TranslateVoiceGender.entries.forEach { g ->
                    FilterChip(
                        selected = gender == g,
                        onClick = { gender = g },
                        label = { Text(g.label) }
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            Button(
                onClick = { runTranslate() },
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
            ) {
                Icon(
                    Icons.Outlined.Translate,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(if (busy) "Working…" else "Translate & Speak")
                // button text is left as ui strings and not changed by comments
                // busy state disables interactive elements to avoid concurrent operations
            }

            val hasPlayback = originalUrlLoading || originalUrl != null || ttsFile != null
            // hasPlayback is true when there is something the user can play
            // includes loading state for the resolved original url, or a cached tts file
            if (hasPlayback) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Playback", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = when (playbackSource) {
                            PlaybackSource.ORIGINAL -> "Original"
                            PlaybackSource.TTS -> "Translated"
                            null -> ""
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // ui indicates which source is playing so the user understands context
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val originalSelected = playbackSource == PlaybackSource.ORIGINAL
                    OutlinedButton(
                        enabled = !busy && !originalUrlLoading && !originalUrl.isNullOrBlank(),
                        onClick = {
                            if (originalSelected) {
                                // If currently selected: toggle play/pause. If playback already ended, restart from 0.
                                if (playing) {
                                    runCatching { player.pause() }
                                } else {
                                    val ended = durationMs > 0 && positionMs >= durationMs - 50L
                                    runCatching {
                                        if (ended) player.seekTo(0)
                                        player.play()
                                    }
                                }
                            } else {
                                val url = originalUrl ?: return@OutlinedButton
                                setAndPlay(MediaItem.fromUri(url.toUri()), PlaybackSource.ORIGINAL)
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Icon(
                            if (originalSelected && playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = null
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Original")
                    }

                    val ttsSelected = playbackSource == PlaybackSource.TTS
                    OutlinedButton(
                        enabled = !busy && ttsFile != null,
                        onClick = {
                            if (ttsSelected) {
                                // Toggle play/pause, restart if ended
                                if (playing) {
                                    runCatching { player.pause() }
                                } else {
                                    val ended = durationMs > 0 && positionMs >= durationMs - 50L
                                    runCatching {
                                        if (ended) player.seekTo(0)
                                        player.play()
                                    }
                                }
                            } else {
                                val f = ttsFile ?: return@OutlinedButton
                                setAndPlay(MediaItem.fromUri(f.toUri()), PlaybackSource.TTS)
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Icon(
                            if (ttsSelected && playing) Icons.Filled.Pause else Icons.Outlined.Translate,
                            contentDescription = null
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Translated")
                    }
                }

                Spacer(Modifier.height(8.dp))

                // slider logic uses a safe duration to avoid divide by zero and to keep ui responsive
                val safeDuration = (if (durationMs > 0) durationMs else 1L)
                // when seeking use the transient seekMs value, otherwise use the player position
                val sliderValue = (
                    if (seeking) seekMs.toLong() else positionMs
                ).coerceIn(0L, safeDuration).toFloat()

                Slider(
                    value = sliderValue,
                    onValueChange = {
                        // onValueChange updates the transient seek value but does not commit
                        // this keeps the ui responsive while the user drags the slider
                        seeking = true
                        seekMs = it
                    },
                    onValueChangeFinished = {
                        // when the user releases the slider commit the seek to the player
                        val targetMs = seekMs.toLong().coerceIn(0L, safeDuration)
                        runCatching { player.seekTo(targetMs) }
                        seeking = false
                    },
                    enabled = durationMs > 0,
                    valueRange = 0f..safeDuration.toFloat(),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = formatTime(positionMs),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (durationMs > 0) formatTime(durationMs) else "--:--",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Divider()
            Spacer(Modifier.height(10.dp))

            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = transcript.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Transcript") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )

                if (transcript != null || translation != null) {
                    Text(
                        text = "Detected language: ${detectedLang ?: "unknown"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedTextField(
                    value = translation.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("Translation") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )

                if (translation != null || transcript != null) {
                    Text(
                        text = "Cached locally for quick re-listen (auto-evicted).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // the ui informs the user that this data is cached locally
                    // cache eviction is automatic and is controlled by the cache implementation
                    // the message helps the user understand offline availability
                }
            }
        }
    }
}

private enum class PlaybackSource {
    ORIGINAL,
    TTS
}

// playback source enum is intentionally simple
// original means play the memo source file or url
// tts means play the translated tts audio that was generated or cached

private fun formatTime(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = (totalSeconds % 60).toInt()
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}

// formatTime converts milliseconds to a human readable mm:ss string
// used by the ui slider to show current and total playback time
// function is small and pure so it is easy to test and reason about
