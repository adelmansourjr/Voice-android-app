// file: app/src/main/java/com/example/voice/home/HomeScreen.kt
package com.example.voice.home

import android.app.Application
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.pullrefresh.PullRefreshIndicator
import androidx.compose.material.pullrefresh.pullRefresh
import androidx.compose.material.pullrefresh.rememberPullRefreshState
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.feed.FollowingFeed
import com.example.voice.home.feed.ForYouFeed
import com.example.voice.ui.components.VoiceTopAppBar
import com.example.voice.home.model.Memo
import com.example.voice.home.search.HomeSearchOverlay
import com.example.voice.home.search.HomeSearchViewModel
import com.example.voice.home.search.SearchMode
import com.example.voice.auth.AuthRepo
import com.example.voice.notifications.NotificationsWork
import com.example.voice.notifications.NotificationsStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalMaterialApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun HomeScreen(
    innerPadding: PaddingValues = PaddingValues(),
    onOpenNotifications: () -> Unit,
    onAvatarClick: (String) -> Unit,
    onOpenPost: (authorUid: String?, memoId: String) -> Unit,
    onOpenComments: (memoId: String) -> Unit,
) {
    // home screen composable
    // this composable hosts the main feed and keeps shared state at the screen level
    // state is hoisted here so both pager pages can share playback search and refresh behavior
    // the padding inputs allow the parent tab scaffold to reserve space on compact and large devices

    val context = LocalContext.current
    val user by AuthRepo.userFlow.collectAsState(initial = AuthRepo.currentUser())
    val myUid = user?.uid
    val blockedByMe by VoiceRepo.blockedByMeFlow.collectAsState(initial = emptySet())
    val blockedEither by VoiceRepo.blockedEitherFlow.collectAsState(initial = emptySet())
    val hasUnseen by remember(myUid) { NotificationsStore.hasUnseenFlow(context, myUid) }
        .collectAsState(initial = false)

    // application instance is used for viewmodel factory so the search viewmodel can access repos safely
    val app = remember(context) { context.applicationContext as Application }
    val searchVm: HomeSearchViewModel = viewModel(factory = HomeSearchViewModel.Factory(app))
    val searchState by searchVm.ui.collectAsState()

    // focus manager is used to close the keyboard and end search mode when user navigates away
    val focusManager = LocalFocusManager.current
    val closeSearch: () -> Unit = {
        focusManager.clearFocus(force = true)
        searchVm.close(clearQuery = true)
    }

    val scope = rememberCoroutineScope()
    var refreshing by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableIntStateOf(0) }

    // pull refresh is enabled only when the search overlay is not active to avoid gesture conflicts
    val pullRefreshState = rememberPullRefreshState(refreshing, onRefresh = {
        scope.launch {
            refreshing = true
            refreshKey++
            NotificationsWork.runOnce(context)
            delay(600)
            refreshing = false
        }
    })
    val snackbarHostState = remember { SnackbarHostState() }

    // player factory and cleanup
    // build a single exoplayer instance to enforce one active playback at a time
    // a shared player prevents multiple cards from playing concurrently across pager pages
    // the cached data source is attempted first and falls back to default on devices without cache
    val player = remember {
        val mediaSourceFactory = runCatching {
            val cacheFactory: DataSource.Factory = MediaCache.buildCacheDataSourceFactory(context)
            DefaultMediaSourceFactory(cacheFactory)
        }.getOrElse { e ->
            Log.w("HomeScreen", "Cache factory unavailable, falling back: ${e.message}")
            DefaultMediaSourceFactory(context)
        }

        ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
            .apply { repeatMode = Player.REPEAT_MODE_OFF }
    }

    // disposable effect ties player listener lifetime to the player instance
    // this ensures consistent cleanup on configuration changes and avoids leaking listeners
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    player.seekTo(0)
                    player.playWhenReady = false
                }
            }
        }
        player.addListener(listener)

        onDispose {
            player.removeListener(listener)
            runCatching { player.release() }
        }
    }

    // auth gate for feeds
    // an anonymous user id is created when needed so feed queries have a stable uid
    // this reduces permission edge cases on first boot and keeps behavior consistent across devices
    var uid by remember { mutableStateOf<String?>(null) }
    var authReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        uid = runCatching { VoiceRepo.ensureAnonSignIn() }.getOrNull()
        authReady = true
    }

    // playback state and helpers
    // currentId identifies which memo is active so ui can highlight the correct card
    // progress is sampled frequently for smooth progress bars on fast and slow devices
    // playbackSpeed is stored at screen level so changing it affects the active player immediately
    var currentId by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }   // 0..1
    var isPlaying by remember { mutableStateOf(false) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }

    // progress sampling loop runs only while there is an active memo id
    // the delay is a balance between smoothness and battery usage across low end and high end phones
    LaunchedEffect(player, currentId) {
        while (currentId != null) {
            val dur = player.duration.takeIf { it > 0 } ?: 1L
            progress = (player.currentPosition.toFloat() / dur).coerceIn(0f, 1f)
            isPlaying = player.isPlaying
            delay(60)
        }
        progress = 0f
        isPlaying = false
    }

    // start playback helper
    // resolve a playable url prepare the media item then start exoplayer
    // this keeps the feed composables simple because they only call onPlayPause and onSeek
    suspend fun startPlayback(m: Memo) {
        val url = VoiceRepo.resolvePlayableUrl(m)
        if (url.isNullOrBlank()) {
            Log.e("HomeScreen", "No playable URL for ${m.id}")
            return
        }
        val item = MediaItem.Builder()
            .setUri(url)
            .setCustomCacheKey(m.storagePath ?: m.id)
            .build()

        runCatching {
            player.playbackParameters = PlaybackParameters(playbackSpeed)
            player.setMediaItem(item)
            player.prepare()
            player.play()
            currentId = m.id
            isPlaying = true
        }.onFailure { e ->
            Log.e("HomeScreen", "ExoPlayer start failed: ${e.message}", e)
        }
    }

    // toggle playback for a memo
    // for the active memo toggle play pause
    // for a new memo start playback which updates currentId and resets progress correctly
    fun togglePlay(m: Memo) = scope.launch {
        if (currentId == m.id) {
            if (player.isPlaying) player.pause() else player.play()
            isPlaying = player.isPlaying
        } else {
            startPlayback(m)
        }
    }

    // tabs and search ui
    // tabs are rendered by a pager so swipes work naturally on large and small screens
    // the tab row is hidden while search is active to keep vertical space on compact devices
    val tabs = listOf("For You", "Following")
    val pager = rememberPagerState { tabs.size }

    // background gradient gives depth without adding extra layout nodes
    val bg = Brush.verticalGradient(
        listOf(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.16f),
            MaterialTheme.colorScheme.surface
        )
    )

    // back handler closes search first so the user does not accidentally exit the screen
    BackHandler(enabled = searchState.active) {
        closeSearch()
    }

    // scaffold hosts the top app bar and provides padding to content
    // content padding is combined with innerPadding so the feed does not sit under the app tab bar
    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Color.Transparent)
                    .statusBarsPadding()
            ) {
                // top bar uses transparent container color so the gradient shows through
                VoiceTopAppBar(
                    title = "Voice",
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                    navigationIcon = {
                        // notification icon uses a badge when unseen items exist
                        // badge remains visible on small screens without needing extra text
                        IconButton(onClick = onOpenNotifications) {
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
                    titleContent = {
                        Text("Voice", style = MaterialTheme.typography.headlineLarge)
                    }
                )

                // search bar is placed under the app bar to keep it reachable and consistent
                // spacing is tuned so it does not crowd the tab row on compact devices
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    GlassSearchField(
                        value = searchState.query,
                        onChange = searchVm::setQuery,
                        onFocusChange = { focused -> searchVm.setActive(focused) }
                    )
                }

                // tab row is hidden while search is active to preserve vertical space
                // on larger screens this also reduces redundant controls while overlay is visible
                if (!searchState.active) {
                    TabRow(selectedTabIndex = pager.currentPage) {
                        tabs.forEachIndexed { i, t ->
                            Tab(
                                selected = pager.currentPage == i,
                                onClick = { scope.launch { pager.animateScrollToPage(i) } },
                                text = { Text(t) }
                            )
                        }
                    }
                }
            }
        }
    ) { pad ->
        // content modifier composes scaffold padding with the parent innerPadding
        // this keeps feed content above the bottom app bar regardless of device height
        val contentModifier = Modifier
            .fillMaxSize()
            .background(bg)
            .padding(pad)
            .padding(innerPadding)
            .then(if (!searchState.active) Modifier.pullRefresh(pullRefreshState) else Modifier)

        Box(
            contentModifier
        ) {
            // initial auth ready state shows a lightweight placeholder instead of empty feed
            // this avoids layout jumps across devices with different network speeds
            if (!authReady) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("Loading…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else if (searchState.active) {
                // search overlay takes over the content area and routes selection callbacks upward
                HomeSearchOverlay(
                    state = searchState,
                    onModeChange = searchVm::setMode,
                    onClose = closeSearch,
                    onOpenUser = { u ->
                        searchVm.onUserOpened(u)
                        closeSearch()
                        onAvatarClick(u.uid)
                    },
                    onOpenPost = { memo ->
                        closeSearch()
                        onOpenPost(memo.ownerUid, memo.id)
                    }
                )
            } else {
                // pager hosts two feeds and shares playback callbacks across pages
                // refreshKey forces feed recomposition on pull refresh without losing player state
                HorizontalPager(
                    state = pager,
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    when (page) {
                        // for you feed composes playback controls and interaction callbacks
                        0 -> ForYouFeed(
                            uid = uid,
                            refreshKey = refreshKey,
                            blockedEitherUids = blockedEither,
                            blockedByMeUids = blockedByMe,
                            searchQuery = "",
                            isActiveId = { it == currentId },
                            progressOf = { if (it == currentId) progress else 0f },
                            activePositionMs = { player.currentPosition.takeIf { it >= 0L } },
                            activeDurationMs = { player.duration.takeIf { it > 0L } },
                            activePlaybackSpeed = { playbackSpeed },
                            onSetPlaybackSpeed = { speed ->
                                playbackSpeed = speed
                                player.playbackParameters = PlaybackParameters(speed)
                            },
                            isPlayingActive = { isPlaying },
                            onPlayPause = { togglePlay(it) },
                            onSeek = { memo, ms ->
                                scope.launch {
                                    if (currentId != memo.id) startPlayback(memo)
                                    player.seekTo(ms.coerceAtLeast(0L))
                                }
                            },
                            onToggleLike = { memoId, want ->
                                val u = uid
                                if (u != null) scope.launch { VoiceRepo.toggleLike(u, memoId, want) }
                            },
                            onAvatarClick = onAvatarClick,
                            onToggleFollow = { authorUid, want ->
                                val u = uid
                                if (u != null) scope.launch {
                                    if (want) VoiceRepo.follow(u, authorUid)
                                    else VoiceRepo.unfollow(u, authorUid)
                                }
                            },
                            onReport = { memoId, ownerUid, reason, message ->
                                scope.launch {
                                    val u = uid
                                    if (!u.isNullOrBlank() && ownerUid == u) {
                                        snackbarHostState.showSnackbar("You can't report your own post")
                                        return@launch
                                    }
                                    val ok = VoiceRepo.reportMemo(memoId, reason, message, ownerUid = ownerUid)
                                    snackbarHostState.showSnackbar(if (ok) "Report sent" else "Report failed")
                                }
                            },
                            onOpenComments = onOpenComments
                        )
                        else -> FollowingFeed(
                            refreshKey = refreshKey,
                            blockedEitherUids = blockedEither,
                            blockedByMeUids = blockedByMe,
                            searchQuery = "",
                            isActiveId = { it == currentId },
                            progressOf = { if (it == currentId) progress else 0f },
                            activePositionMs = { player.currentPosition.takeIf { it >= 0L } },
                            activeDurationMs = { player.duration.takeIf { it > 0L } },
                            activePlaybackSpeed = { playbackSpeed },
                            onSetPlaybackSpeed = { speed ->
                                playbackSpeed = speed
                                player.playbackParameters = PlaybackParameters(speed)
                            },
                            isPlayingActive = { isPlaying },
                            onPlayPause = { togglePlay(it) },
                            onSeek = { memo, ms ->
                                scope.launch {
                                    if (currentId != memo.id) startPlayback(memo)
                                    player.seekTo(ms.coerceAtLeast(0L))
                                }
                            },
                            onToggleLike = { memoId, want ->
                                val u = uid
                                if (u != null) scope.launch { VoiceRepo.toggleLike(u, memoId, want) }
                            },
                            onToggleFollow = { authorUid, want ->
                                val u = uid
                                if (u != null) scope.launch {
                                    if (want) VoiceRepo.follow(u, authorUid)
                                    else VoiceRepo.unfollow(u, authorUid)
                                }
                            },
                            onAvatarClick = onAvatarClick,
                            onReport = { memoId, ownerUid, reason, message ->
                                scope.launch {
                                    val u = uid
                                    if (!u.isNullOrBlank() && ownerUid == u) {
                                        snackbarHostState.showSnackbar("You can't report your own post")
                                        return@launch
                                    }
                                    val ok = VoiceRepo.reportMemo(memoId, reason, message, ownerUid = ownerUid)
                                    snackbarHostState.showSnackbar(if (ok) "Report sent" else "Report failed")
                                }
                            },
                            onOpenComments = onOpenComments
                        )
                    }
                }
            }

            // pull refresh indicator is kept at the top center for consistent discovery
            PullRefreshIndicator(
                refreshing = refreshing,
                state = pullRefreshState,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }
}

/* ---------------- Glass search ---------------- */

@Composable
private fun GlassSearchField(
    value: String,
    onChange: (String) -> Unit,
    onFocusChange: (Boolean) -> Unit
) {
    // glass search field composable
    // a rounded container is used so the text field can have transparent indicators
    // this pattern keeps consistent appearance across light and dark themes and across device widths
    val shape = RoundedCornerShape(28.dp)
    val glass = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
    val hair = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
    val focus = LocalFocusManager.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(glass)
            .border(1.dp, hair, shape)
    ) {
        // outlined text field uses transparent container and indicators to blend into glass container
        // singleLine keeps the height stable on compact screens and avoids keyboard overlap issues
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = "Search") },
            trailingIcon = {
                if (value.isNotBlank()) {
                    IconButton(onClick = { onChange("") }) {
                        Icon(Icons.Filled.Close, contentDescription = "Clear")
                    }
                }
            },
            placeholder = { Text("Search people & titles") },
            singleLine = true,
            shape = shape,
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { onFocusChange(it.isFocused) },
            textStyle = MaterialTheme.typography.bodyLarge,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            colors = TextFieldDefaults.colors(
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent,
                errorIndicatorColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                disabledContainerColor = Color.Transparent,
                errorContainerColor = Color.Transparent
            )
        )
    }
}