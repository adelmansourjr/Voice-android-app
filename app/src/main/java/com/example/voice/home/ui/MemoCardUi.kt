// file: app/src/main/java/com/example/voice/home/ui/MemoCardUi.kt
package com.example.voice.home.ui

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import coil.imageLoader
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.* // ktlint-disable no-wildcard-imports
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.* // ktlint-disable no-wildcard-imports
import androidx.compose.runtime.* // ktlint-disable no-wildcard-imports
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.voice.home.model.Memo
import com.example.voice.profile.AvatarUrlStore
import com.example.voice.translate.TranslateSpeakSheet
import com.example.voice.util.formatCompactCount
import com.example.voice.util.displayHandle
import com.example.voice.util.formatRelativeTime
import com.example.voice.user.UserDirectory
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs

// memo card ui and helpers
// this file implements the compact memo card used across feeds
// comments explain playback synchronization seeking heuristics and ui decisions
// all comments are lowercase and avoid punctuation per project annotation rules

private const val TAG = "MemoCard"

@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
fun MemoCard(
    memo: Memo,
    isActive: Boolean,

    // fallback progress 0..1
    progress: Float,

    // real player timeline for active memo
    activePositionMs: Long? = null,
    activeDurationMs: Long? = null,

    isPlaying: Boolean,
    liked: Boolean,
    likeCount: Int,
    onToggleLike: () -> Unit,
    onPlayPause: () -> Unit,
    onSeek: ((Long) -> Unit)? = null, // must be ms: player.seekTo(ms)

    // playback speed (e.g., 1.0f or 2.0f)
    playbackSpeed: Float = 1f,
    onSetPlaybackSpeed: ((Float) -> Unit)? = null,

    isFollowing: Boolean,
    showFollow: Boolean,
    onToggleFollow: ((Boolean) -> Unit)?,
    onAvatarClick: () -> Unit,
    onOpenComments: (() -> Unit)? = null,
    commentCount: Int? = null,
    onReport: (reason: String, message: String) -> Unit,
    canReport: Boolean = true,
    canBlock: Boolean = false,
    blocked: Boolean = false,
    onToggleBlock: ((Boolean) -> Unit)? = null,
    onDelete: (() -> Unit)? = null
) {
    // stable key so state survives memo object recreation
    val memoKey = remember(memo.ownerUid, memo.createdAt, memo.title) {
        "${memo.ownerUid ?: "?"}|${memo.createdAt}|${memo.title}"
    }

    // memoKey is used as a stable identity for rememberSaveable state
    // this avoids losing transient ui state such as scrub position when the memo object is rebuilt

    // one line debug snapshot for recomposition noise
    SideEffect {
        Log.d(
            TAG,
            "RECOMPOSE key=$memoKey active=$isActive playing=$isPlaying " +
                "pos=${activePositionMs ?: -1L} dur=${activeDurationMs ?: -1L} progress=$progress " +
                "likes=$likeCount liked=$liked"
        )
    }

    // side effect above provides a compact recomposition snapshot useful during development
    // it should not be relied upon for production logic but it helps diagnose unnecessary recompositions

    val cardShape = RoundedCornerShape(22.dp)
    val hairline = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)
    val topGrad = Brush.linearGradient(
        colors = listOf(
            memo.accent.copy(alpha = 0.16f),
            MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)
        ),
        start = Offset(0f, 0f),
        end = Offset(1000f, 1000f)
    )

    var showReportDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showTranslateSheet by remember { mutableStateOf(false) }

    if (showTranslateSheet) {
        TranslateSpeakSheet(
            memo = memo,
            onDismiss = { showTranslateSheet = false }
        )
    }

    // translate sheet is launched from this card to provide in place translate and tts playback
    // keeping the sheet state local to the card avoids global state and keeps lifetime scoped to the ui

    if (showReportDialog && canReport) {
        // show a report dialog so the viewer can submit a reason and optional message
        // the dialog is only shown if the viewer is allowed to report
        ReportDialog(
            onDismiss = { showReportDialog = false },
            onReport = { reason, message ->
                showReportDialog = false
                onReport(reason, message)
            }
        )
    }

    if (showDeleteConfirm && onDelete != null) {
        // simple delete confirmation dialog shown when a deletable post is triggered
        // the dialog explains the action and requires explicit confirmation
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("Delete post?") },
            text = { Text("This will remove the audio file and the post permanently.") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    onDelete()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") } }
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .border(1.dp, hairline, cardShape),
        shape = cardShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        tonalElevation = 2.dp
    ) {
        Column(
            Modifier
                .background(topGrad)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            /*
             header and overview
             notes
             - the column contains the header slider and action pills
             - padding and spacing are tuned to make the card readable on small phone screens
             - controls are sized to keep tappable areas large enough for comfortable use
            */
            /* -------- Header -------- */
            Row(verticalAlignment = Alignment.CenterVertically) {
                // header section shows avatar name handle and action menu
                // user data is read from a live directory to update display when profiles change
                // prefer live public user fields updates instantly when a user edits their profile
                val directoryUsers by UserDirectory.users.collectAsState()
                val liveUser = directoryUsers[memo.ownerUid]
                val headerDisplayName = liveUser?.displayName?.takeIf { it.isNotBlank() } ?: memo.displayName
                val headerHandle = liveUser?.handle?.takeIf { it.isNotBlank() } ?: memo.handle

                AuthorAvatar(
                    userUid = memo.ownerUid,
                    displayName = headerDisplayName,
                    accent = memo.accent,
                    size = 38.dp,
                    onClick = onAvatarClick
                )

                Spacer(Modifier.width(10.dp))

                Column(Modifier.weight(1f)) {
                    Text(headerDisplayName, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${displayHandle(headerHandle)} • ${formatRelativeTime(memo.createdAt)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (showFollow && onToggleFollow != null) {
                    FollowPill(following = isFollowing, onToggle = { onToggleFollow(!isFollowing) })
                    Spacer(Modifier.width(6.dp))
                }

                var menuExpanded by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menuExpanded = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More")
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(text = { Text("Copy link") }, onClick = { menuExpanded = false })

                        if (canReport) {

            // compute an effective duration for the ui
            // prefer the live player duration when this card is active otherwise fall back to the memo metadata
                            DropdownMenuItem(
                                text = { Text("Report") },
                                onClick = {
                                    menuExpanded = false
                                    showReportDialog = true
                                }
                            )
                        }

                        if (onDelete != null) {
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                onClick = {
                                    menuExpanded = false
                                    showDeleteConfirm = true
                                }
                            )
                        }

                        if (canBlock && onToggleBlock != null) {
                            DropdownMenuItem(
                                text = { Text(if (blocked) "Unblock user" else "Block user") },
                                onClick = {
                                    menuExpanded = false
                                    onToggleBlock(!blocked)
                                }
                            )
                        }
                    }
                }
            }

            val effectiveDurationMs = run {
                val fromPlayer = if (isActive) activeDurationMs else null
                val fromMemo = memo.durationSec.coerceAtLeast(0).toLong() * 1000L
                (fromPlayer ?: fromMemo).coerceAtLeast(0L)
            }

            fun clampMs(ms: Long): Long {
                if (effectiveDurationMs <= 0L) return 0L
                return ms.coerceIn(0L, effectiveDurationMs)
            }

            // clampMs bounds a millisecond value to the known duration to avoid seeking outside the track

            fun msToFrac(ms: Long): Float {
                if (effectiveDurationMs <= 0L) return 0f
                return (ms.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
            }

            // msToFrac converts a millisecond position into a fraction suitable for the ui slider

            fun fracToMs(frac: Float): Long {
                if (effectiveDurationMs <= 0L) return 0L
                return (frac.coerceIn(0f, 1f) * effectiveDurationMs.toFloat()).toLong()
            }

            // fracToMs converts a slider fraction back into milliseconds for player seeks

                fun currentPosMs(): Long {
                    // prefer true player position when active
                    val p = if (isActive) activePositionMs else null
                    return if (p != null && p >= 0L) clampMs(p) else fracToMs(progress.coerceIn(0f, 1f))
                }

                // currentPosMs prefers the active player timeline otherwise fall back to the provided progress
                // this function centralizes the source of truth for ui position calculations

                // seek related transient state is rememberSaveable using memoKey so it survives recomposition
                var pendingSeekMs by rememberSaveable(memoKey) { mutableStateOf<Long?>(null) }
                var userSetMs by rememberSaveable(memoKey) { mutableStateOf<Long?>(null) }

                var dragging by rememberSaveable(memoKey) { mutableStateOf(false) }
                var sliderPos by rememberSaveable(memoKey) { mutableStateOf(0f) }

                var scrubPaused by rememberSaveable(memoKey) { mutableStateOf(false) }
                var wasPlayingBeforeScrub by rememberSaveable(memoKey) { mutableStateOf(false) }

                var seekLatchMs by rememberSaveable(memoKey) { mutableStateOf<Long?>(null) }
                var seekLatchAtMs by rememberSaveable(memoKey) { mutableStateOf(0L) }

                var seekWhenPlayingMs by rememberSaveable(memoKey) { mutableStateOf<Long?>(null) }
                var seekBurstToken by rememberSaveable(memoKey) { mutableStateOf(0) }

                // throttle seeks while dragging to update immediately without spamming the player
                var lastDragSeekAtMs by rememberSaveable(memoKey) { mutableStateOf(0L) }
                var lastDragSeekMs by rememberSaveable(memoKey) { mutableStateOf<Long?>(null) }

                fun latchAndSeek(targetMsRaw: Long, why: String) {
                    val target = clampMs(targetMsRaw)
                    seekLatchMs = target
                    seekLatchAtMs = SystemClock.elapsedRealtime()
                    Log.d(
                        TAG,
                        "SEEK_NOW key=$memoKey why=$why target=$target raw=$targetMsRaw active=$isActive playing=$isPlaying " +
                            "cur=${currentPosMs()} dur=$effectiveDurationMs"
                    )
                    onSeek?.invoke(target)
                }

                // latchAndSeek sets a temporary latch and issues an immediate seek
                // the latch is used by downstream ui loops to smooth the displayed thumb position

                fun queueSeekAfterPlay(targetMsRaw: Long, why: String) {
                    val target = clampMs(targetMsRaw)
                    seekWhenPlayingMs = target
                    seekBurstToken += 1
                    Log.d(
                        TAG,
                        "QUEUE_SEEK_AFTER_PLAY key=$memoKey why=$why target=$target token=$seekBurstToken " +
                            "active=$isActive playing=$isPlaying cur=${currentPosMs()}"
                    )
                }

                // queueSeekAfterPlay requests the player to seek after playback starts
                // this helps when activating a different memo where the player resets on play

                // initialize slider position dont tie to memo object
                LaunchedEffect(isActive, memoKey) {
                    sliderPos = if (isActive) msToFrac(currentPosMs()) else 0f
                    Log.d(TAG, "INIT_SLIDER key=$memoKey sliderPos=$sliderPos cur=${currentPosMs()} active=$isActive")
                }

                // initial slider position is set once per card activation to avoid jitter when other cards update

                // apply pending seek when this card becomes active
                LaunchedEffect(isActive, pendingSeekMs) {
                    val m = pendingSeekMs
                    if (isActive && m != null) {
                        Log.d(TAG, "APPLY_PENDING_ON_ACTIVE key=$memoKey pending=$m")
                        latchAndSeek(m, "applyPendingOnActive")
                        userSetMs = m
                        pendingSeekMs = null
                        queueSeekAfterPlay(m, "applyPendingOnActive")
                        sliderPos = msToFrac(m)
                    }
                }

                // when a pending seek exists and the card becomes active apply it immediately and schedule a recovery seek

                // re apply seek after playback turns on burst strategy defeats reset on play
                /*
                 burst seek strategy rationale
                 - some players reset position when switching tracks then reapply a seek after playback starts
                 - this loop issues a small series of seeks with increasing delay until the player reports the expected position
                 - short delays and a give up timeout balance responsiveness and avoid infinite loops
                 - tokens are used to cancel outdated bursts when a new seek is requested
                */
                LaunchedEffect(isActive, isPlaying, seekWhenPlayingMs, seekBurstToken) {
                    val target = seekWhenPlayingMs
                    if (!(isActive && isPlaying) || target == null) return@LaunchedEffect

                    val localToken = seekBurstToken

                    if (onSeek == null) {
                        Log.w(TAG, "BURST_SKIP key=$memoKey target=$target (onSeek is null)")
                        return@LaunchedEffect
                    }

                    val startedAt = SystemClock.elapsedRealtime()
                    Log.d(TAG, "BURST_START key=$memoKey target=$target cur=${currentPosMs()} dur=$effectiveDurationMs")

                    var i = 0
                    while (true) {
                        // stop if a newer burst was queued
                        if (seekBurstToken != localToken || seekWhenPlayingMs != target) return@LaunchedEffect

                        onSeek.invoke(target)

                        val sleep =
                            when (i) {
                                0 -> 15L
                                1 -> 60L
                                else -> 90L
                            }
                        delay(sleep)

                        val cur = currentPosMs()
                        val diff = abs(cur - target)
                        Log.d(TAG, "BURST_TICK key=$memoKey i=$i sleep=${sleep}ms target=$target cur=$cur diff=$diff")

                        if (diff <= 500L) {
                            Log.d(TAG, "BURST_DONE key=$memoKey caughtUpAt=$cur target=$target")
                            if (seekBurstToken == localToken && seekWhenPlayingMs == target) {
                                seekWhenPlayingMs = null
                            }
                            return@LaunchedEffect
                        }

                        // give player a bit longer than a typical ui frame some stacks re prepare on play
                        if ((SystemClock.elapsedRealtime() - startedAt) > 3000L) {
                            Log.w(
                                TAG,
                                "BURST_GIVEUP key=$memoKey target=$target cur=${currentPosMs()} (player may be overriding seek)"
                            )
                            if (seekBurstToken == localToken && seekWhenPlayingMs == target) {
                                seekWhenPlayingMs = null
                            }
                            return@LaunchedEffect
                        }

                        i += 1
                    }
                }

                /*
                 keep slider in sync
                 notes
                 - when a recent seek was issued we use a short latch so the ui thumb does not jump backwards
                 - the latch window is intentionally short to avoid hiding actual playback progress
                 - while the user is dragging the thumb do not overwrite the thumb position
                */
                LaunchedEffect(isActive, isPlaying, activePositionMs, dragging, seekLatchMs, seekLatchAtMs) {
                    if (!isActive || dragging) return@LaunchedEffect

                    val now = SystemClock.elapsedRealtime()
                    val latched = seekLatchMs
                    val useLatch = latched != null && (now - seekLatchAtMs) < 650L
                    val pos = if (useLatch) latched else currentPosMs()
                    sliderPos = msToFrac(pos)
                }

                // show title and optional description (bio) above controls
                // design notes:
                // - title uses titleMedium and allows up to two lines with ellipsis
                // - description is muted and uses bodyMedium with up to three lines
                // - small spacing keeps the layout compact on mobile while remaining readable
                Column(Modifier.fillMaxWidth()) {
                    if (memo.title.isNotBlank()) {
                        Text(
                            text = memo.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(6.dp))
                    }

                    if (!memo.description.isNullOrBlank()) {
                        Text(
                            text = memo.description ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    /*
                     play button sizing and semantics
                     - size parameter is chosen to be visually prominent but not dominant on small screens
                     - larger touch target helps reduce missed taps on phones with different finger sizes
                     - the ui keeps a circular button to maintain a consistent affordance across the app
                    */
                    MemoPlayButton(
                        accent = memo.accent,
                        isActive = isActive,
                        isPlaying = isPlaying,
                        progress = if (isActive) msToFrac(currentPosMs()) else progress,
                        size = 54.dp,
                        onClick = {
                        // play should always start from the current thumb position
                        // if the thumb is at or extremely near the end restart from zero
                        val sliderMs = fracToMs(sliderPos)
                        val endThresholdMs = (effectiveDurationMs - 250L).coerceAtLeast(0L)
                        val desiredMs =
                            when {
                                isActive -> if (sliderMs >= endThresholdMs) 0L else sliderMs
                                pendingSeekMs != null -> pendingSeekMs!!
                                else -> sliderMs
                            }

                        Log.d(
                            TAG,
                            "PLAY_CLICK key=$memoKey desired=$desiredMs active=$isActive playing=$isPlaying " +
                                "userSetMs=$userSetMs pending=$pendingSeekMs sliderPos=$sliderPos cur=${currentPosMs()} dur=$effectiveDurationMs"
                        )

                        if (isActive && !isPlaying) {
                            latchAndSeek(desiredMs, "playFromPaused")
                            queueSeekAfterPlay(desiredMs, "playFromPaused")
                            onPlayPause()
                            return@MemoPlayButton
                        }

                        if (!isActive) {
                            // if they ever scrubbed, keep it and force seek after activation
                            if (pendingSeekMs != null) {
                                queueSeekAfterPlay(desiredMs, "activateOtherMemo")
                            }
                            onPlayPause()
                            return@MemoPlayButton
                        }

                        // active playing -> pause
                        onPlayPause()
                    }
                    )

                Column(Modifier.weight(1f)) {
                    Column {
                        /*
                         slider drag behavior and throttling
                         notes
                         - while dragging we throttle seek calls to avoid flooding the player
                         - thresholds chosen empirically to feel responsive while avoiding excessive seeks
                         - timeOk prevents seeks more often than every 60 ms
                         - diffOk prevents seeks for tiny movements under 180 ms equivalent
                        */
                        Slider(
                            value = sliderPos,
                            onValueChange = { v ->
                                val newV = v.coerceIn(0f, 1f)
                                val startingDrag = !dragging

                                // compute the intended target for this drag update
                                val targetMsForDrag = fracToMs(newV)

                                if (startingDrag) {
                                    dragging = true
                                    Log.d(TAG, "SCRUB_START key=$memoKey cur=${currentPosMs()} playing=$isPlaying active=$isActive")

                                    if (isActive && isPlaying && !scrubPaused) {
                                        wasPlayingBeforeScrub = true
                                        scrubPaused = true
                                        Log.d(TAG, "SCRUB_PAUSE key=$memoKey (pausing for scrub)")
                                        onPlayPause()
                                    } else {
                                        wasPlayingBeforeScrub = false
                                        scrubPaused = false
                                    }

                                    // if this memo is active but currently paused dragging should start playback from the dragged point but remain paused until play is pressed
                                    if (isActive && !isPlaying) {
                                        latchAndSeek(targetMsForDrag, "scrubStartPaused")
                                        queueSeekAfterPlay(targetMsForDrag, "scrubStartPaused")
                                        Log.d(TAG, "SCRUB_START_PAUSED key=$memoKey target=$targetMsForDrag")
                                    }
                                }
                                sliderPos = newV

                                // while dragging on the active memo keep the player position tracking the thumb
                                // this makes the scrub feel immediate and ensures resume and play happen from the right spot
                                if (isActive) {
                                    val now = SystemClock.elapsedRealtime()
                                    val lastMs = lastDragSeekMs
                                    val diffMs = if (lastMs == null) Long.MAX_VALUE else abs(lastMs - targetMsForDrag)
                                    val timeOk = (now - lastDragSeekAtMs) >= 60L
                                    val diffOk = diffMs >= 180L

                                    if (timeOk && diffOk) {
                                        lastDragSeekAtMs = now
                                        lastDragSeekMs = targetMsForDrag
                                        latchAndSeek(targetMsForDrag, "scrubDrag")
                                    }
                                }
                            },
                            onValueChangeFinished = {
                                val targetMs = fracToMs(sliderPos)
                                userSetMs = targetMs
                                dragging = false

                                // reset drag throttling
                                lastDragSeekAtMs = 0L
                                lastDragSeekMs = null

                                Log.d(
                                    TAG,
                                    "SCRUB_FINISH key=$memoKey target=$targetMs active=$isActive playing=$isPlaying " +
                                        "wasPlayingBeforeScrub=$wasPlayingBeforeScrub scrubPaused=$scrubPaused cur=${currentPosMs()}"
                                )

                                if (isActive) {
                                    // always seek to the dragged point
                                    latchAndSeek(targetMs, "scrubFinish")
                                    // also queue a post play seek to defeat reset on play behavior
                                    queueSeekAfterPlay(targetMs, "scrubFinish")

                                    // required behavior below
                                    // if it was playing and we paused for scrub then resume and play from target
                                    // if it was paused then remain paused play should start from target
                                    val shouldPlayAfterScrub = wasPlayingBeforeScrub
                                    scrubPaused = false
                                    wasPlayingBeforeScrub = false

                                    if (shouldPlayAfterScrub && !isPlaying) {
                                        Log.d(TAG, "SCRUB_PLAY_FROM_TARGET key=$memoKey target=$targetMs")
                                        onPlayPause()
                                    }
                                } else {
                                    pendingSeekMs = targetMs
                                    Log.d(TAG, "SCRUB_STORE_INACTIVE key=$memoKey pending=$pendingSeekMs")
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = SliderDefaults.colors(
                                activeTrackColor = memo.accent.copy(alpha = 0.6f),
                                inactiveTrackColor = memo.accent.copy(alpha = 0.12f),
                                thumbColor = memo.accent
                            )
                        )

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            val curSec = (fracToMs(sliderPos) / 1000L).toInt()
                            val totalSec = (effectiveDurationMs / 1000L).toInt()
                            Text(
                                formatSeconds(curSec),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                formatSeconds(totalSec),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Spacer(Modifier.height(6.dp))

                        BoxWithConstraints(Modifier.fillMaxWidth()) {
                            /*
                             compact layout breakpoint
                             rationale
                             - treat very narrow widths as compact to wrap pill content vertically
                             - 360 dp is a conservative threshold that matches small phone screens
                             - using BoxWithConstraints allows per card responsive layout without global flags
                            */
                            val compact = maxWidth < 360.dp
                            val content: @Composable () -> Unit = {
                                // like -> comments -> speed (in that order)
                                LikePill(liked = liked, count = likeCount, onToggle = onToggleLike)

                                if (onOpenComments != null) {
                                    val resolvedCount = rememberCommentCount(memoId = memo.id, override = commentCount)
                                    CommentPill(
                                        count = resolvedCount,
                                        onClick = onOpenComments
                                    )
                                }

                                if (onSetPlaybackSpeed != null) {
                                    val is2x = playbackSpeed >= 1.5f
                                    SpeedPill(
                                        is2x = is2x,
                                        onToggle = { onSetPlaybackSpeed(if (is2x) 1f else 2f) }
                                    )
                                }

                                TranslatePill(
                                    enabled = !memo.audioUrl.isNullOrBlank(),
                                    onClick = { showTranslateSheet = true }
                                )
                            }

                            if (compact) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    maxItemsInEachRow = 4
                                ) {
                                    content()
                                }
                            } else {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    content()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/* ----------------- Comment count (best-effort) ----------------- */

/*
 lightweight best effort comment count caching
 notes
 - avoids reopening expensive listeners when many memo cards are visible
 - keeps a small in memory map keyed by memo id
 - this is intentionally approximate and optimized for read performance
*/

private object CommentCountCache {
    private val map = mutableMapOf<String, Int?>() // memo id -> count
    fun get(memoId: String): Int? = map[memoId]
    fun put(memoId: String, count: Int?) { map[memoId] = count }
    fun contains(memoId: String) = map.containsKey(memoId)
}

@Composable
private fun rememberCommentCount(memoId: String, override: Int?): Int {
    if (override != null) return override.coerceAtLeast(0)

    var count by remember(memoId) { mutableStateOf(CommentCountCache.get(memoId) ?: 0) }

    DisposableEffect(memoId) {
        // seed from cache if available but always attach listeners so counts keep updating
        if (CommentCountCache.contains(memoId)) {
            count = CommentCountCache.get(memoId) ?: 0
        }

        var commentsCount = 0

        fun publish() {
            val onlyComments = commentsCount.coerceAtLeast(0)
            CommentCountCache.put(memoId, onlyComments)
            count = onlyComments
        }

        // live comments count
        val regComments = runCatching {
            Firebase.firestore.collection("memos").document(memoId)
                .collection("comments")
                .addSnapshotListener { snap, e ->
                    if (e != null) {
                        commentsCount = 0
                        publish()
                        return@addSnapshotListener
                    }
                    commentsCount = (snap?.size() ?: 0).coerceAtLeast(0)
                    publish()
                }
        }.getOrNull()

        // replies count intentionally omitted here
        // this component shows comments only not comments plus replies
        publish()

        onDispose {
            runCatching { regComments?.remove() }
        }
    }

    return count
}

/* ----------------- Avatar loader ----------------- */

/*
 small helpers used by the ui
 formatSeconds converts seconds into m:ss or 0:ss style strings used in the timer labels
 mix blends two colors with a fraction used for the play button gradient
*/

private fun formatSeconds(sec: Int): String {
    val s = sec % 60
    val m = sec / 60
    return if (m > 0) String.format("%d:%02d", m, s) else String.format("0:%02d", s)
}

// shows the user's avatar
// avatar url is observed via userdirectory so profile edits update instantly across memo cards
@Composable
private fun AuthorAvatar(
    userUid: String?,
    displayName: String,
    accent: Color,
    size: Dp,
    onClick: () -> Unit
) {
    val ctx = LocalContext.current
    val borderCol = MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)

    DisposableEffect(userUid) {
        UserDirectory.observe(userUid)
        onDispose { UserDirectory.release(userUid) }
    }

    val directoryUsers by UserDirectory.users.collectAsState()
    val liveAvatarUrl = directoryUsers[userUid]?.avatarUrl

    // preserve cold start optimization use local persisted url while realtime listener warms up no ui behavior change faster first paint
    var cachedAvatarUrl by remember(userUid) { mutableStateOf<String?>(null) }
    LaunchedEffect(userUid) {
        if (userUid.isNullOrBlank()) return@LaunchedEffect
        cachedAvatarUrl = runCatching { AvatarUrlStore.get(ctx, userUid) }.getOrNull()
    }

    // keep the local persisted value fresh once we learn the live url
    LaunchedEffect(userUid, liveAvatarUrl) {
        if (userUid.isNullOrBlank()) return@LaunchedEffect
        if (!liveAvatarUrl.isNullOrBlank()) {
            runCatching { AvatarUrlStore.put(ctx, userUid, liveAvatarUrl) }
        }
    }

    // prefer the realtime live avatar url when available
    // fallback to a locally cached url while the realtime listener warms up
    // this reduces visual jank on slow networks and improves perceived performance
    val avatarUrl = liveAvatarUrl ?: cachedAvatarUrl

    val fallbackLetter = displayName.firstOrNull()?.uppercase() ?: "?"

    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(accent.copy(alpha = 0.22f))
            .border(1.dp, borderCol, CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        if (!avatarUrl.isNullOrBlank()) {
            SubcomposeAsyncImage(
                model = avatarUrl,
                contentDescription = "Avatar",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                loading = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(fallbackLetter, style = MaterialTheme.typography.titleSmall)
                    }
                },
                error = {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(fallbackLetter, style = MaterialTheme.typography.titleSmall)
                    }
                }
            )
        } else {
            Text(fallbackLetter, style = MaterialTheme.typography.titleSmall)
        }
    }
}

/* ----------------- Helpers ----------------- */

@Composable
private fun ReportDialog(
    onDismiss: () -> Unit,
    onReport: (reason: String, message: String) -> Unit
) {
    /*
     report dialog notes
     - provides a small list of predefined reasons and an optional free text field
     - uses radio buttons so only one reason can be selected at a time
     - vertical scroll is enabled to keep the dialog compact on small screens
     - submission calls the provided callback which performs the actual report action
    */
    val reportReasons = remember {
        listOf(
            "Spam or misleading",
            "Hate speech or symbols",
            "Harassment or bullying",
            "Intellectual property violation",
            "Other"
        )
    }
    var selectedReason by remember { mutableStateOf(reportReasons.first()) }
    var customMessage by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Report Post") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                Text("Why are you reporting this post?")
                reportReasons.forEach { reason ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { selectedReason = reason }
                            .padding(vertical = 8.dp, horizontal = 4.dp)
                    ) {
                        RadioButton(
                            selected = (reason == selectedReason),
                            onClick = { selectedReason = reason }
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(text = reason)
                    }
                }
                OutlinedTextField(
                    value = customMessage,
                    onValueChange = { customMessage = it },
                    label = { Text("Additional details (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2
                )
            }
        },
        confirmButton = { Button(onClick = { onReport(selectedReason, customMessage) }) { Text("Submit") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun FollowPill(following: Boolean, onToggle: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    /*
     follow pill notes
     - shows current following state and allows toggling
     - uses an outlined surface when following to indicate a passive action
     - uses a filled tonal button when not following to encourage discovery
     - shape is a large rounded pill to provide a stable tap target
    */
    if (following) {
        Surface(
            onClick = onToggle,
            shape = shape,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            border = ButtonDefaults.outlinedButtonBorder
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text("Following", style = MaterialTheme.typography.labelMedium)
            }
        }
    } else {
        FilledTonalButton(
            onClick = onToggle,
            shape = shape,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
        ) { Text("Follow", style = MaterialTheme.typography.labelMedium) }
    }
}

@Composable
private fun LikePill(liked: Boolean, count: Int, onToggle: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    /*
     like pill notes
     - shows an icon and a compact count using the compact formatter
     - visual treatment changes when liked to provide immediate feedback
     - row spacing keeps icon and number together for quick scanning
    */
    Surface(
        onClick = onToggle,
        shape = shape,
        color = if (liked) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                Icons.Filled.Favorite,
                contentDescription = "Like",
                tint = if (liked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(formatCompactCount(count), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun CommentPill(
    count: Int,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(999.dp)
    /*
     comment pill notes
     - shows a comments icon and a compact count
     - designed as a surface so it can be disabled or enabled by parent logic
     - tap target and padding are tuned for fast thumb access on phones
    */
    Surface(
        onClick = onClick,
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                Icons.Outlined.ChatBubbleOutline,
                contentDescription = "Comments",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(formatCompactCount(count), style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun TranslatePill(
    enabled: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(999.dp)
    val color = if (enabled) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f)

    val contentCol = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)

    if (enabled) {
        Surface(onClick = onClick, shape = shape, color = color) {
            BoxWithConstraints {
                val iconOnly = maxWidth < 92.dp
                /*
                 translate pill responsive behavior
                 - when the available width is small show only the icon to save space
                 - threshold 92 dp balances label readability and compactness
                 - using box with constraints allows this component to adapt per card width
                */
                Row(
                    modifier = Modifier.padding(
                        horizontal = if (iconOnly) 10.dp else 12.dp,
                        vertical = 6.dp
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        Icons.Outlined.Translate,
                        contentDescription = "Translate",
                        modifier = Modifier.size(18.dp),
                        tint = contentCol
                    )
                    if (!iconOnly) {
                        Text(
                            "Translate",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                            color = contentCol
                        )
                    }
                }
            }
        }
    } else {
        Surface(shape = shape, color = color) {
            BoxWithConstraints {
                val iconOnly = maxWidth < 92.dp
                Row(
                    modifier = Modifier.padding(
                        horizontal = if (iconOnly) 10.dp else 12.dp,
                        vertical = 6.dp
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        Icons.Outlined.Translate,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = contentCol
                    )
                    if (!iconOnly) {
                        Text(
                            "Translate",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                            color = contentCol
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MetaPill(text: String) {
    val shape = RoundedCornerShape(999.dp)
    /*
     meta pill notes
     - simple read only pill used to display short metadata strings
     - uses a subtle surface color to avoid stealing focus from interactive pills
    */
    Surface(shape = shape, color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium
        )
    }
}

@Composable
private fun SpeedPill(
    is2x: Boolean,
    onToggle: () -> Unit
) {
    val shape = RoundedCornerShape(999.dp)
    Surface(
        onClick = onToggle,
        shape = shape,
        color = if (is2x) MaterialTheme.colorScheme.secondaryContainer
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    ) {
        Text(
            text = if (is2x) "2×" else "1×",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = if (is2x) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun MemoPlayButton(
    accent: Color,
    isActive: Boolean,
    isPlaying: Boolean,
    progress: Float,
    size: Dp,
    onClick: () -> Unit
) {
    val bg = Brush.linearGradient(
        colors = listOf(
            mix(accent, Color.White, 0.75f).copy(alpha = 0.85f),
            accent.copy(alpha = 0.75f)
        ),
        start = Offset(0f, 0f),
        end = Offset(1000f, 1000f)
    )
    val borderCol = MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)

    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .border(1.dp, borderCol, CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        if (isActive) {
            CircularProgressIndicator(
                progress = { progress.coerceIn(0f, 1f) },
                strokeWidth = 3.dp,
                modifier = Modifier.matchParentSize().padding(6.dp)
            )
        }
        Icon(
            imageVector = if (isActive && isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
            contentDescription = if (isActive && isPlaying) "Pause" else "Play",
            tint = MaterialTheme.colorScheme.onPrimaryContainer
        )
    }
}

private fun mix(a: Color, b: Color, fraction: Float): Color {
    val t = fraction.coerceIn(0f, 1f)
    fun lerp(x: Float, y: Float) = x + (y - x) * t
    return Color(
        red = lerp(a.red, b.red),
        green = lerp(a.green, b.green),
        blue = lerp(a.blue, b.blue),
        alpha = lerp(a.alpha, b.alpha)
    )
}