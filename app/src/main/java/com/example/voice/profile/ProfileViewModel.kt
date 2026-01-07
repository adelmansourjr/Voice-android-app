package com.example.voice.profile

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.voice.home.data.VoiceRepo
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

// viewmodel for profile screens and related ui state management
// responsibilities
// - expose flows for profile user data counts and lists
// - manage listeners for user document followers and memos
// - orchestrate refresh flows and best effort data fetches
// design notes
// - favor best effort reads with server then default fallback to improve reliability
// - keep ui state in mutable state flows to make ui observation straightforward
// - remove listeners on profile switch to avoid leaking resources
class ProfileViewModel(
    application: Application
) : AndroidViewModel(application) {

    // authenticated uid observed at startup and used as current user context
    private val _myUid = MutableStateFlow<String?>(null)
    val myUid: StateFlow<String?> = _myUid.asStateFlow()

    // requested target uid passed from navigation so viewmodel can resolve which profile to show
    private val _requestedTargetUid = MutableStateFlow<String?>(null)

    // resolved profile uid that is currently bound to listeners and ui data
    private val _profileUid = MutableStateFlow<String?>(null)
    val profileUid: StateFlow<String?> = _profileUid.asStateFlow()

    // ui refreshing state used by pull to refresh and progress indicators
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    // current profile user object observed by ui
    private val _user = MutableStateFlow<ProfileUser?>(null)
    val user: StateFlow<ProfileUser?> = _user.asStateFlow()

    // follower and following counts displayed in profile header
    private val _followersCount = MutableStateFlow(0)
    val followersCount: StateFlow<Int> = _followersCount.asStateFlow()

    private val _followingCount = MutableStateFlow(0)
    val followingCount: StateFlow<Int> = _followingCount.asStateFlow()

    // memos authored by the profile user shown in timeline
    private val _memos = MutableStateFlow<List<ProfileMemo>>(emptyList())
    val memos: StateFlow<List<ProfileMemo>> = _memos.asStateFlow()

    // flag to indicate whether memos have been loaded at least once
    private val _memosLoaded = MutableStateFlow(false)
    val memosLoaded: StateFlow<Boolean> = _memosLoaded.asStateFlow()

    // set of memo ids liked by current user used for heart toggles
    private val _likedIds = MutableStateFlow<Set<String>>(emptySet())
    val likedIds: StateFlow<Set<String>> = _likedIds.asStateFlow()

    // set of memo ids liked by the profile user used for likes tab
    private val _profileLikedIds = MutableStateFlow<Set<String>>(emptySet())
    val profileLikedIds: StateFlow<Set<String>> = _profileLikedIds.asStateFlow()

    // memo models for memos the profile user liked shown in likes tab
    private val _profileLikedMemos = MutableStateFlow<List<ProfileMemo>>(emptyList())
    val profileLikedMemos: StateFlow<List<ProfileMemo>> = _profileLikedMemos.asStateFlow()

    // flag to indicate likes tab data loaded state
    private val _likesLoaded = MutableStateFlow(false)
    val likesLoaded: StateFlow<Boolean> = _likesLoaded.asStateFlow()

    // map of memo owner uids to profileuser used to show owner details in likes tab
    private val _profileOwners = MutableStateFlow<Map<String, ProfileUser>>(emptyMap())
    val profileOwners: StateFlow<Map<String, ProfileUser>> = _profileOwners.asStateFlow()

    // listener registrations for active profile subscriptions
    private var regUser: ListenerRegistration? = null
    private var regFollowers: ListenerRegistration? = null
    private var regFollowing: ListenerRegistration? = null
    private var regMemos: ListenerRegistration? = null
    private var regMyLikes: ListenerRegistration? = null
    private var regProfileLikedIds: ListenerRegistration? = null

    // background job used to load liked memo details without blocking ui
    private var likesJob: Job? = null

    init {
        viewModelScope.launch {
            val uid = runCatching { ProfileRepo.ensureUid() }.getOrNull()
            _myUid.value = uid
            resolveAndBindProfileUid()
            attachMyLikesListener(uid)
        }
    }

    // init sequence fetches current auth uid then binds profile listeners and my likes
    // using best effort listeners reduces initial latency for ui

    fun bind(targetUid: String?) {
        _requestedTargetUid.value = targetUid
        resolveAndBindProfileUid()
    }

    // bind is called from navigation to request showing another user's profile
    // it updates requested target and triggers listener rebind when needed

    fun refresh() {
        val pUid = _profileUid.value
        val mUid = _myUid.value
        if (pUid.isNullOrBlank()) return

        // perform a full refresh sequence reading server then default fallbacks
        viewModelScope.launch {
            _refreshing.value = true

            runCatching { ProfileRepo.fetchUserOnce(pUid) }
                .onSuccess { u -> if (u != null) _user.value = u }

            runCatching { ProfileRepo.fetchUserMemosOnce(pUid) }
                .onSuccess { list ->
                    _memos.value = list
                    _memosLoaded.value = true
                }

            runCatching { ProfileRepo.fetchCountOnce(pUid, "followers") }
                .onSuccess { _followersCount.value = it }

            runCatching { ProfileRepo.fetchCountOnce(pUid, "following") }
                .onSuccess { _followingCount.value = it }

            // likes tab data is best effort and not strictly required for core ui
            runCatching { ProfileRepo.fetchUserLikedMemoIdsOnce(pUid) }
                .onSuccess { set ->
                    _profileLikedIds.value = set
                    updateLikesTabFromIds(set)
                }

            // my likes state loaded best effort from server when authenticated
            if (!mUid.isNullOrBlank()) {
                runCatching {
                    Firebase.firestore.collection("userLikes").document(mUid).collection("memos")
                        .get(Source.SERVER).await()
                }.onSuccess { snap ->
                    _likedIds.value = snap.documents.map { it.id }.toSet()
                }
            }

            // short delay to allow ui transitions to settle
            delay(250)
            _refreshing.value = false
        }
    }

    fun toggleLike(memo: ProfileMemo, currentlyLiked: Boolean) {
        val uid = _myUid.value ?: return
        if (uid.isBlank()) return

        // launch an async toggle to update server and optimistic ui locally
        viewModelScope.launch {
            runCatching { ProfileRepo.toggleLike(memo, uid, currentlyLiked) }
                .onSuccess {
                    _likedIds.value = if (currentlyLiked) {
                        _likedIds.value - memo.id
                    } else {
                        _likedIds.value + memo.id
                    }
                }
                .onFailure { e ->
                    Log.e("ProfileViewModel", "toggleLike failed", e)
                }
        }
    }

    fun deleteMemo(memo: ProfileMemo) {
        // perform owner initiated delete without blocking ui
        viewModelScope.launch {
            runCatching { ProfileRepo.deleteMemo(memo) }
                .onFailure { e -> Log.e("ProfileViewModel", "deleteMemo failed", e) }
        }
    }

    private fun resolveAndBindProfileUid() {
        val target = _requestedTargetUid.value
        val me = _myUid.value
        val resolved = target ?: me
        if (resolved.isNullOrBlank()) return
        if (_profileUid.value == resolved) return

        _profileUid.value = resolved
        // attach listeners for the resolved profile and reset transient ui flags
        attachProfileListeners(resolved)

        // reset likes loaded flag when switching profile to indicate reload needed
        _likesLoaded.value = false
    }

    private fun attachMyLikesListener(myUid: String?) {
        regMyLikes?.let { runCatching { it.remove() } }
        regMyLikes = null

        if (myUid.isNullOrBlank()) {
            // clear likes when no authenticated user is available
            _likedIds.value = emptySet()
            return
        }

        // install listener to keep local liked ids in sync with server
        regMyLikes = ProfileRepo.listenMyLikes(myUid) { set ->
            _likedIds.value = set
        }
    }

    private fun attachProfileListeners(profileUid: String) {
        // remove previous profile listeners and cancel background jobs
        regUser?.let { runCatching { it.remove() } }
        regFollowers?.let { runCatching { it.remove() } }
        regFollowing?.let { runCatching { it.remove() } }
        regMemos?.let { runCatching { it.remove() } }
        regProfileLikedIds?.let { runCatching { it.remove() } }
        regUser = null
        regFollowers = null
        regFollowing = null
        regMemos = null
        regProfileLikedIds = null

        likesJob?.cancel()
        likesJob = null

        // reset transient ui state prior to installing new listeners
        _memosLoaded.value = false
        _likesLoaded.value = false
        _profileOwners.value = emptyMap()

        // user document listener keeps header in sync with server edits
        regUser = ProfileRepo.listenUser(profileUid) { u ->
            _user.value = u
        }

        val db = Firebase.firestore
        // followers and following counts are simple snapshot listeners for fast updates
        regFollowers = db.collection("users").document(profileUid)
            .collection("followers")
            .addSnapshotListener { snap, _ ->
                _followersCount.value = snap?.size() ?: 0
            }

        regFollowing = db.collection("users").document(profileUid)
            .collection("following")
            .addSnapshotListener { snap, _ ->
                _followingCount.value = snap?.size() ?: 0
            }

        // memos listener keeps timeline updated without manual refresh
        regMemos = ProfileRepo.listenUserMemos(profileUid) { list ->
            _memos.value = list
            _memosLoaded.value = true
        }

        // listen to profile liked ids and update likes tab details when available
        regProfileLikedIds = ProfileRepo.listenUserLikedMemoIds(profileUid) { set ->
            _profileLikedIds.value = set
            updateLikesTabFromIds(set)
        }
    }

    private fun updateLikesTabFromIds(ids: Set<String>) {
        likesJob?.cancel()
        likesJob = viewModelScope.launch {
            try {
                _likesLoaded.value = false

                val list = ProfileRepo.fetchMemosByIds(ids.toList())
                _profileLikedMemos.value = list
                _likesLoaded.value = true

                val ownerUids = list.mapNotNull { it.userUid }.distinct()
                if (ownerUids.isNotEmpty()) {
                    val owners = runCatching { ProfileRepo.fetchUsersByUids(ownerUids) }
                        .getOrElse { e ->
                            Log.e("ProfileViewModel", "fetchUsersByUids failed", e)
                            emptyMap()
                        }
                    _profileOwners.value = owners

                    // Best-effort: discover whether any owners have blocked me.
                    VoiceRepo.trackBlockStatusesWith(ownerUids)
                } else {
                    _profileOwners.value = emptyMap()
                }
            } catch (e: Exception) {
                // on failure clear likes tab data and mark loaded to avoid spinner loops
                Log.e("ProfileViewModel", "updateLikesTabFromIds failed", e)
                _profileLikedMemos.value = emptyList()
                _profileOwners.value = emptyMap()
                _likesLoaded.value = true
            }
        }
    }

    override fun onCleared() {
        regUser?.let { runCatching { it.remove() } }
        regFollowers?.let { runCatching { it.remove() } }
        regFollowing?.let { runCatching { it.remove() } }
        regMemos?.let { runCatching { it.remove() } }
        regMyLikes?.let { runCatching { it.remove() } }
        regProfileLikedIds?.let { runCatching { it.remove() } }
        likesJob?.cancel()
        // clean up any background jobs and listeners to avoid leaks
        super.onCleared()
    }
}
