package com.example.voice.profile

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.voice.home.data.VoiceRepo
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

// viewmodel for public user profile screens
// responsibilities
// - expose profile user and memos for read only view
// - manage viewer scoped listeners such as likes and following set
// - provide actions for follow block and delete delegated to repo
class UserProfileViewModel(
    application: Application
) : AndroidViewModel(application) {

    // viewer uid for the current app user or anonymous session
    private val _viewerUid = MutableStateFlow<String?>(null)
    val viewerUid: StateFlow<String?> = _viewerUid.asStateFlow()

    // target uid of the profile being viewed
    private val _targetUid = MutableStateFlow<String?>(null)

    // ui refreshing flag for pull to refresh
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    // currently viewed profile user data
    private val _user = MutableStateFlow<ProfileUser?>(null)
    val user: StateFlow<ProfileUser?> = _user.asStateFlow()

    // memos exposed for the public profile view
    private val _memos = MutableStateFlow<List<ProfileMemo>>(emptyList())
    val memos: StateFlow<List<ProfileMemo>> = _memos.asStateFlow()

    // whether memos have been loaded at least once
    private val _memosLoaded = MutableStateFlow(false)
    val memosLoaded: StateFlow<Boolean> = _memosLoaded.asStateFlow()

    // memo ids liked by the viewer used for ui state in this screen
    private val _likedIds = MutableStateFlow<Set<String>>(emptySet())
    val likedIds: StateFlow<Set<String>> = _likedIds.asStateFlow()

    // whether viewer is following the target user
    private val _isFollowing = MutableStateFlow(false)
    val isFollowing: StateFlow<Boolean> = _isFollowing.asStateFlow()

    // follower and following counts shown in header
    private val _followersCount = MutableStateFlow(0)
    val followersCount: StateFlow<Int> = _followersCount.asStateFlow()

    private val _followingCount = MutableStateFlow(0)
    val followingCount: StateFlow<Int> = _followingCount.asStateFlow()

    private var regUser: ListenerRegistration? = null
    private var regMemos: ListenerRegistration? = null
    private var regLikes: ListenerRegistration? = null
    private var regFollowingSet: ListenerRegistration? = null
    private var regFollowersCount: ListenerRegistration? = null
    private var regFollowingCount: ListenerRegistration? = null

    init {
        // initial viewer uid resolution anonymous sign in is used when needed
        viewModelScope.launch {
            val auth = Firebase.auth
            val uid = auth.currentUser?.uid
                ?: runCatching { auth.signInAnonymously().await().user?.uid }.getOrNull()
            _viewerUid.value = uid
        }
    }

    fun bind(targetUid: String) {
        if (_targetUid.value == targetUid) return
        _targetUid.value = targetUid

        // reset viewer-scoped computed states; will be recomputed when listeners attach
        _isFollowing.value = false

        attachTargetListeners(targetUid)
        attachViewerScopedListeners(_viewerUid.value, targetUid)

        // best effort discover whether this user has blocked the viewer
        val me = _viewerUid.value
        if (!me.isNullOrBlank() && me != targetUid) {
            VoiceRepo.trackBlockStatusWith(targetUid)
        }
    }

    fun onViewerUidKnown() {
        val target = _targetUid.value
        if (target.isNullOrBlank()) return

        attachViewerScopedListeners(_viewerUid.value, target)

        val me = _viewerUid.value
        if (!me.isNullOrBlank() && me != target) {
            VoiceRepo.trackBlockStatusWith(target)
        }
    }

    fun refresh() {
        val target = _targetUid.value
        if (target.isNullOrBlank()) return

        viewModelScope.launch {
            _refreshing.value = true

            runCatching { UserProfileRepo.fetchUserOnce(target) }
                .onSuccess { u -> if (u != null) _user.value = u }

            runCatching { UserProfileRepo.fetchUserMemosOnce(target) }
                .onSuccess { list ->
                    _memos.value = list
                    _memosLoaded.value = true
                }

            runCatching { UserProfileRepo.fetchCountOnce(target, "followers") }
                .onSuccess { _followersCount.value = it }

            runCatching { UserProfileRepo.fetchCountOnce(target, "following") }
                .onSuccess { _followingCount.value = it }

            delay(250)
            _refreshing.value = false
        }
    }

    fun toggleLike(memoId: String, currentlyLiked: Boolean) {
        val me = _viewerUid.value ?: return
        val target = _targetUid.value ?: return
        if (me.isBlank() || target.isBlank()) return

        // run a background toggle like operation and update local liked ids for optimistic ui
        viewModelScope.launch {
            runCatching { UserProfileRepo.toggleLike(memoId, currentlyLiked, me) }
                .onSuccess {
                    _likedIds.value = if (currentlyLiked) {
                        _likedIds.value - memoId
                    } else {
                        _likedIds.value + memoId
                    }
                }
                .onFailure { e ->
                    Log.e("UserProfileViewModel", "toggleLike failed", e)
                }
        }
    }

    fun toggleFollow(currentlyFollowing: Boolean) {
        val me = _viewerUid.value ?: return
        val target = _targetUid.value ?: return
        if (me.isBlank() || target.isBlank()) return

        // toggle follow state using voice repo and update local flag on success
        viewModelScope.launch {
            if (currentlyFollowing) {
                runCatching { VoiceRepo.unfollow(me, target) }
                    .onSuccess { _isFollowing.value = false }
            } else {
                runCatching { VoiceRepo.follow(me, target) }
                    .onSuccess { _isFollowing.value = true }
            }
        }
    }

    fun blockTarget() {
        val me = _viewerUid.value ?: return
        val target = _targetUid.value ?: return
        if (me.isBlank() || target.isBlank() || me == target) return

        // block target and best effort sever follow relationship
        viewModelScope.launch {
            runCatching { VoiceRepo.block(me, target) }
                .onSuccess {
                    // Best-effort: sever follow relationship immediately.
                    runCatching { VoiceRepo.unfollow(me, target) }
                    _isFollowing.value = false
                }
        }
    }

    fun unblockTarget() {
        val me = _viewerUid.value ?: return
        val target = _targetUid.value ?: return
        if (me.isBlank() || target.isBlank() || me == target) return

        viewModelScope.launch {
            runCatching { VoiceRepo.unblock(me, target) }
        }
    }

    fun deleteMemo(memo: ProfileMemo) {
        // delete memo delegated to repo in background
        viewModelScope.launch {
            runCatching { UserProfileRepo.deleteMemo(memo) }
                .onFailure { e -> Log.e("UserProfileViewModel", "deleteMemo failed", e) }
        }
    }

    private fun attachTargetListeners(targetUid: String) {
        // remove previous target listeners and reset transient state
        regUser?.let { runCatching { it.remove() } }
        regMemos?.let { runCatching { it.remove() } }
        regFollowersCount?.let { runCatching { it.remove() } }
        regFollowingCount?.let { runCatching { it.remove() } }
        regUser = null
        regMemos = null
        regFollowersCount = null
        regFollowingCount = null

        // clear memos loaded flag until new listener provides data
        _memosLoaded.value = false

        regUser = UserProfileRepo.listenUser(targetUid) { u ->
            _user.value = u
        }

        regMemos = UserProfileRepo.listenUserMemos(targetUid) { list ->
            _memos.value = list
            _memosLoaded.value = true
        }

        val db = Firebase.firestore
        regFollowersCount = db.collection("users").document(targetUid)
            .collection("followers")
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.w("UserProfileViewModel", "followers listener error for $targetUid: ${e.message}")
                    _followersCount.value = 0
                } else {
                    _followersCount.value = snap?.size() ?: 0
                }
            }

        regFollowingCount = db.collection("users").document(targetUid)
            .collection("following")
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.w("UserProfileViewModel", "following listener error for $targetUid: ${e.message}")
                    _followingCount.value = 0
                } else {
                    _followingCount.value = snap?.size() ?: 0
                }
            }
    }

    private fun attachViewerScopedListeners(viewerUid: String?, targetUid: String) {
        // Remove previous viewer-scoped listeners
        regLikes?.let { runCatching { it.remove() } }
        regFollowingSet?.let { runCatching { it.remove() } }
        regLikes = null
        regFollowingSet = null

        if (viewerUid.isNullOrBlank()) {
            _likedIds.value = emptySet()
            _isFollowing.value = false
            return
        }

        regLikes = UserProfileRepo.listenMyLikes(viewerUid) { set ->
            _likedIds.value = set
        }

        regFollowingSet = VoiceRepo.listenUserFollowing(viewerUid) { set ->
            val currentTarget = _targetUid.value ?: targetUid
            _isFollowing.value = set.contains(currentTarget)
        }
    }

    override fun onCleared() {
        regUser?.let { runCatching { it.remove() } }
        regMemos?.let { runCatching { it.remove() } }
        regLikes?.let { runCatching { it.remove() } }
        regFollowingSet?.let { runCatching { it.remove() } }
        regFollowersCount?.let { runCatching { it.remove() } }
        regFollowingCount?.let { runCatching { it.remove() } }
        super.onCleared()
    }
}
