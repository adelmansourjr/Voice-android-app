package com.example.voice.notifications

// viewmodel for notifications ui
// exposes flows and commands for the notifications screen
// delegates persistence and sync to store and work layers

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.voice.home.data.VoiceRepo
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class NotificationsViewModel(
    application: Application
) : AndroidViewModel(application) {

    private val app: Application = application

    private val myUidFlow = MutableStateFlow<String?>(null)

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    private val _followingSet = MutableStateFlow<Set<String>>(emptySet())
    val followingSet: StateFlow<Set<String>> = _followingSet.asStateFlow()

    private val _pendingFollow = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val pendingFollow: StateFlow<Map<String, Boolean>> = _pendingFollow.asStateFlow()

    val notifications: StateFlow<List<NotificationEntity>> = myUidFlow
        .flatMapLatest { uid ->
            if (uid.isNullOrBlank()) flowOf(emptyList())
            else NotificationsStore.notificationsFlow(app, uid)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var followingReg: ListenerRegistration? = null

    init {
        viewModelScope.launch {
            notifications.collect { list ->
                val uids = list.mapNotNull { it.actorUid?.takeIf { u -> u.isNotBlank() } }.distinct()
                if (uids.isNotEmpty()) {
                    VoiceRepo.trackBlockStatusesWith(uids)
                }
            }
        }
    }

    fun onScreenOpened(myUid: String?) {
        bindUid(myUid)

        val uid = myUid
        if (uid.isNullOrBlank()) return

        viewModelScope.launch {
            // ensure we attempt a sync when this screen is opened
            NotificationsWork.runOnce(app)
        }

        viewModelScope.launch {
            // ensure the on device cache never grows beyond 20 items
            NotificationsStore.trimToMax(app, uid, maxItems = 20)
        }
    }

    fun refresh() {
        viewModelScope.launch {
            _refreshing.value = true
            NotificationsWork.runOnce(app)
            delay(600)
            _refreshing.value = false
        }
    }

    fun markSeen(myUid: String?, notifId: String) {
        viewModelScope.launch {
            NotificationsStore.markSeen(app, myUid, notifId)
        }
    }

    suspend fun markAllSeen(myUid: String?) {
        NotificationsStore.markAllSeen(app, myUid)
    }

    fun toggleFollow(
        myUid: String?,
        targetUid: String,
        currentlyFollowing: Boolean,
        blocked: Boolean
    ) {
        if (blocked) return

        val me = myUid
        if (me.isNullOrBlank()) return

        val want = !currentlyFollowing
        _pendingFollow.value = _pendingFollow.value + (targetUid to want)

        viewModelScope.launch {
            runCatching {
                if (want) VoiceRepo.follow(me, targetUid) else VoiceRepo.unfollow(me, targetUid)
            }
            _pendingFollow.value = _pendingFollow.value - targetUid
        }
    }

    private fun bindUid(uid: String?) {
        if (myUidFlow.value == uid) return
        myUidFlow.value = uid

        followingReg?.let { reg ->
            runCatching { reg.remove() }
            followingReg = null
        }

        if (uid.isNullOrBlank()) {
            _followingSet.value = emptySet()
            _pendingFollow.value = emptyMap()
            return
        }

        followingReg = VoiceRepo.listenUserFollowing(uid) { set ->
            _followingSet.value = set
        }
    }

    override fun onCleared() {
        followingReg?.let { reg ->
            runCatching { reg.remove() }
        }
        followingReg = null
        super.onCleared()
    }
}
