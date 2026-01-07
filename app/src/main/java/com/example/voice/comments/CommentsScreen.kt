package com.example.voice.comments

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.pullrefresh.PullRefreshIndicator
import androidx.compose.material.pullrefresh.pullRefresh
import androidx.compose.material.pullrefresh.rememberPullRefreshState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.SubcomposeAsyncImage
import com.example.voice.auth.AuthRepo
import com.example.voice.home.MediaCache
import com.example.voice.home.data.VoiceRepo
import com.example.voice.ui.components.VoiceTopAppBar
import com.example.voice.home.ui.MemoCard
import com.example.voice.home.model.Memo
import com.example.voice.util.displayHandle
import com.example.voice.util.formatRelativeTime
import com.example.voice.util.formatCompactCount
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.Timestamp
import kotlin.math.max
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterialApi::class)
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun CommentsScreen(
    memoId: String,
    highlightCommentId: String? = null,
    highlightReplyId: String? = null,
    innerPadding: PaddingValues = PaddingValues(),
    onBack: () -> Unit,
    onOpenProfile: (String) -> Unit,
) {
    // comments screen composable
    // responsibilities include binding view model state rendering threads and hosting input and playback
    // the layout uses scaffold so the bottom input can adapt across small medium and large devices
    val scope = rememberCoroutineScope()
    val vm: CommentsViewModel = viewModel()

    // snackbar host is used for short lived user feedback without interrupting scrolling
    val snackbarHostState = remember { SnackbarHostState() }

    // auth state drives permissions for sending liking reporting and blocking
    val authUser by AuthRepo.userFlow.collectAsState(initial = AuthRepo.currentUser())
    val myUid = authUser?.uid

    // blocking sets are used to filter content and prevent interactions across all screen sizes
    val blockedByMe by VoiceRepo.blockedByMeFlow.collectAsState(initial = emptySet())
    val blockedEither by VoiceRepo.blockedEitherFlow.collectAsState(initial = emptySet())

    // bind view model when memo id or user changes so switching threads stays correct
    LaunchedEffect(memoId, myUid) {
        vm.bind(memoId, myUid)
    }

    // view model state streams are collected into compose state for reactive ui updates
    val memo by vm.memo.collectAsState()
    val memoLoading by vm.memoLoading.collectAsState()
    val refreshing by vm.refreshing.collectAsState()
    val rawComments by vm.comments.collectAsState()
    val commentsErr by vm.commentsErr.collectAsState()
    val authors by vm.authors.collectAsState()
    val myLikedCommentIds by vm.myLikedCommentIds.collectAsState()
    val myLikedReplyIdsByComment by vm.myLikedReplyIdsByComment.collectAsState()
    val expandedCommentIds by vm.expandedCommentIds.collectAsState()
    val repliesByComment by vm.repliesByComment.collectAsState()
    val repliesHasMoreByComment by vm.repliesHasMoreByComment.collectAsState()
    val repliesTotalByComment by vm.repliesTotalByComment.collectAsState()

    // reply mode state tracks which comment or reply the user is targeting
    var replyModeCommentId by remember { mutableStateOf<String?>(null) }
    var replyModeHandle by remember { mutableStateOf<String?>(null) }
    var replyModeToUid by remember { mutableStateOf<String?>(null) }
    var replyModeToReplyId by remember { mutableStateOf<String?>(null) }

    // player controller is scoped to this screen and manages exoplayer lifecycle and progress
    val playerController = rememberCommentsPlayerController(tag = "CommentsScreen")

    fun togglePlay(m: Memo) {
        if (playerController.isUnderlyingPlaying()) {
            playerController.pause()
        } else {
            scope.launch { playerController.startPlayback(m) }
        }
    }

    // liked memo ids are used by the memo card at the top of the list
    val likedIds by vm.likedMemoIds.collectAsState()

    // pull refresh allows reloading without navigating away and remains usable on compact screens
    val pullRefreshState = rememberPullRefreshState(
        refreshing = refreshing,
        onRefresh = {
            vm.refresh()
        }
    )

    // expanded state controls whether reply threads are shown under a comment
    fun isExpanded(commentId: String) = expandedCommentIds.contains(commentId)

    // visible comments filters out blocked users while keeping list stable for scrolling
    val visibleComments by remember(blockedEither) {
        derivedStateOf {
            val list = rawComments
            if (blockedEither.isEmpty()) list
            else list.filterNot { (_, c) -> c.userUid != null && c.userUid in blockedEither }
        }
    }

    // fetch missing author profiles for display as comments stream in
    LaunchedEffect(visibleComments) {
        val uids = visibleComments.mapNotNull { it.second.userUid }.distinct()
        vm.ensureAuthorsFor(uids)
    }

    // prefetch reply counts so the collapsed see replies chip can show totals
    LaunchedEffect(visibleComments) {
        vm.prefetchReplyCounts(visibleComments.map { it.first })
    }

    // input state is kept in this screen so it survives recomposition and layout changes
    var input by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var sendErr by remember { mutableStateOf<String?>(null) }

    fun enterReplyMode(commentId: String, handle: String?, toUid: String?, toReplyId: String?) {
        replyModeCommentId = commentId
        replyModeHandle = handle?.trim()?.trimStart('@')?.takeIf { it.isNotBlank() }
        replyModeToUid = toUid?.takeIf { it.isNotBlank() }
        replyModeToReplyId = toReplyId?.takeIf { it.isNotBlank() }
        val h = replyModeHandle
        if (!h.isNullOrBlank()) {
            val prefix = "@${h}"
            if (!input.trimStart().startsWith(prefix)) {
                input = if (input.isBlank()) "$prefix " else "$prefix ${input.trimStart()}"
            }
        }
        // ensure thread is visible and preload its replies so the user sees context on all screen sizes
        vm.setExpanded(commentId, true)
        scope.launch {
            vm.loadRepliesFirst(commentId)
        }
    }

    fun exitReplyMode() {
        val h = replyModeHandle
        if (!h.isNullOrBlank()) {
            val prefix = "@${h}"
            val trimmedStart = input.trimStart()
            if (trimmedStart.startsWith(prefix)) {
                input = trimmedStart.removePrefix(prefix).trimStart()
            }
        }
        // clear reply mode state when exiting so the input bar returns to comment mode
        replyModeCommentId = null
        replyModeHandle = null
        replyModeToUid = null
        replyModeToReplyId = null
    }

    fun trySend() {
        val text = input.trim()
        if (text.isBlank() || sending) return

        val memoOwner = memo?.ownerUid
        if (!memoOwner.isNullOrBlank() && memoOwner in blockedEither) {
            scope.launch { snackbarHostState.showSnackbar("Can't interact with blocked user") }
            return
        }

        // flip sending state while we attempt to post so double taps do not create duplicates
        sending = true
        sendErr = null
        scope.launch {
            val targetCommentId = replyModeCommentId
            val targetHandle = replyModeHandle
            val targetToUid = replyModeToUid
            val targetToReplyId = replyModeToReplyId

            // prevent sending if the target user is blocked to avoid accidental interactions
            if (!targetToUid.isNullOrBlank() && targetToUid in blockedEither) {
                sending = false
                snackbarHostState.showSnackbar("Can't interact with blocked user")
                return@launch
            }

            val result = if (!targetCommentId.isNullOrBlank()) {
                vm.addReply(
                    commentId = targetCommentId,
                    text = text,
                    replyToHandle = targetHandle,
                    replyToUid = targetToUid,
                    replyToReplyId = targetToReplyId
                )
            } else {
                vm.addComment(text)
            }

            // handle success by clearing input and refreshing thread when replying
            result.onSuccess {
                input = ""
                if (!targetCommentId.isNullOrBlank()) {
                    // refresh the thread so the new reply appears in place without manual reload
                    vm.loadRepliesFirst(targetCommentId)
                    exitReplyMode()
                }
            }
                .onFailure { e ->
                    sendErr = e.message
                }
            sending = false
        }
    }

    // list state is used for scroll position and highlight navigation
    val listState = rememberLazyListState()
    val didAutoScroll = remember(memoId, highlightCommentId, highlightReplyId) { mutableStateOf(false) }

    // auto scroll is used when opening a deep link to a specific comment or reply
    LaunchedEffect(highlightCommentId, highlightReplyId, visibleComments.size, commentsErr) {
        val targetCommentId = highlightCommentId
        if (targetCommentId.isNullOrBlank()) return@LaunchedEffect
        if (didAutoScroll.value) return@LaunchedEffect

        val idx = visibleComments.indexOfFirst { it.first == targetCommentId }
        if (idx < 0) return@LaunchedEffect

        // ensure thread is expanded and replies are loaded so reply highlight is visible
        vm.setExpanded(targetCommentId, true)
        vm.loadRepliesFirst(targetCommentId)

        val targetReplyId = highlightReplyId
        if (!targetReplyId.isNullOrBlank()) {
            var safety = 0
            while (safety < 12) {
                val replies = repliesByComment[targetCommentId].orEmpty()
                if (replies.any { it.first == targetReplyId }) break
                val hasMore = repliesHasMoreByComment[targetCommentId] == true
                if (!hasMore) break
                vm.loadRepliesMore(targetCommentId)
                safety++
            }
        }

        val base = 1 + (if (!commentsErr.isNullOrBlank()) 1 else 0)
        runCatching { listState.animateScrollToItem((base + idx).coerceAtLeast(0)) }
        didAutoScroll.value = true
    }

    Scaffold(
        // keep scaffold from injecting system bar insets so we dont stack paddings in this nested screen
        contentWindowInsets = WindowInsets(0),
        topBar = {
            // top app bar provides back navigation and consistent title spacing
            VoiceTopAppBar(title = "Comments", onBack = onBack)
        },
        // snackbar host surfaces transient messages without shifting layout on small screens
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            // bottom input bar is hosted in scaffold so it remains anchored across device sizes
            CommentsInputBar(
                myUid = myUid,
                input = input,
                onInputChange = { input = it },
                sending = sending,
                sendErr = sendErr,
                replyModeHandle = replyModeHandle,
                isInReplyMode = !replyModeCommentId.isNullOrBlank(),
                onCancelReply = { exitReplyMode() },
                onSend = { trySend() },
                bottomBarPadding = innerPadding.calculateBottomPadding() + 1.dp
            )
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(pad)
                .pullRefresh(pullRefreshState)
        ) {
            // lazy column renders comment threads efficiently and supports long lists
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
            ) {
                item {
                    val m = memo
                    when {
                        memoLoading -> {
                            Surface(shape = MaterialTheme.shapes.large, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                                Box(Modifier.padding(16.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator()
                                }
                            }
                        }
                        m == null -> {
                            Surface(shape = MaterialTheme.shapes.large, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                                Box(Modifier.padding(16.dp), contentAlignment = Alignment.Center) { Text("Post not found") }
                            }
                        }
                        else -> {
                            val liked = likedIds.contains(m.id)
                            val authorUid = m.ownerUid
                            val viewerUid = myUid
                            val canBlock = viewerUid != null && authorUid != null && authorUid != viewerUid
                            val isBlocked = authorUid != null && blockedByMe.contains(authorUid)

                            if (authorUid != null && authorUid in blockedEither) {
                                Surface(shape = MaterialTheme.shapes.large, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                                    Box(Modifier.padding(18.dp), contentAlignment = Alignment.Center) {
                                        Text("This post isn't available.")
                                    }
                                }
                                return@item
                            }
                            val onToggleBlockFn: ((Boolean) -> Unit)? = if (canBlock) {
                                { wantBlock ->
                                    scope.launch {
                                        val ok = runCatching {
                                            if (wantBlock) VoiceRepo.block(viewerUid!!, authorUid!!)
                                            else VoiceRepo.unblock(viewerUid!!, authorUid!!)
                                        }.isSuccess
                                        snackbarHostState.showSnackbar(
                                            if (ok) {
                                                if (wantBlock) "User blocked" else "User unblocked"
                                            } else {
                                                "Action failed"
                                            }
                                        )
                                    }
                                }
                            } else null
                            MemoCard(
                                memo = m,
                                isActive = true,
                                progress = playerController.progress,
                                activePositionMs = playerController.activePosMs,
                                activeDurationMs = playerController.activeDurMs,
                                isPlaying = playerController.isPlaying,
                                liked = liked,
                                likeCount = max(0, m.likes),
                                onToggleLike = {
                                    val u = myUid ?: return@MemoCard
                                    val a = authorUid
                                    if (a != null && a in blockedEither) {
                                        scope.launch { snackbarHostState.showSnackbar("Can't interact with blocked user") }
                                        return@MemoCard
                                    }
                                    vm.toggleMemoLike(m.id, !liked)
                                },
                                onPlayPause = { togglePlay(m) },
                                onSeek = { ms -> playerController.seekTo(ms) },
                                playbackSpeed = playerController.playbackSpeed,
                                onSetPlaybackSpeed = { speed ->
                                    playerController.setSpeed(speed)
                                },
                                isFollowing = false,
                                showFollow = false,
                                onToggleFollow = null,
                                onAvatarClick = { m.ownerUid?.let(onOpenProfile) },
                                onOpenComments = null,
                                onReport = { reason, message ->
                                    scope.launch {
                                        val a = authorUid
                                        val me = myUid
                                        if (!me.isNullOrBlank() && a == me) {
                                            snackbarHostState.showSnackbar("You can't report your own post")
                                            return@launch
                                        }
                                        if (a != null && a in blockedEither) {
                                            snackbarHostState.showSnackbar("Can't interact with blocked user")
                                            return@launch
                                        }
                                        val ok = runCatching { VoiceRepo.reportMemo(m.id, reason, message, ownerUid = a) }
                                            .getOrDefault(false)
                                        snackbarHostState.showSnackbar(if (ok) "Report sent" else "Report failed")
                                    }
                                },
                                canReport = !myUid.isNullOrBlank() && authorUid != myUid,
                                canBlock = canBlock,
                                blocked = isBlocked,
                                onToggleBlock = onToggleBlockFn,
                                onDelete = null
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }

                if (!commentsErr.isNullOrBlank()) {
                    item {
                        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = commentsErr!!,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { vm.dismissCommentsError() }) { Text("Dismiss") }
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }

                if (visibleComments.isEmpty()) {
                    item {
                        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                            Box(Modifier.padding(16.dp), contentAlignment = Alignment.Center) {
                                Text("No comments yet")
                            }
                        }
                    }
                } else {
                    items(
                        items = visibleComments,
                        key = { it.first }
                    ) { (id, c) ->
                        val uid = c.userUid.orEmpty()
                        val a = authors[uid]

                        val liked = myUid != null && myLikedCommentIds.contains(id)
                        val likeCount = (c.likes ?: 0L).toInt().coerceAtLeast(0)

                        val expanded = isExpanded(id)
                        val replies = repliesByComment[id].orEmpty()
                        val hasMore = repliesHasMoreByComment[id] == true
                        val likedReplyIds = myLikedReplyIdsByComment[id].orEmpty()

                        // disable report action for comment authors so users cannot report their own comments
                        // this computes permission based on viewer identity and comment author
                        CommentThreadCard(
                            commentId = id,
                            memoId = memoId,
                            uid = uid,
                            displayName = a?.displayName,
                            handle = a?.handle,
                            avatarUrl = a?.avatarUrl,
                            createdAt = c.createdAt,
                            text = c.text,
                            likeCount = likeCount,
                            liked = liked,
                            viewerUid = myUid,
                            blockedEither = blockedEither,
                            blockedByMe = blockedByMe,
                            onToggleBlockUser = { targetUid, wantBlock ->
                                val u = myUid ?: return@CommentThreadCard
                                if (targetUid.isBlank() || targetUid == u) return@CommentThreadCard
                                scope.launch {
                                    val ok = runCatching {
                                        if (wantBlock) VoiceRepo.block(u, targetUid) else VoiceRepo.unblock(u, targetUid)
                                    }.isSuccess
                                    snackbarHostState.showSnackbar(
                                        if (ok) {
                                            if (wantBlock) "User blocked" else "User unblocked"
                                        } else {
                                            "Action failed"
                                        }
                                    )
                                }
                            },
                            onToggleLike = {
                                val u = myUid ?: return@CommentThreadCard
                                if (uid.isNotBlank() && uid in blockedEither) {
                                    scope.launch { snackbarHostState.showSnackbar("Can't interact with blocked user") }
                                    return@CommentThreadCard
                                }
                                vm.toggleCommentLike(id, wantLike = !liked)
                            },
                            expanded = expanded,
                            onToggleExpanded = {
                                scope.launch {
                                    val nowExpanded = !expanded
                                    vm.setExpanded(id, nowExpanded)
                                    if (nowExpanded) {
                                        vm.loadRepliesFirst(id)
                                    }
                                }
                            },
                            replies = replies,
                            repliesAuthors = authors,
                            likedReplyIds = likedReplyIds,
                            repliesTotal = repliesTotalByComment[id],
                            canReport = myUid != null && uid != myUid,
                            onReportComment = { reason, message ->
                                if (myUid == null) return@CommentThreadCard
                                // prevent reporting your own comment
                                if (uid.isNotBlank() && uid == myUid) {
                                    scope.launch { snackbarHostState.showSnackbar("You can't report your own post") }
                                    return@CommentThreadCard
                                }
                                if (uid.isNotBlank() && uid in blockedEither) {
                                    scope.launch { snackbarHostState.showSnackbar("Can't interact with blocked user") }
                                    return@CommentThreadCard
                                }
                                scope.launch {
                                    val ok = runCatching { VoiceRepo.reportComment(memoId, id, reason, message) }
                                        .getOrDefault(false)
                                    if (!ok) Log.w("CommentsScreen", "reportComment failed")
                                    snackbarHostState.showSnackbar(if (ok) "Report sent" else "Report failed")
                                }
                            },
                            onReportReply = { replyId, reason, message ->
                                if (myUid == null) return@CommentThreadCard
                                scope.launch {
                                    val rUid = repliesByComment[id].orEmpty().firstOrNull { it.first == replyId }?.second?.userUid
                                    // prevent reporting your own reply
                                    if (!rUid.isNullOrBlank() && rUid == myUid) {
                                        snackbarHostState.showSnackbar("You can't report your own post")
                                        return@launch
                                    }
                                    if (!rUid.isNullOrBlank() && rUid in blockedEither) {
                                        snackbarHostState.showSnackbar("Can't interact with blocked user")
                                        return@launch
                                    }
                                    val ok = runCatching { VoiceRepo.reportReply(memoId, id, replyId, reason, message) }
                                        .getOrDefault(false)
                                    if (!ok) Log.w("CommentsScreen", "reportReply failed")
                                    snackbarHostState.showSnackbar(if (ok) "Report sent" else "Report failed")
                                }
                            },
                            // allow deleting your own comment
                            onDeleteComment = {
                                if (myUid == null) return@CommentThreadCard
                                // only the comment author may delete the comment
                                if (uid.isNotBlank() && uid != myUid) {
                                    scope.launch { snackbarHostState.showSnackbar("Can't delete other user's comment") }
                                    return@CommentThreadCard
                                }
                                scope.launch {
                                    val ok = runCatching { CommentsRepo.deleteComment(memoId, id) }.getOrDefault(false)
                                    snackbarHostState.showSnackbar(if (ok) "Deleted" else "Delete failed")
                                }
                            },
                            // allow deleting your own reply via callback
                            onDeleteReply = { replyId ->
                                if (myUid == null) return@CommentThreadCard
                                scope.launch {
                                    val rUid = repliesByComment[id].orEmpty().firstOrNull { it.first == replyId }?.second?.userUid
                                    if (!rUid.isNullOrBlank() && rUid != myUid) {
                                        snackbarHostState.showSnackbar("Can't delete other user's reply")
                                        return@launch
                                    }
                                    val ok = runCatching { CommentsRepo.deleteReply(memoId, id, replyId) }.getOrDefault(false)
                                    snackbarHostState.showSnackbar(if (ok) "Deleted" else "Delete failed")
                                }
                            },
                            onLoadMoreReplies = {
                                vm.loadRepliesMore(id)
                            },
                            hasMoreReplies = hasMore,
                            onShowLessReplies = {
                                vm.loadRepliesFirst(id)
                            },
                            onReplyTo = { targetHandle, targetUid, targetReplyId ->
                                if (!targetUid.isNullOrBlank() && targetUid in blockedEither) {
                                    scope.launch { snackbarHostState.showSnackbar("Can't interact with blocked user") }
                                    return@CommentThreadCard
                                }
                                // default to comment author if handle is null
                                enterReplyMode(
                                    commentId = id,
                                    handle = targetHandle ?: a?.handle,
                                    toUid = targetUid,
                                    toReplyId = targetReplyId
                                )
                            },
                            onToggleReplyLike = { replyId, wantLike ->
                                val u = myUid ?: return@CommentThreadCard
                                val rUid = repliesByComment[id].orEmpty().firstOrNull { it.first == replyId }?.second?.userUid
                                if (!rUid.isNullOrBlank() && rUid in blockedEither) {
                                    scope.launch { snackbarHostState.showSnackbar("Can't interact with blocked user") }
                                    return@CommentThreadCard
                                }
                                vm.toggleReplyLike(id, replyId, wantLike)
                            },
                            onOpenProfile = onOpenProfile,
                            onOpenHandle = { h ->
                                scope.launch {
                                    val targetUid = runCatching { CommentsRepo.resolveUidByHandle(h) }.getOrNull()
                                    if (!targetUid.isNullOrBlank()) onOpenProfile(targetUid)
                                }
                            },
                            highlight = highlightCommentId == id,
                            highlightReplyId = if (highlightCommentId == id) highlightReplyId else null
                        )
                    }
                }
            }

            // pull refresh indicator is anchored to the top so it remains visible during scroll
            PullRefreshIndicator(
                refreshing = refreshing,
                state = pullRefreshState,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }
}