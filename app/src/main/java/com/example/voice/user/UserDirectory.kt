package com.example.voice.user

import android.util.Log
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/*
 central realtime directory of public user fields

 goal this object keeps a tiny in memory view of public profile fields
 when a user updates displayname handle avatarurl or bio in firestore
 the rest of the app can react without rewriting historical memo or comment documents

 implementation notes
 - uses firestore snapshot listeners per uid
 - deduplicates listeners with a simple reference count so multiple ui nodes can observe the same uid
 - keeps a small in memory cache in users for fast ui reads
*/
object UserDirectory {
    data class PublicUser(
        val uid: String,
        val displayName: String? = null,
        val handle: String? = null,
        val avatarUrl: String? = null,
        val bio: String? = null,
    )

    // simple tag used for logging
    private const val TAG = "UserDirectory"

    // firestore handle used for realtime listeners
    private val db by lazy { Firebase.firestore }

    // internal mutable state flow holding the current cached public users
    // keys are uids and values are the latest observed public fields
    private val _users = MutableStateFlow<Map<String, PublicUser>>(emptyMap())

    // public read only view of cached users for ui consumers
    val users: StateFlow<Map<String, PublicUser>> = _users.asStateFlow()

    // active listener registrations by uid
    private val regs = mutableMapOf<String, ListenerRegistration>()

    // simple reference counts so multiple observers can share one firestore listener
    private val refCounts = mutableMapOf<String, Int>()

    @Synchronized
    fun observe(uid: String?) {
        val u = uid?.trim().orEmpty()
        if (u.isBlank()) return
        // increment observer count for this uid
        val cur = refCounts[u] ?: 0
        refCounts[u] = cur + 1

        // if a listener already exists then no further work is needed
        if (regs.containsKey(u)) return

        // attach a firestore realtime listener for this user document
        // the listener updates the in memory cache whenever the document changes
        regs[u] = db.collection("users").document(u)
            .addSnapshotListener { snap, e ->
                // if firestore reports an error keep the existing cache and log the problem
                if (e != null) {
                    Log.w(TAG, "listen users/$u failed: ${e.message}")
                    return@addSnapshotListener
                }

                // if the document does not exist anymore remove it from the cache
                if (snap == null || !snap.exists()) {
                    _users.update { it - u }
                    return@addSnapshotListener
                }

                // read only the public fields we care about
                val displayName = snap.getString("displayName")
                val handle = snap.getString("handle")
                val avatarUrl = snap.getString("avatarUrl")
                val bio = snap.getString("bio")

                // update the cached map with the latest fields for this uid
                // we replace the entry atomically via the stateflow update helper
                _users.update { curMap ->
                    curMap + (u to PublicUser(u, displayName = displayName, handle = handle, avatarUrl = avatarUrl, bio = bio))
                }
            }
    }

    fun observeAll(uids: Collection<String?>) {
        for (uid in uids) observe(uid)
    }

    @Synchronized
    fun release(uid: String?) {
        val u = uid?.trim().orEmpty()
        if (u.isBlank()) return
        // decrease the observer count and remove the listener when no observers remain
        val cur = refCounts[u] ?: 0
        if (cur <= 1) {
            refCounts.remove(u)
            regs.remove(u)?.let { runCatching { it.remove() } }
            // keep cached user value to avoid ui flicker if the same uid is observed soon after
            return
        }
        // otherwise decrement the reference count
        refCounts[u] = cur - 1
    }

    fun releaseAll(uids: Collection<String?>) {
        for (uid in uids) release(uid)
    }
}
