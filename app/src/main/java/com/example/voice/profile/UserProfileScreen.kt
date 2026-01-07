package com.example.voice.profile

import android.graphics.BitmapFactory
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.pullrefresh.PullRefreshIndicator
import androidx.compose.material.pullrefresh.pullRefresh
import androidx.compose.material.pullrefresh.rememberPullRefreshState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import coil.compose.SubcomposeAsyncImage
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.voice.home.MediaCache
import com.example.voice.util.displayHandle
import com.example.voice.util.normalizeHandle
import com.example.voice.home.data.VoiceRepo
import com.example.voice.ui.components.VoiceTopAppBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max
import androidx.compose.foundation.border // Added import for border
import androidx.lifecycle.viewmodel.compose.viewModel

// public read only profile screen
// responsibilities
// - render another user's profile without exposing private data
// - handle playback for memos and allow light interactions like like follow block and report
// design notes
// - ui reads are best effort and prefer server then default fallback for reliability

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterialApi::class)
@Composable
fun UserProfileScreen(
    userUid: String,
    highlightMemoId: String? = null,
    innerPadding: PaddingValues = PaddingValues(),
    onBack: () -> Unit = {},
    onNavigateToProfile: (String) -> Unit = {},
    onOpenComments: (String) -> Unit = {},
    onOpenFollowList: (RelationMode, String) -> Unit = { _, _ -> }
) {
    // local context is used for player cache wiring and toast rendering for lightweight feedback
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // viewmodel owns profile state and repo calls so recomposition does not re issue network work
    val vm: UserProfileViewModel = viewModel()
    // coroutine scope is used for ui event handlers like playback and follow toggles
    val scope = rememberCoroutineScope()
    // snackbar host state is used for blocked interaction feedback and transient errors
    val snackbar = remember { SnackbarHostState() }

    // viewer uid is observed so the screen can enable or disable interactions based on auth state
    val myUid by vm.viewerUid.collectAsState()
    // bind loads profile data for the target user and resets state when navigating between profiles
    LaunchedEffect(userUid) {
        vm.bind(userUid)
    }
    // on viewer uid known is a hook for the viewmodel to load viewer specific state like follow and likes
    LaunchedEffect(myUid) {
        if (!myUid.isNullOrBlank()) vm.onViewerUidKnown()
    }

    // pull refresh state exposes a single refresh entry point that re fetches profile and memo list data
    val refreshing by vm.refreshing.collectAsState()
    val pullRefreshState = rememberPullRefreshState(refreshing, onRefresh = { vm.refresh() })

    // blocking state is derived from repo side flows so the ui can enforce read and write guards consistently
    // large screens can show more content at once so these guards prevent accidental interactions across more visible items
    val blockedByMeSet by VoiceRepo.blockedByMeFlow.collectAsState(initial = emptySet())
    val blockedMeSet by VoiceRepo.blockedMeFlow.collectAsState(initial = emptySet())
    val blockedEitherSet by VoiceRepo.blockedEitherFlow.collectAsState(initial = emptySet())
    // blocked by me means the viewer has blocked the target user
    val blockedByMe = remember(blockedByMeSet, myUid, userUid) {
        val me = myUid
        !me.isNullOrBlank() && me != userUid && blockedByMeSet.contains(userUid)
    }
    // blocked me means the target user has blocked the viewer
    val blockedMe = remember(blockedMeSet, myUid, userUid) {
        val me = myUid
        !me.isNullOrBlank() && me != userUid && blockedMeSet.contains(userUid)
    }
    // either blocked is used as a single guard for all write interactions
    val eitherBlocked = remember(blockedEitherSet, myUid, userUid) {
        val me = myUid
        !me.isNullOrBlank() && me != userUid && blockedEitherSet.contains(userUid)
    }

    // start tracking mutual block state when viewer and target differ so the ui stays current after changes
    LaunchedEffect(myUid, userUid) {
        val me = myUid
        if (!me.isNullOrBlank() && me != userUid) {
            VoiceRepo.trackBlockStatusWith(userUid)
        }
    }

    // player is remembered to avoid re creating exoplayer across recompositions
    // media source is backed by cache so repeated playback on tablet and medium screens is less network heavy
    val player = remember {
        val ms = DefaultMediaSourceFactory(MediaCache.buildCacheDataSourceFactory(ctx))
        ExoPlayer.Builder(ctx).setMediaSourceFactory(ms).build().apply { repeatMode = Player.REPEAT_MODE_OFF }
    }
    // release player when leaving the composable to prevent audio and resource leaks
    DisposableEffect(Unit) { onDispose { player.release() } }

    // profile data streams are collected from viewmodel so ui can render partial states while loading
    val user by vm.user.collectAsState()
    val memos by vm.memos.collectAsState()
    val memosLoaded by vm.memosLoaded.collectAsState()
    val likedIds by vm.likedIds.collectAsState()
    val isFollowing by vm.isFollowing.collectAsState()
    val followers by vm.followersCount.collectAsState()
    val following by vm.followingCount.collectAsState()

    // playback state lives in composable because it is purely ui state tied to the active player instance
    var playingId by remember { mutableStateOf<String?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }

    // update progress while a memo is active
    // small devices benefit from frequent progress updates because the card is always in view
    // larger devices may show multiple cards but the same active id logic keeps updates scoped
    LaunchedEffect(playingId) {
        while (playingId != null) {
            val dur = player.duration.takeIf { it > 0 } ?: 1L
            progress = (player.currentPosition.toFloat() / dur).coerceIn(0f, 1f)
            isPlaying = player.isPlaying
            delay(60)
        }
        progress = 0f; isPlaying = false
    }

    // start playback resolves a url prepares media item and begins playing
    // storage path is used as cache key to reuse cached content when available
    suspend fun startPlayback(m: ProfileMemo) {
        val url = UserProfileRepo.resolvePlayableUrl(m) ?: return
        player.playbackParameters = PlaybackParameters(playbackSpeed)
        player.setMediaItem(
            MediaItem.Builder().setUri(url).setCustomCacheKey(m.storagePath ?: m.id).build()
        )
        player.prepare(); player.play()
        playingId = m.id; isPlaying = true
    }

    // toggle playback for a memo or resume pause when already active
    fun onTogglePlay(m: ProfileMemo) = scope.launch {
        if (playingId == m.id) {
            if (player.isPlaying) player.pause() else player.play()
            isPlaying = player.isPlaying
        } else startPlayback(m)
    }

    // toggle like with blocked user guard and delegated repo handling
    fun onToggleLike(m: ProfileMemo) = scope.launch {
        if (eitherBlocked) {
            snackbar.showSnackbar("Can't interact with blocked user")
            return@launch
        }
        val cur = likedIds.contains(m.id)
        vm.toggleLike(memoId = m.id, currentlyLiked = cur)
    }

    // toggle follow state for the viewed user initiating follow or unfollow calls
    fun onToggleFollow() = scope.launch {
        if (eitherBlocked) {
            snackbar.showSnackbar("Can't interact with blocked user")
            return@launch
        }
        vm.toggleFollow(currentlyFollowing = isFollowing)
    }

    // lazy list state is used for programmatic scroll to highlighted memo
    // on larger screens headers can take more vertical space so the index offset is kept explicit
    val listState = rememberLazyListState()

    LaunchedEffect(memosLoaded, highlightMemoId) {
        val id = highlightMemoId
        if (!id.isNullOrBlank() && memosLoaded) {
            val idx = memos.indexOfFirst { it.id == id }
            if (idx >= 0) {
                // 0 = header, memos start at 1
                runCatching { listState.animateScrollToItem(1 + idx) }
            }
        }
    }

    // scaffold hosts top bar snackbar and list content
    // padding from scaffold and caller are both applied so this screen composes correctly on different device insets
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            // menu open is local so the dropdown state stays tied to the top bar instance
            var menuOpen by remember { mutableStateOf(false) }
            VoiceTopAppBar(
                title = user?.displayName ?: "Profile",
                onBack = onBack,
                actions = {
                    val uid = myUid
                    // actions are shown only when viewing another user so self profile stays minimal on compact screens
                    if (uid != null && uid != userUid) {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "More")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            if (blockedByMe) {
                                DropdownMenuItem(
                                    text = { Text("Unblock") },
                                    onClick = {
                                        menuOpen = false
                                        vm.unblockTarget()
                                    }
                                )
                            } else {
                                DropdownMenuItem(
                                    text = { Text("Block") },
                                    onClick = {
                                        menuOpen = false
                                        vm.blockTarget()
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { pad ->
        Box(
            Modifier
                .fillMaxSize()
                // scaffold padding handles system bars and top bar height
                .padding(pad)
                // inner padding handles parent navigation containers and can differ across screen sizes
                .padding(innerPadding)
                .pullRefresh(pullRefreshState)
        ) {
            // compute a small extra bottom padding so the last memo card is fully visible
            // include the system navigation bar inset when present and add a fixed lift
            val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            val extraBottom = 64.dp
            val listBottomPadding = 16.dp + (if (navBarBottom > 0.dp) navBarBottom else 0.dp) + extraBottom

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = listBottomPadding),
                state = listState
            ) {
                // header always renders first so counts and follow button are visible before memos load
                item {
                    ProfileHeaderCard(
                        user = user,
                        memosCount = if (eitherBlocked) 0 else memos.size,
                        followersCount = followers,
                        followingCount = following,
                        onFollowersClick = { onOpenFollowList(RelationMode.FOLLOWERS, userUid) },
                        onFollowingClick = { onOpenFollowList(RelationMode.FOLLOWING, userUid) },
                        onAvatarClick = { onNavigateToProfile(userUid) },
                        trailingContent = {
                            // follow button is hidden on self profile and disabled when blocked
                            if (myUid != null && myUid != userUid) {
                                FollowButton(
                                    isFollowing = isFollowing,
                                    onClick = { onToggleFollow() },
                                    enabled = !eitherBlocked
                                )
                            }
                        }
                    )
                }

                // blocked banners are shown as list items so they scroll naturally on small devices
                if (blockedByMe) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                Modifier.padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "You have blocked this user.",
                                    modifier = Modifier.weight(1f),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                val uid = myUid
                                if (uid != null && uid != userUid) {
                                    OutlinedButton(
                                        onClick = { vm.unblockTarget() }
                                    ) {
                                        Text("Unblock")
                                    }
                                }
                            }
                        }
                    }
                } else if (blockedMe) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) {
                                Text("This user has blocked you.")
                            }
                        }
                    }
                }

                // loading and empty states are rendered as cards to preserve spacing consistency across devices
                when {
                    !memosLoaded -> item {
                        Surface(shape = RoundedCornerShape(18.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                            Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) { Text("Loading…") }
                        }
                    }
                    eitherBlocked -> item {
                        Surface(shape = RoundedCornerShape(18.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                            Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) {
                                Text(if (blockedByMe) "Posts are hidden because you blocked this user." else "Posts are not available.")
                            }
                        }
                    }
                    memos.isEmpty() -> item {
                        Surface(shape = RoundedCornerShape(18.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                            Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) { Text("No posts yet.") }
                        }
                    }
                    else -> {
                        // memo items reuse the shared memo card ui to keep behavior consistent across feeds and profiles
                        items(items = memos, key = { it.id }) { memo ->
                            val isHighlight = !highlightMemoId.isNullOrBlank() && memo.id == highlightMemoId
                            val isLiked = likedIds.contains(memo.id)
                            val isActiveMemo = playingId == memo.id
                            val isPlayingActive = isActiveMemo && isPlaying
                            val p = if (isActiveMemo) progress else 0f
                            // map profile memo to home memo so memo card can be reused without duplicating layout logic
                            val mapped = memo.toHomeMemo(
                                ownerUid = memo.userUid,
                                ownerHandleRaw = user?.handle,
                                ownerDisplayName = user?.displayName ?: "User",
                                handleFallback = "user"
                            )

                            Box(
                                modifier = if (isHighlight) {
                                    Modifier
                                        .fillMaxWidth()
                                        .border(
                                            width = 2.dp,
                                            color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.85f),
                                            shape = RoundedCornerShape(24.dp)
                                        )
                                        .padding(2.dp)
                                } else {
                                    Modifier.fillMaxWidth()
                                }
                            ) {
                                com.example.voice.home.ui.MemoCard(
                                    memo = mapped,
                                    // mark active when this memo is the active id regardless of paused state
                                    isActive = isActiveMemo,
                                    progress = p,
                                    // expose the player's live timeline when this memo is active
                                    activePositionMs = if (isActiveMemo) player.currentPosition else null,
                                    activeDurationMs = if (isActiveMemo) player.duration.takeIf { it > 0 } else null,
                                    isPlaying = isPlayingActive,
                                    liked = isLiked,
                                    likeCount = memo.likes,
                                    onToggleLike = { onToggleLike(memo) },
                                    onPlayPause = { onTogglePlay(memo) },
                                    onOpenComments = { onOpenComments(memo.id) },
                                    onSeek = { ms -> scope.launch {
                                        if (playingId != memo.id) {
                                            startPlayback(memo)
                                            player.seekTo(ms.coerceAtLeast(0L))
                                        } else player.seekTo(ms.coerceAtLeast(0L))
                                    } },
                                    playbackSpeed = playbackSpeed,
                                    onSetPlaybackSpeed = { speed ->
                                        playbackSpeed = speed
                                        player.playbackParameters = PlaybackParameters(speed)
                                    },
                                    isFollowing = false,
                                    showFollow = false,
                                    onToggleFollow = null,
                                    onAvatarClick = { onNavigateToProfile(userUid) },
                                    onReport = { reason, message ->
                                        scope.launch {
                                            val me = myUid
                                            if (!me.isNullOrBlank() && mapped.ownerUid == me) {
                                                Toast.makeText(ctx, "You can't report your own post", Toast.LENGTH_SHORT).show()
                                                return@launch
                                            }
                                            val ok = com.example.voice.home.data.VoiceRepo.reportMemo(
                                                memoId = memo.id,
                                                reason = reason,
                                                detail = message,
                                                ownerUid = mapped.ownerUid
                                            )
                                            Toast.makeText(ctx, if (ok) "Report sent" else "Report failed", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    canReport = !myUid.isNullOrBlank() && mapped.ownerUid != myUid,
                                    canBlock = myUid != null && myUid != userUid,
                                    blocked = blockedByMe,
                                    onToggleBlock = if (myUid != null && myUid != userUid) {
                                        { wantBlock ->
                                            if (wantBlock) vm.blockTarget() else vm.unblockTarget()
                                        }
                                    } else null,
                                    onDelete = if (myUid != null && myUid == userUid) ({ vm.deleteMemo(memo) }) else null
                                )
                            }
                        }
                    }
                }
            }
            // pull refresh indicator is placed at top center so it remains discoverable on all screen sizes
            PullRefreshIndicator(
                refreshing = refreshing,
                state = pullRefreshState,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }
}