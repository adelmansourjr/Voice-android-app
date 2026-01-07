package com.example.voice.profile

import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.* // ktlint-disable no-wildcard-imports
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Notifications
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import coil.compose.AsyncImage
import com.example.voice.auth.AuthRepo
import com.example.voice.home.data.VoiceRepo
import com.example.voice.util.displayHandle
import com.example.voice.util.formatCompactCount
import com.example.voice.home.MediaCache
import com.example.voice.notifications.NotificationsStore
import com.example.voice.ui.components.VoiceTopAppBar
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.lifecycle.viewmodel.compose.viewModel

// profile screen implemented as a feed style list showing posts and likes
// responsibilities
// - manage playback for memos within the screen using a shared exoplayer instance
// - bind profile viewmodel and keep ui reactive to flows
// - provide lightweight actions for like share report block and delete

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterialApi::class)
@Composable
fun ProfileScreen(
    innerPadding: PaddingValues = PaddingValues(),
    targetUid: String? = null, // defaults to current user
    highlightMemoId: String? = null,
    onNavigateToSettings: () -> Unit = {},
    onNavigateToNotifications: () -> Unit = {},
    onNavigateToProfile: (String) -> Unit = {},
    onOpenComments: (String) -> Unit = {},
    // NEW: navigation hook to the FollowRelations screen
    onOpenFollowList: (RelationMode, String) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val vm: ProfileViewModel = viewModel()

    val authUser by AuthRepo.userFlow.collectAsState(initial = AuthRepo.currentUser())
    val authUid = authUser?.uid
    val blockedByMe by VoiceRepo.blockedByMeFlow.collectAsState(initial = emptySet())
    val blockedEither by VoiceRepo.blockedEitherFlow.collectAsState(initial = emptySet())
    val hasUnseen by remember(authUid) { NotificationsStore.hasUnseenFlow(context, authUid) }
        .collectAsState(initial = false)

    // playback player setup for in screen audio playback
    val player = remember {
        val msFactory = DefaultMediaSourceFactory(MediaCache.buildCacheDataSourceFactory(context))
        ExoPlayer.Builder(context).setMediaSourceFactory(msFactory).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    DisposableEffect(Unit) { onDispose { player.release() } }

    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(targetUid) {
        vm.bind(targetUid)
    }

    val myUid by vm.myUid.collectAsState()
    val profileUid by vm.profileUid.collectAsState()

    val refreshing by vm.refreshing.collectAsState()
    val pullRefreshState = rememberPullRefreshState(refreshing, onRefresh = { vm.refresh() })

    // Live user + counts + memos
    val user by vm.user.collectAsState()
    val followers by vm.followersCount.collectAsState()
    val following by vm.followingCount.collectAsState()
    val memos by vm.memos.collectAsState()
    val memosLoaded by vm.memosLoaded.collectAsState()
    val likedIds by vm.likedIds.collectAsState()
    val profileLikedIds by vm.profileLikedIds.collectAsState()
    // UI tab: 0 = Posts, 1 = Likes
    var selectedTab by remember { mutableStateOf(0) }
    val listState = rememberLazyListState()
    // For the Likes tab (show memos the profile user has liked)
    val profileLikedMemos by vm.profileLikedMemos.collectAsState()
    val likesLoaded by vm.likesLoaded.collectAsState()
    val profileOwners by vm.profileOwners.collectAsState()

    // Delete dialog state
    var pendingDelete by remember { mutableStateOf<ProfileMemo?>(null) }

    LaunchedEffect(highlightMemoId, memosLoaded, memos.size) {
        val targetId = highlightMemoId ?: return@LaunchedEffect
        if (!memosLoaded) return@LaunchedEffect
        val idx = memos.indexOfFirst { it.id == targetId }
        if (idx < 0) return@LaunchedEffect

        // Ensure we're on Posts tab then scroll to the item.
        selectedTab = 0
        // Header + Tabs items are always present before the list.
        val base = 2
        listState.scrollToItem(base + idx)
    }

    // prefetch a few audio urls for smooth playback startup
    LaunchedEffect(memos.size) {
        memos.take(6).forEach { m -> ProfileRepo.resolvePlayableUrl(m)?.let { MediaCache.prefetch(context, it) } }
    }

    // playback related ui state
    var playingId by remember { mutableStateOf<String?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }

    // end of play handling to reset ui state when a track ends
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    playingId = null; isPlaying = false; progress = 0f
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // progress ticker updates playback progress while playing
    LaunchedEffect(playingId) {
        while (playingId != null) {
            val dur = player.duration.takeIf { it > 0 } ?: 1L
            progress = (player.currentPosition.toFloat() / dur).coerceIn(0f, 1f)
            isPlaying = player.isPlaying
            delay(60)
        }
        progress = 0f; isPlaying = false
    }

    // start playback for a given profile memo
    // resolves playable url then prepares and starts the player
    suspend fun startPlayback(m: ProfileMemo) {
        val url = ProfileRepo.resolvePlayableUrl(m) ?: return
        val item = MediaItem.Builder().setUri(url).setCustomCacheKey(m.storagePath ?: m.id).build()
        player.playbackParameters = PlaybackParameters(playbackSpeed)
        player.setMediaItem(item); player.prepare(); player.play()
        playingId = m.id; isPlaying = true
    }

    // toggle playback for a memo or resume/pause when already active
    fun onPlayToggle(m: ProfileMemo) = scope.launch {
        if (playingId == m.id) {
            if (player.isPlaying) player.pause() else player.play()
            isPlaying = player.isPlaying
        } else startPlayback(m)
    }

    // handle like interaction with basic blocked user guard and optimistic ui
    fun onToggleLike(m: ProfileMemo) = scope.launch {
        val owner = m.userUid
        if (!owner.isNullOrBlank() && owner in blockedEither) {
            runCatching { snackbarHostState.showSnackbar("Can't interact with blocked user") }
            return@launch
        }
        val currentlyLiked = likedIds.contains(m.id)
        vm.toggleLike(m, currentlyLiked)
    }

    // copy a link to clipboard for the memo audio or resolved download url
    fun onCopyLink(m: ProfileMemo) = scope.launch {
        val url = m.audioUrl ?: ProfileRepo.resolvePlayableUrl(m)
        url?.let { clipboard.setText(AnnotatedString(it)) }
    }

    // delete memo sequence invoked from ui menu or owner actions
    fun onDelete(m: ProfileMemo) = scope.launch {
        try {
            // Stop if playing this memo
            if (playingId == m.id) { player.stop(); playingId = null; isPlaying = false }
            vm.deleteMemo(m)
        } catch (e: Exception) {
            Log.e("ProfileScreen", "deleteMemo failed", e)
        } finally {
            pendingDelete = null
        }
    }

    val isOwnProfile = profileUid != null && myUid != null && profileUid == myUid

    val visibleLikedMemos by remember(blockedEither) {
        derivedStateOf {
            val source = profileLikedMemos
            if (blockedEither.isEmpty()) source
            else source.filterNot { it.userUid != null && it.userUid in blockedEither }
        }
    }

    // ui section composing top bar header tabs and the feed list

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            VoiceTopAppBar(
                title = "Profile",
                navigationIcon = {
                    IconButton(onClick = onNavigateToNotifications) {
                        BadgedBox(
                            badge = {
                                if (hasUnseen) {
                                    Badge(containerColor = MaterialTheme.colorScheme.secondary)
                                }
                            }
                        ) {
                            Icon(Icons.Outlined.Notifications, contentDescription = "Notifications")
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onNavigateToSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
                    }
                },
                titleContent = {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Profile", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (isOwnProfile) {
                                Spacer(Modifier.width(8.dp))
                                AssistChip(
                                    onClick = {},
                                    label = { Text("Yours") },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Filled.Person,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    colors = AssistChipDefaults.assistChipColors(
                                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    )
                                )
                            }
                        }
                        /*
                         subtitle likes text
                         - show singular form when the count is exactly one to improve grammar
                         - keep compact formatting for larger numbers using formatCompactCount
                         - comments are lowercase as per project annotation rules
                        */
                        val subtitle = if (profileLikedIds.size == 1) {
                            "${formatCompactCount(1)} like"
                        } else {
                            "${formatCompactCount(profileLikedIds.size.toLong())} likes"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Clip
                        )
                    }
                }
            )
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(innerPadding)
                .pullRefresh(pullRefreshState)
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header (avatar • @handle • bio • stats)
                item {
                    ProfileHeaderCard(
                        user = user,
                        memosCount = memos.size,
                        followersCount = followers,
                        followingCount = following,
                        onFollowersClick = { profileUid?.let { onOpenFollowList(RelationMode.FOLLOWERS, it) } },
                        onFollowingClick = { profileUid?.let { onOpenFollowList(RelationMode.FOLLOWING, it) } },
                        onAvatarClick = null,
                        trailingContent = { Spacer(Modifier.height(8.dp)) }
                    )
                }

                    // Tabs: Posts / Likes (under the profile card)
                    item {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            tonalElevation = 0.dp,
                            modifier = Modifier
                                .fillMaxWidth()
                        ) {
                            Column(Modifier.padding(vertical = 8.dp)) {
                                val titles = listOf("Posts", "Likes")
                                TabRow(selectedTabIndex = selectedTab) {
                                    titles.forEachIndexed { idx, t ->
                                        Tab(selected = selectedTab == idx, onClick = { selectedTab = idx }) {
                                            Text(t, modifier = Modifier.padding(12.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Loading / Empty are tab-specific
                    when (selectedTab) {
                        0 -> {
                            if (!memosLoaded) {
                                item {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        tonalElevation = 1.dp,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) {
                                            Text("Loading…")
                                        }
                                    }
                                }
                            }
                            if (memosLoaded && memos.isEmpty()) {
                                item {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        tonalElevation = 1.dp,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) {
                                            Text(if (isOwnProfile) "No posts yet. Record your first memo!" else "No posts yet.")
                                        }
                                    }
                                }
                            }
                        }
                        else -> {
                            if (!likesLoaded) {
                                item {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        tonalElevation = 1.dp,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) {
                                            Text("Loading…")
                                        }
                                    }
                                }
                            }
                            if (likesLoaded && visibleLikedMemos.isEmpty()) {
                                item {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        tonalElevation = 1.dp,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) {
                                            Text(if (isOwnProfile) "You haven't liked anything yet." else "No liked posts yet.")
                                        }
                                    }
                                }
                            }
                        }
                    }

                // Feed items (Posts or Likes depending on selected tab)
                when (selectedTab) {
                    0 -> {
                        // Posts (owner's memos)
                        items(memos, key = { it.id }) { memo ->
                            val liked = likedIds.contains(memo.id)
                            val isActiveMemo = (playingId == memo.id)
                            val mapped = memo.toHomeMemo(
                                ownerUid = memo.userUid,
                                ownerHandleRaw = user?.handle,
                                ownerDisplayName = user?.displayName ?: "User",
                                handleFallback = "user"
                            )

                            val isHighlighted = highlightMemoId != null && memo.id == highlightMemoId
                            Box(
                                modifier = if (isHighlighted) {
                                    Modifier
                                        .background(
                                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.12f),
                                            RoundedCornerShape(26.dp)
                                        )
                                        .padding(2.dp)
                                } else Modifier
                            ) {
                                com.example.voice.home.ui.MemoCard(
                                    memo = mapped,
                                    // mark the card active whenever this memo is the active id
                                    // memo card expects active timeline values even when paused
                                    isActive = isActiveMemo,
                                    progress = if (isActiveMemo) progress else 0f,
                                    // provide live timeline values so the card can use the canonical
                                    // seek + latch logic found in MemoCardUi
                                    activePositionMs = if (isActiveMemo) player.currentPosition else null,
                                    activeDurationMs = if (isActiveMemo) player.duration.takeIf { it > 0 } else null,
                                    isPlaying = isPlaying && isActiveMemo,
                                    liked = liked,
                                    likeCount = memo.likes,
                                    onToggleLike = { onToggleLike(memo) },
                                    onPlayPause = { onPlayToggle(memo) },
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
                                    onAvatarClick = { profileUid?.let { onNavigateToProfile(it) } },
                                    onReport = { reason, message ->
                                        scope.launch {
                                            if (myUid != null && mapped.ownerUid == myUid) {
                                                Toast.makeText(context, "You can't report your own post", Toast.LENGTH_SHORT).show()
                                                return@launch
                                            }
                                            val ok = com.example.voice.home.data.VoiceRepo.reportMemo(
                                                memoId = memo.id,
                                                reason = reason,
                                                detail = message,
                                                ownerUid = mapped.ownerUid
                                            )
                                            Toast.makeText(
                                                context,
                                                if (ok) "Report sent" else "Report failed",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    },
                                    canReport = myUid != null && mapped.ownerUid != myUid,
                                    canBlock = myUid != null && mapped.ownerUid != null && mapped.ownerUid != myUid,
                                    blocked = mapped.ownerUid != null && blockedByMe.contains(mapped.ownerUid),
                                    onToggleBlock = if (myUid != null && mapped.ownerUid != null && mapped.ownerUid != myUid) {
                                        { wantBlock ->
                                            val u = myUid!!
                                            val other = mapped.ownerUid!!
                                            scope.launch {
                                                runCatching {
                                                    if (wantBlock) com.example.voice.home.data.VoiceRepo.block(u, other)
                                                    else com.example.voice.home.data.VoiceRepo.unblock(u, other)
                                                }
                                            }
                                        }
                                    } else null,
                                    onDelete = if (isOwnProfile) ({ onDelete(memo) }) else null
                                )
                            }
                        }
                    }
                    1 -> {
                        // Likes (memos this profile user has liked)
                        items(visibleLikedMemos, key = { it.id }) { memo ->
                            val liked = likedIds.contains(memo.id)
                            val isActiveMemo = (playingId == memo.id)
                            // Use fetched owner info when available, otherwise fall back to uid tail
                            val owner = profileOwners[memo.userUid]
                            val ownerHandle = com.example.voice.util.normalizeHandle(owner?.handle) ?: memo.userUid.takeLast(6)
                            val ownerDisplay = owner?.displayName ?: "User ${ownerHandle}"
                            val mapped = memo.toHomeMemo(
                                ownerUid = memo.userUid,
                                ownerHandleRaw = owner?.handle,
                                ownerDisplayName = ownerDisplay,
                                handleFallback = ownerHandle
                            )

                            com.example.voice.home.ui.MemoCard(
                                memo = mapped,
                                // keep active true whenever this memo is the active id
                                isActive = isActiveMemo,
                                progress = if (isActiveMemo) progress else 0f,
                                // provide live player timeline so slider logic in MemoCard can operate correctly
                                activePositionMs = if (isActiveMemo) player.currentPosition else null,
                                activeDurationMs = if (isActiveMemo) player.duration.takeIf { it > 0 } else null,
                                isPlaying = isPlaying && isActiveMemo,
                                liked = liked,
                                likeCount = memo.likes,
                                onToggleLike = { onToggleLike(memo) },
                                onPlayPause = { onPlayToggle(memo) },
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
                                onAvatarClick = { onNavigateToProfile(memo.userUid) },
                                onReport = { reason, message ->
                                    scope.launch {
                                        if (myUid != null && mapped.ownerUid == myUid) {
                                            Toast.makeText(context, "You can't report your own post", Toast.LENGTH_SHORT).show()
                                            return@launch
                                        }
                                        val ok = com.example.voice.home.data.VoiceRepo.reportMemo(
                                            memoId = memo.id,
                                            reason = reason,
                                            detail = message,
                                            ownerUid = mapped.ownerUid
                                        )
                                        Toast.makeText(
                                            context,
                                            if (ok) "Report sent" else "Report failed",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                canReport = myUid != null && mapped.ownerUid != myUid,
                                canBlock = myUid != null && mapped.ownerUid != null && mapped.ownerUid != myUid,
                                blocked = mapped.ownerUid != null && blockedByMe.contains(mapped.ownerUid),
                                onToggleBlock = if (myUid != null && mapped.ownerUid != null && mapped.ownerUid != myUid) {
                                    { wantBlock ->
                                        val u = myUid!!
                                        val other = mapped.ownerUid!!
                                        scope.launch {
                                            runCatching {
                                                if (wantBlock) com.example.voice.home.data.VoiceRepo.block(u, other)
                                                else com.example.voice.home.data.VoiceRepo.unblock(u, other)
                                            }
                                        }
                                    }
                                } else null,
                                onDelete = if (myUid == memo.userUid) ({ onDelete(memo) }) else null
                            )
                        }
                    }
                }
            }
            PullRefreshIndicator(
                refreshing = refreshing,
                state = pullRefreshState,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }

    // Confirm delete dialog
    if (pendingDelete != null) {
        val m = pendingDelete!!
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            confirmButton = {
                TextButton(onClick = { onDelete(m) }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
            title = { Text("Delete post?") },
            text = { Text("This will remove the audio file and the post from your profile.") }
        )
    }
}