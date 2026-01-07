package com.example.voice.comments

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.model.Memo
import com.example.voice.user.UserDirectory
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.max

class CommentsViewModel(app: Application) : AndroidViewModel(app) {
    // view model for comments screen
    // responsibilities
    // - maintain realtime lists of comments and replies for a single memo
    // - keep a small author cache via user directory to display names and avatars
    // - provide optimistic ui updates for likes to improve perceived latency
    // design notes
    // - keep listener registrations per resource so they are cleaned up on unbind
    // - use state flows so the ui can collect stable snapshots
    private var boundMemoId: String? = null
    private var boundViewerUid: String? = null

    private var memoReg: ListenerRegistration? = null
    private var commentsReg: ListenerRegistration? = null
    private var likedMemosReg: ListenerRegistration? = null
    private var likedCommentsReg: ListenerRegistration? = null

    private val likedRepliesRegs = mutableMapOf<String, ListenerRegistration>()
    private val repliesRealtimeRegs = mutableMapOf<String, ListenerRegistration>()

    // the memo being viewed
    private val _memo = MutableStateFlow<Memo?>(null)
    val memo: StateFlow<Memo?> = _memo.asStateFlow()

    // loading flag for initial memo fetch
    private val _memoLoading = MutableStateFlow(true)
    val memoLoading: StateFlow<Boolean> = _memoLoading.asStateFlow()

    // indicates a user initiated refresh is in progress
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    // list of comments for the memo represented as pairs of id and doc
    private val _comments = MutableStateFlow<List<Pair<String, CommentDoc>>>(emptyList())
    val comments: StateFlow<List<Pair<String, CommentDoc>>> = _comments.asStateFlow()

    // optional error string to show ui level errors for the comments list
    private val _commentsErr = MutableStateFlow<String?>(null)
    val commentsErr: StateFlow<String?> = _commentsErr.asStateFlow()

    // cached comment authors resolved via user directory and kept up to date
    private val _authors = MutableStateFlow<Map<String, CommentAuthor>>(emptyMap())
    val authors: StateFlow<Map<String, CommentAuthor>> = _authors.asStateFlow()

    // track which author uids this vm cares about so realtime updates can be observed
    private val trackedAuthorUids = MutableStateFlow<Set<String>>(emptySet())
    private var observedAuthorUids: Set<String> = emptySet()

    private val _likedMemoIds = MutableStateFlow<Set<String>>(emptySet())
    val likedMemoIds: StateFlow<Set<String>> = _likedMemoIds.asStateFlow()

    private val _myLikedCommentIds = MutableStateFlow<Set<String>>(emptySet())
    val myLikedCommentIds: StateFlow<Set<String>> = _myLikedCommentIds.asStateFlow()

    private val _myLikedReplyIdsByComment = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val myLikedReplyIdsByComment: StateFlow<Map<String, Set<String>>> = _myLikedReplyIdsByComment.asStateFlow()

    private val _expandedCommentIds = MutableStateFlow<Set<String>>(emptySet())
    val expandedCommentIds: StateFlow<Set<String>> = _expandedCommentIds.asStateFlow()

    private val _repliesByComment = MutableStateFlow<Map<String, List<Pair<String, ReplyDoc>>>>(emptyMap())
    val repliesByComment: StateFlow<Map<String, List<Pair<String, ReplyDoc>>>> = _repliesByComment.asStateFlow()

    private val _repliesLastByComment = MutableStateFlow<Map<String, DocumentSnapshot?>>(emptyMap())
    val repliesLastByComment: StateFlow<Map<String, DocumentSnapshot?>> = _repliesLastByComment.asStateFlow()

    private val _repliesHasMoreByComment = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val repliesHasMoreByComment: StateFlow<Map<String, Boolean>> = _repliesHasMoreByComment.asStateFlow()

    private val _repliesTotalByComment = MutableStateFlow<Map<String, Long>>(emptyMap())
    val repliesTotalByComment: StateFlow<Map<String, Long>> = _repliesTotalByComment.asStateFlow()

    init {
        // keep `_authors` updated as `users/{uid}` documents change
        // combine trackedAuthorUids with the user directory snapshot to build a small author map
        viewModelScope.launch {
            combine(trackedAuthorUids, UserDirectory.users) { tracked, users ->
                tracked
                    .mapNotNull { uid -> users[uid]?.let { uid to it } }
                    .toMap()
            }.collect { latest ->
                if (latest.isEmpty()) return@collect
                _authors.update { cur ->
                    val mapped = latest.mapValues { (_, u) ->
                        // convert directory user to comment author view model type
                        CommentAuthor(
                            displayName = u.displayName,
                            handle = u.handle,
                            avatarUrl = u.avatarUrl
                        )
                    }
                    cur + mapped
                }
            }
        }
    }

    fun bind(memoId: String, viewerUid: String?) {
        val memoChanged = boundMemoId != memoId
        val viewerChanged = boundViewerUid != viewerUid

        if (!memoChanged && !viewerChanged) return

        if (memoChanged) {
            boundMemoId = memoId
            _memo.value = null
            _memoLoading.value = true
            _comments.value = emptyList()
            _commentsErr.value = null
            _authors.value = emptyMap()
            trackedAuthorUids.value = emptySet()
            UserDirectory.releaseAll(observedAuthorUids)
            observedAuthorUids = emptySet()

            memoReg?.remove(); memoReg = null
            commentsReg?.remove(); commentsReg = null

            memoReg = VoiceRepo.listenMemo(memoId) { m ->
                _memo.value = m
                _memoLoading.value = false
                VoiceRepo.trackBlockStatusWith(m?.ownerUid)
            }

            // start listening for comment list updates and capture errors into state
            commentsReg = CommentsRepo.listenComments(
                memoId = memoId,
                onList = { list -> _comments.value = list },
                onError = { e -> _commentsErr.value = e.message }
            )
        }

        if (memoChanged || viewerChanged) {
            boundViewerUid = viewerUid
            rebindViewerListeners()
            syncExpandedListeners()
        }
    }

    fun dismissCommentsError() {
        _commentsErr.value = null
    }

    fun setExpanded(commentId: String, expanded: Boolean) {
        _expandedCommentIds.update { cur ->
            if (expanded) cur + commentId else cur - commentId
        }
        syncExpandedListeners()
    }

    fun refresh() {
        val memoId = boundMemoId ?: return
        if (_refreshing.value) return

        viewModelScope.launch {
            _refreshing.value = true
            _commentsErr.value = null

            runCatching {
                val latest = CommentsRepo.fetchCommentsOnce(memoId)
                _comments.value = latest

                _expandedCommentIds.value = emptySet()
                _repliesByComment.value = emptyMap()
                _repliesLastByComment.value = emptyMap()
                _repliesHasMoreByComment.value = emptyMap()
                _repliesTotalByComment.value = emptyMap()
                _myLikedReplyIdsByComment.value = emptyMap()

                syncExpandedListeners()
            }.onFailure { e ->
                _commentsErr.value = e.message
            }

            delay(250)
            _refreshing.value = false
        }
    }

    fun ensureAuthorsFor(uids: List<String>) {
        val unique = uids.distinct().filter { it.isNotBlank() }
        if (unique.isEmpty()) return

        VoiceRepo.trackBlockStatusesWith(unique)

        // Start realtime listeners; the init{} collector will keep `_authors` current.
        UserDirectory.observeAll(unique)
        observedAuthorUids = observedAuthorUids + unique
        trackedAuthorUids.update { it + unique }

        // Also do a one-shot fill if directory doesn't have them yet (keeps first paint fast).
        val missing = unique.filterNot { UserDirectory.users.value.containsKey(it) }
        if (missing.isEmpty()) return
        viewModelScope.launch {
            runCatching { CommentsRepo.fetchUsersByUids(missing) }
                .onSuccess { map ->
                    if (map.isNotEmpty()) {
                        _authors.update { cur -> cur + map }
                    }
                }
                .onFailure { Log.w("CommentsViewModel", "fetchUsersByUids failed: ${it.message}") }
        }
    }

    fun prefetchReplyCounts(commentIds: List<String>) {
        val memoId = boundMemoId ?: return
        val targets = commentIds
            .distinct()
            .filter { it.isNotBlank() }
            .filterNot { _repliesTotalByComment.value.containsKey(it) }
            .take(40)

        if (targets.isEmpty()) return

        viewModelScope.launch {
            for (commentId in targets) {
                runCatching { CommentsRepo.fetchRepliesCount(memoId, commentId) }
                    .onSuccess { cnt ->
                        _repliesTotalByComment.update { cur -> cur + (commentId to cnt) }
                    }
                    .onFailure { e ->
                        Log.w("CommentsViewModel", "prefetch fetchRepliesCount failed: ${e.message}")
                    }
            }
        }
    }

    fun loadRepliesFirst(commentId: String) {
        val memoId = boundMemoId ?: return

        viewModelScope.launch {
            val page = CommentsRepo.fetchRepliesPage(
                memoId = memoId,
                commentId = commentId,
                limit = 3,
                after = null
            )

            _repliesByComment.update { cur -> cur + (commentId to page.items) }
            _repliesLastByComment.update { cur -> cur + (commentId to page.lastDoc) }
            _repliesHasMoreByComment.update { cur -> cur + (commentId to page.hasMore) }

            if (!_repliesTotalByComment.value.containsKey(commentId)) {
                runCatching { CommentsRepo.fetchRepliesCount(memoId, commentId) }
                    .onSuccess { cnt -> _repliesTotalByComment.update { cur -> cur + (commentId to cnt) } }
                    .onFailure { e -> Log.w("CommentsViewModel", "fetchRepliesCount failed: ${e.message}") }
            }

            val uids = page.items.mapNotNull { it.second.userUid }.distinct()
            ensureAuthorsFor(uids)
        }
    }

    fun loadRepliesMore(commentId: String) {
        val memoId = boundMemoId ?: return

        viewModelScope.launch {
            val after = _repliesLastByComment.value[commentId]
            val page = CommentsRepo.fetchRepliesPage(
                memoId = memoId,
                commentId = commentId,
                limit = 3,
                after = after
            )

            _repliesByComment.update { cur ->
                val existing = cur[commentId].orEmpty()
                cur + (commentId to (existing + page.items))
            }
            _repliesLastByComment.update { cur -> cur + (commentId to page.lastDoc) }
            _repliesHasMoreByComment.update { cur -> cur + (commentId to page.hasMore) }

            runCatching { CommentsRepo.fetchRepliesCount(memoId, commentId) }
                .onSuccess { cnt -> _repliesTotalByComment.update { cur -> cur + (commentId to cnt) } }

            val uids = page.items.mapNotNull { it.second.userUid }.distinct()
            ensureAuthorsFor(uids)
        }
    }

    fun toggleMemoLike(memoId: String, wantLike: Boolean) {
        val uid = boundViewerUid ?: return
        viewModelScope.launch {
            runCatching { VoiceRepo.toggleLike(uid, memoId, wantLike) }
                .onFailure { e -> Log.w("CommentsViewModel", "toggleLike failed: ${e.message}") }
        }
    }

    fun toggleCommentLike(commentId: String, wantLike: Boolean) {
        val uid = boundViewerUid ?: return
        val memoId = boundMemoId ?: return

        // best-effort optimistic update of "liked" set (likes count comes from listener)
        _myLikedCommentIds.update { cur -> if (wantLike) cur + commentId else cur - commentId }

        viewModelScope.launch {
            runCatching { CommentsRepo.toggleCommentLike(uid, memoId, commentId, wantLike) }
                .onFailure { e -> Log.w("CommentsViewModel", "toggleCommentLike failed: ${e.message}") }
        }
    }

    fun toggleReplyLike(commentId: String, replyId: String, wantLike: Boolean) {
        val uid = boundViewerUid ?: return
        val memoId = boundMemoId ?: return

        // optimistic liked set update
        _myLikedReplyIdsByComment.update { cur ->
            val existing = cur[commentId].orEmpty()
            val next = if (wantLike) existing + replyId else existing - replyId
            cur + (commentId to next)
        }

        viewModelScope.launch {
            runCatching { CommentsRepo.toggleReplyLike(uid, memoId, commentId, replyId, wantLike) }
                .onSuccess {
                    // best-effort optimistic local likes count update
                    _repliesByComment.update { cur ->
                        val list = cur[commentId].orEmpty()
                        val updated = list.map { (rid, r) ->
                            if (rid != replyId) rid to r
                            else {
                                val curLikes = (r.likes ?: 0L)
                                val nextLikes = if (wantLike) curLikes + 1L else max(0L, curLikes - 1L)
                                rid to r.copy(likes = nextLikes)
                            }
                        }
                        cur + (commentId to updated)
                    }
                }
                .onFailure { e -> Log.w("CommentsViewModel", "toggleReplyLike failed: ${e.message}") }
        }
    }

    suspend fun addComment(text: String): Result<Unit> {
        val memoId = boundMemoId ?: return Result.failure(IllegalStateException("No memo bound"))
        return runCatching { CommentsRepo.addComment(memoId, text) }
    }

    suspend fun addReply(
        commentId: String,
        text: String,
        replyToHandle: String?,
        replyToUid: String?,
        replyToReplyId: String?
    ): Result<Unit> {
        val memoId = boundMemoId ?: return Result.failure(IllegalStateException("No memo bound"))
        return runCatching {
            CommentsRepo.addReply(
                memoId = memoId,
                commentId = commentId,
                text = text,
                replyToHandle = replyToHandle,
                replyToUid = replyToUid,
                replyToReplyId = replyToReplyId
            )
        }
    }

    private fun rebindViewerListeners() {
        likedMemosReg?.remove(); likedMemosReg = null
        likedCommentsReg?.remove(); likedCommentsReg = null

        _likedMemoIds.value = emptySet()
        _myLikedCommentIds.value = emptySet()

        val uid = boundViewerUid
        val memoId = boundMemoId
        if (uid.isNullOrBlank()) {
            _myLikedReplyIdsByComment.value = emptyMap()
            return
        }

        likedMemosReg = VoiceRepo.listenUserLikes(uid) { set ->
            _likedMemoIds.value = set
        }

        if (!memoId.isNullOrBlank()) {
            likedCommentsReg = CommentsRepo.listenMyLikedComments(uid, memoId) { set ->
                _myLikedCommentIds.value = set
            }
        }
    }

    private fun syncExpandedListeners() {
        val memoId = boundMemoId ?: return
        val expanded = _expandedCommentIds.value

        // Realtime replies listeners
        val toRemoveReplies = repliesRealtimeRegs.keys - expanded
        for (cid in toRemoveReplies) {
            repliesRealtimeRegs.remove(cid)?.remove()
        }
        val toAddReplies = expanded - repliesRealtimeRegs.keys
        for (cid in toAddReplies) {
            repliesRealtimeRegs[cid] = CommentsRepo.listenReplies(
                memoId = memoId,
                commentId = cid,
                onList = { list ->
                    _repliesByComment.update { cur -> cur + (cid to list) }
                    _repliesHasMoreByComment.update { cur -> cur + (cid to false) }
                    _repliesLastByComment.update { cur -> cur + (cid to null) }
                    _repliesTotalByComment.update { cur -> cur + (cid to list.size.toLong()) }

                    val uids = list.mapNotNull { it.second.userUid }.distinct()
                    if (uids.isNotEmpty()) ensureAuthorsFor(uids)
                },
                onError = { e ->
                    Log.w("CommentsViewModel", "listenReplies error: ${e.message}")
                }
            )
        }

        // My liked replies listeners (only when signed in)
        val uid = boundViewerUid
        val desiredLikedReplyKeys = if (uid.isNullOrBlank()) emptySet() else expanded
        val toRemoveLiked = likedRepliesRegs.keys - desiredLikedReplyKeys
        for (cid in toRemoveLiked) {
            likedRepliesRegs.remove(cid)?.remove()
            _myLikedReplyIdsByComment.update { cur -> cur - cid }
        }
        val toAddLiked = desiredLikedReplyKeys - likedRepliesRegs.keys
        for (cid in toAddLiked) {
            likedRepliesRegs[cid] = CommentsRepo.listenMyLikedReplies(uid!!, memoId, cid) { set ->
                _myLikedReplyIdsByComment.update { cur -> cur + (cid to set) }
            }
        }

        if (uid.isNullOrBlank()) {
            // Mirrors old behavior: when signed out clear liked replies map.
            _myLikedReplyIdsByComment.value = emptyMap()
        }
    }

    override fun onCleared() {
        UserDirectory.releaseAll(observedAuthorUids)
        observedAuthorUids = emptySet()

        memoReg?.remove()
        commentsReg?.remove()
        likedMemosReg?.remove()
        likedCommentsReg?.remove()
        likedRepliesRegs.values.forEach { it.remove() }
        repliesRealtimeRegs.values.forEach { it.remove() }
        likedRepliesRegs.clear()
        repliesRealtimeRegs.clear()
        super.onCleared()
    }
}