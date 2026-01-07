package com.example.voice.comments

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.voice.home.MediaCache
import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.model.Memo

// player controller for comments screen
// this class owns an exoplayer instance and exposes small observable fields
// design goals
// - encapsulate exoplayer lifecycle and avoid leaking player creation across ui
// - expose progress and playing state as compose friendly properties
// - reset playback to zero on ended to support replay interactions
internal class CommentsPlayerController internal constructor(
    private val tag: String,
    private val player: ExoPlayer,
) {
    var progress by mutableFloatStateOf(0f)
        private set

    var isPlaying by mutableStateOf(false)
        private set

    var playbackSpeed by mutableFloatStateOf(1f)
        private set

    var activePosMs by mutableStateOf<Long?>(null)
        private set

    var activeDurMs by mutableStateOf<Long?>(null)
        private set

    suspend fun startPlayback(memo: Memo) {
        val url = VoiceRepo.resolvePlayableUrl(memo)
        if (url.isNullOrBlank()) {
            // if no url is available log and return
            Log.e(tag, "No playable URL for ${memo.id}")
            return
        }

        val item = MediaItem.Builder()
            .setUri(url)
            .setCustomCacheKey(memo.storagePath ?: memo.id)
            .build()

        // prepare and start playback while capturing errors
        runCatching {
            player.playbackParameters = PlaybackParameters(playbackSpeed)
            player.setMediaItem(item)
            player.prepare()
            player.play()
            isPlaying = true
        }.onFailure { e ->
            Log.e(tag, "ExoPlayer start failed: ${e.message}", e)
        }
    }

    fun togglePlay(onNeedStart: suspend () -> Unit) {
        if (player.isPlaying) {
            player.pause()
        } else {
            // caller decides what to start playing since memo selection belongs to ui
            // onNeedStart should call startPlayback with the selected memo when needed
        }
        isPlaying = player.isPlaying
    }

    fun pause() {
        player.pause()
        isPlaying = player.isPlaying
    }

    fun seekTo(ms: Long) {
        player.seekTo(ms.coerceAtLeast(0L))
    }

    fun setSpeed(speed: Float) {
        playbackSpeed = speed
        player.playbackParameters = PlaybackParameters(speed)
    }

    internal fun updateProgressSnapshot() {
        val dur = player.duration.takeIf { it > 0 } ?: 0L
        val pos = player.currentPosition.coerceAtLeast(0L)
        activePosMs = pos
        activeDurMs = if (dur > 0L) dur else null
        progress = if (dur > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
        isPlaying = player.isPlaying
    }

    internal fun addEndResetListener(): Player.Listener {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    // when playback ends seek back to zero so subsequent play restarts
                    player.seekTo(0)
                    player.playWhenReady = false
                }
            }
        }
        player.addListener(listener)
        return listener
    }

    internal fun removeListener(listener: Player.Listener) {
        player.removeListener(listener)
    }

    internal fun release() {
        runCatching { player.release() }
    }

    internal fun isUnderlyingPlaying(): Boolean = player.isPlaying
}

// create and retain an exoplayer for comments and wire lifecycle and progress polling
// this keeps the screen composable focused on ui and state
@Composable
internal fun rememberCommentsPlayerController(tag: String = "CommentsScreen"): CommentsPlayerController {
    val ctx = LocalContext.current

    val exoPlayer = remember {
        val mediaSourceFactory = runCatching {
            val cacheFactory: DataSource.Factory = MediaCache.buildCacheDataSourceFactory(ctx)
            DefaultMediaSourceFactory(cacheFactory)
        }.getOrElse { e ->
            Log.w(tag, "Cache factory unavailable, falling back: ${e.message}")
            DefaultMediaSourceFactory(ctx)
        }

        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply { repeatMode = Player.REPEAT_MODE_OFF }
    }

    val controller = remember(exoPlayer) {
        CommentsPlayerController(tag = tag, player = exoPlayer)
    }

    DisposableEffect(exoPlayer) {
        val listener = controller.addEndResetListener()
        onDispose {
            controller.removeListener(listener)
            controller.release()
        }
    }

    LaunchedEffect(exoPlayer) {
        while (true) {
            controller.updateProgressSnapshot()
            kotlinx.coroutines.delay(60)
        }
    }

    return controller
}
