package com.example.voice.home.data

import android.util.Log
import androidx.compose.ui.graphics.Color
import com.example.voice.home.model.Memo
import com.example.voice.util.normalizeHandle
import com.google.firebase.Timestamp
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await

// firestore dto single source of truth
// this dto mirrors the firestore document shape for memos
// keeping a dto helps isolate conversion logic and handle legacy fields
// no periods or uppercase in these comments as requested
data class MemoDto(
    val userUid: String? = null,          // may be missing on older docs
    val displayName: String? = null,
    val handle: String? = null,
    val title: String? = null,
    val description: String? = null,
    val durationSec: Long? = null,
    val accentHex: String? = null,
    val likes: Long? = 0,
    val createdAt: Timestamp? = null,
    val visibility: String? = null,
    val audioUrl: String? = null,
    val storagePath: String? = null
)

data class ReportDoc(
    val reason: String,
    val detail: String?,
    val ts: FieldValue
)

// helpers
// functions that convert raw firestore fields into ui friendly types
// this includes color parsing and legacy owner inference
private fun parseHex(hex: String?): Color {
    val clean = (hex ?: "#7C83FD").removePrefix("#")
    val argb = when (clean.length) {
        6 -> 0xFF000000.toInt() or clean.toInt(16)
        8 -> clean.toLong(16).toInt()
        else -> 0xFF7C83FD.toInt()
    }
    val a = (argb ushr 24 and 0xFF) / 255f
    val r = (argb ushr 16 and 0xFF) / 255f
    val g = (argb ushr 8 and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    return Color(r, g, b, a)
}

// fallback author from storage path
// some legacy memos do not include the user uid field
// when that happens we try to extract the owner uid from the storage path
private fun ownerFromPath(storagePath: String?): String? {
    if (storagePath.isNullOrBlank()) return null
    val rx = Regex("^/?(?:.*/)?users/([^/]+)/memos/.*$")
    return rx.find(storagePath)?.groupValues?.getOrNull(1)
}

// convert dto to ui model
// perform defaulting for older documents and normalize handles
// calculate a relative minutes ago value from createdAt for display
private fun MemoDto.toUi(id: String): Memo {
    val minutesAgo = createdAt?.let {
        val nowMs = System.currentTimeMillis()
        val then = it.toDate().time
        kotlin.math.max(0, ((nowMs - then) / 60000L).toInt())
    } ?: Int.MAX_VALUE

    return Memo(
        id = id,
        ownerUid = userUid ?: ownerFromPath(storagePath),   // works for legacy docs too
        handle = normalizeHandle(handle) ?: "user",
        displayName = displayName ?: "Unknown",
        title = title ?: "(untitled)",
        description = description,
        minutesAgo = minutesAgo,
        durationSec = ((durationSec ?: 60L).toInt()).coerceAtLeast(1),
        accent = parseHex(accentHex),
        likes = (likes ?: 0L).toInt().coerceAtLeast(0),
        createdAt = createdAt,
        audioUrl = audioUrl,
        storagePath = storagePath
    )
}

// repository
// single object that encapsulates firestore storage and streaming logic for memos
// responsibilities
// - provide flows and listeners for public memos and feeds
// - resolve playable urls via storage when needed
// - manage likes follows and block lists with best effort semantics
// comments in this object explain design choices and tradeoffs
object VoiceRepo {
    private val db by lazy { Firebase.firestore }
    private val auth by lazy { Firebase.auth }
    private val storage by lazy { Firebase.storage }
    private val urlCache = mutableMapOf<String, String>()

    private val _blockedByMeFlow = MutableStateFlow<Set<String>>(emptySet())
    val blockedByMeFlow: StateFlow<Set<String>> = _blockedByMeFlow.asStateFlow()

    // users who have blocked the current user
    // source a: /users/{me}/blockers if present allowed by rules
    // source b: best effort probing /users/{them}/blocked/{me} discovered as we encounter uids
    private val _blockedMeListedFlow = MutableStateFlow<Set<String>>(emptySet())
    private val _blockedMeProbedFlow = MutableStateFlow<Set<String>>(emptySet())
    private val _blockedMeFlow = MutableStateFlow<Set<String>>(emptySet())
    val blockedMeFlow: StateFlow<Set<String>> = _blockedMeFlow.asStateFlow()

    // union of both directions used to hide content
    private val _blockedEitherFlow = MutableStateFlow<Set<String>>(emptySet())
    val blockedEitherFlow: StateFlow<Set<String>> = _blockedEitherFlow.asStateFlow()

    private var blockedListenerForUid: String? = null
    private var blockedReg: ListenerRegistration? = null

    private var blockersListenerForUid: String? = null
    private var blockersReg: ListenerRegistration? = null

    private var blockedMeListenerForUid: String? = null
    private val blockedMeRegs = linkedMapOf<String, ListenerRegistration>()
    private const val MAX_BLOCKED_ME_WATCHERS = 500

    init {
        // init logic
        // the blocked listeners are scoped to the signed in user
        // when auth state changes we rebind listeners to avoid leaking listeners
        auth.addAuthStateListener {
            val uid = it.currentUser?.uid
            bindBlockedListener(uid)
        }
        // bind immediately for the current user if present
        bindBlockedListener(auth.currentUser?.uid)
    }

    private fun bindBlockedListener(uid: String?) {
        // if no uid then clear all per user state and remove listeners
        if (uid.isNullOrBlank()) {
            blockedListenerForUid = null
            blockedReg?.remove()
            blockedReg = null
            _blockedByMeFlow.value = emptySet()

            blockersListenerForUid = null
            blockersReg?.remove()
            blockersReg = null
            _blockedMeListedFlow.value = emptySet()

            blockedMeListenerForUid = null
            blockedMeRegs.values.forEach { runCatching { it.remove() } }
            blockedMeRegs.clear()
            _blockedMeProbedFlow.value = emptySet()
            recomputeBlockedEither()
            return
        }

        // avoid reattaching if already attached for the same uid
        if (blockedListenerForUid == uid && blockedReg != null) return

        // attach listener for uids this user blocked
        blockedListenerForUid = uid
        blockedReg?.remove()
        blockedReg = listenBlockedUids(uid) { set ->
            _blockedByMeFlow.value = set
            recomputeBlockedEither()
        }

        // attach listener for users who blocked this user if allowed by rules
        if (blockersListenerForUid != uid || blockersReg == null) {
            blockersListenerForUid = uid
            blockersReg?.remove()
            blockersReg = listenBlockersUids(uid) { set ->
                _blockedMeListedFlow.value = set
                recomputeBlockedEither()
            }
        }

        // clear per viewer "blocked me" watchers when the current user changes
        if (blockedMeListenerForUid != uid) {
            blockedMeListenerForUid = uid
            blockedMeRegs.values.forEach { runCatching { it.remove() } }
            blockedMeRegs.clear()
            _blockedMeProbedFlow.value = emptySet()
            recomputeBlockedEither()
        }
    }

    private fun recomputeBlockedEither() {
        // recompute union of block sets used to filter content
        val blockedMe = _blockedMeListedFlow.value + _blockedMeProbedFlow.value
        _blockedMeFlow.value = blockedMe
        _blockedEitherFlow.value = _blockedByMeFlow.value + blockedMe
    }

    // best effort start watching whether otheruid has blocked the current user
    // this is discovered lazily when the app encounters content authored by otheruid
    fun trackBlockStatusWith(otherUid: String?) {
        // lazy probe for whether another user has blocked me
        val myUid = auth.currentUser?.uid
        if (myUid.isNullOrBlank()) return
        val other = otherUid?.trim().orEmpty()
        if (other.isBlank() || other == myUid) return

        // avoid duplicating watchers and respect a cap to avoid excessive listeners
        if (blockedMeRegs.containsKey(other)) return
        if (blockedMeRegs.size >= MAX_BLOCKED_ME_WATCHERS) {
            Log.w("VoiceRepo", "trackBlockStatusWith: watcher cap hit ($MAX_BLOCKED_ME_WATCHERS); skipping $other")
            return
        }

        val reg = listenBlockDoc(other, myUid) { blockedMe ->
            val cur = _blockedMeProbedFlow.value
            val next = if (blockedMe) cur + other else cur - other
            if (next != cur) {
                _blockedMeProbedFlow.value = next
                recomputeBlockedEither()
            }
        }

        blockedMeRegs[other] = reg
    }

    fun trackBlockStatusesWith(uids: Iterable<String?>) {
        uids.forEach { trackBlockStatusWith(it) }
    }

    suspend fun ensureAnonSignIn(): String? = try {
        // sign in anonymously when no authenticated user is present
        // this allows the app to interact with firestore with a stable uid
        val uid = auth.currentUser?.uid ?: auth.signInAnonymously().await().user!!.uid
        bindBlockedListener(uid)
        uid
    } catch (e: Exception) {
        Log.e("VoiceRepo", "Anon sign-in failed", e); null
    }

    // resolve an https url usable by exoplayer prefer memo audiourl then storage
    suspend fun resolvePlayableUrl(memo: Memo): String? {
        // resolve an http url usable by exoplayer
        // prefer memo audiourl if it is already an http url
        memo.audioUrl?.let { if (it.startsWith("http")) return it }
        // use an in memory cache to avoid repeated storage calls for the same memo
        urlCache[memo.id]?.let { return it }
        val path = memo.storagePath ?: return null
        return try {
            val ref = storage.reference.child(path)
            val url = ref.downloadUrl.await().toString()
            urlCache[memo.id] = url
            url
        } catch (e: Exception) {
            Log.e("VoiceRepo", "downloadUrl failed for $path", e); null
        }
    }

    // public feed
    fun listenMemo(memoId: String, onMemo: (Memo?) -> Unit): ListenerRegistration {
        // listen to a single memo document and convert it to ui model on changes
        val doc = db.collection("memos").document(memoId)
        val reg = doc.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("VoiceRepo", "listenMemo failed: ${e.message}")
                onMemo(null)
                return@addSnapshotListener
            }
            val m = snap?.toObject(MemoDto::class.java)?.toUi(memoId)
            onMemo(m)
        }
        return object : ListenerRegistration {
            override fun remove() { try { reg.remove() } catch (_: Exception) {} }
        }
    }

    fun listenPublicMemos(onList: (List<Memo>) -> Unit): ListenerRegistration {
        // listen to public memos with a primary ordered query
        // fall back to an unordered realtime listener when composite index issues occur
        val col = db.collection("memos")
        val q = col.whereEqualTo("visibility", "public")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(200)

        var fallbackReg: ListenerRegistration? = null

        val primaryReg = q.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("VoiceRepo", "Primary feed failed: ${e.message}; falling back to unordered realtime listener.", e)
                if (fallbackReg == null) {
                    fallbackReg = col.whereEqualTo("visibility", "public")
                        .limit(200)
                        .addSnapshotListener { s2, e2 ->
                            if (e2 != null) {
                                Log.e("VoiceRepo", "Fallback realtime listener failed", e2)
                                onList(emptyList())
                                return@addSnapshotListener
                            }
                            val items = s2?.documents
                                ?.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
                                ?.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
                                ?.distinctBy { it.id }
                                ?: emptyList()
                            onList(items)
                        }
                }
                return@addSnapshotListener
            }

            // primary listener is healthy so prefer it and remove fallback if present
            fallbackReg?.remove()
            fallbackReg = null

            val items = snap?.documents
                ?.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
                ?.distinctBy { it.id }
                ?: emptyList()
            onList(items)
        }

        return object : ListenerRegistration {
            override fun remove() {
                runCatching { primaryReg.remove() }
                runCatching { fallbackReg?.remove() }
                fallbackReg = null
            }
        }
    }

    suspend fun fetchPublicMemosOnce(limit: Long = 100): List<Memo> = try {
        // fetch a snapshot of public memos once using an ordered query
        val snap = db.collection("memos")
            .whereEqualTo("visibility", "public")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(limit).get().await()
        snap.documents.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
            .distinctBy { it.id }
    } catch (e: Exception) {
        // fallback to a where only query when the ordered fetch fails
        Log.w("VoiceRepo", "Primary fetch failed: ${e.message}; whereOnly fallback.", e)
        try {
            val s2 = db.collection("memos")
                .whereEqualTo("visibility", "public")
                .limit(limit).get().await()
            s2.documents.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
                .sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
                .distinctBy { it.id }
        } catch (_: Exception) { emptyList() }
    }

    // likes
    fun listenUserLikes(uid: String, onSet: (Set<String>) -> Unit): ListenerRegistration =
        db.collection("userLikes").document(uid).collection("memos")
            .addSnapshotListener { snap, _ ->
                onSet(snap?.documents?.map { it.id }?.toSet() ?: emptySet())
            }

    suspend fun toggleLike(uid: String, memoId: String, wantLike: Boolean) {
        // toggle like using a transaction to keep the memo like counter consistent
        val memoRef = db.collection("memos").document(memoId)
        val likeRef = db.collection("userLikes").document(uid).collection("memos").document(memoId)
        val likerRef = db.collection("memos").document(memoId).collection("likers").document(uid)
        db.runTransaction { trx ->
            val curLikes = (trx.get(memoRef).getLong("likes") ?: 0L)
            if (wantLike) {
                // write both user like and a per memo liker record then increment counter
                trx.set(likeRef, mapOf("liked" to true, "ts" to FieldValue.serverTimestamp()))
                trx.set(likerRef, mapOf("ts" to FieldValue.serverTimestamp()))
                trx.update(memoRef, "likes", curLikes + 1L)
            } else {
                // remove both user like and liker record then decrement safely
                trx.delete(likeRef)
                trx.delete(likerRef)
                trx.update(memoRef, "likes", kotlin.math.max(0L, curLikes - 1L))
            }
        }.await()
    }

    // follow graph new plus legacy read

    // live set of author uids the user follows
    // unions both new and legacy paths
    // new path: /users/{uid}/following/{authorUid}
    // legacy path: /userFollowing/{uid}/authors/{authorUid}
    fun listenUserFollowing(uid: String, onSet: (Set<String>) -> Unit): ListenerRegistration {
        // listen to the live set of author uids the user follows
        // prefer the canonical path under /users/{uid}/following to avoid permission issues
        val usersPath = db.collection("users").document(uid).collection("following")
        val reg = usersPath.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("VoiceRepo", "following listen: ${e.message}")
                onSet(emptySet())
                return@addSnapshotListener
            }
            onSet(snap?.documents?.map { it.id }?.toSet() ?: emptySet())
        }
        return object : ListenerRegistration {
            override fun remove() { try { reg.remove() } catch (_: Exception) {} }
        }
    }

    // live set of uids that follow the given user reads /users/{uid}/followers
    fun listenUserFollowers(uid: String, onSet: (Set<String>) -> Unit): ListenerRegistration {
        // live set of uids that follow the given user
        val followersPath = db.collection("users").document(uid).collection("followers")
        val reg = followersPath.addSnapshotListener { snap, e ->
            if (e != null) { Log.w("VoiceRepo", "followers listen: ${e.message}"); onSet(emptySet()); return@addSnapshotListener }
            val ids = snap?.documents?.map { it.id }?.toSet() ?: emptySet()
            onSet(ids)
        }
        return object : ListenerRegistration {
            override fun remove() { try { reg.remove() } catch (_: Exception) {} }
        }
    }

    // write follows to the new path legacy kept read only
    suspend fun follow(uid: String, targetUid: String) {
        if (uid == targetUid) return
        // write to both sides so follower and following lists stay consistent
        val batch = db.batch()
        val followingRef = db.collection("users").document(uid)
            .collection("following").document(targetUid)
        val followerRef = db.collection("users").document(targetUid)
            .collection("followers").document(uid)
        batch.set(followingRef, mapOf("following" to true, "ts" to FieldValue.serverTimestamp()))
        batch.set(followerRef, mapOf("follower" to true, "ts" to FieldValue.serverTimestamp()))
        batch.commit().await()
    }

    suspend fun unfollow(uid: String, targetUid: String) {
        if (uid == targetUid) return
        // remove both sides viewer's following list and target's followers list
        val batch = db.batch()
        val followingRef = db.collection("users").document(uid)
            .collection("following").document(targetUid)
        val followerRef = db.collection("users").document(targetUid)
            .collection("followers").document(uid)
        batch.delete(followingRef)
        batch.delete(followerRef)
        batch.commit().await()
    }

    // blocking

    fun listenBlockedUids(uid: String, onSet: (Set<String>) -> Unit): ListenerRegistration {
        val path = db.collection("users").document(uid).collection("blocked")
        val reg = path.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("VoiceRepo", "blocked listen: ${e.message}")
                onSet(emptySet())
                return@addSnapshotListener
            }
            onSet(snap?.documents?.map { it.id }?.toSet() ?: emptySet())
        }
        return object : ListenerRegistration {
            override fun remove() { try { reg.remove() } catch (_: Exception) {} }
        }
    }

    // best effort users who have blocked uid
    // stored at /users/{uid}/blockers/{blockerUid}
    // if rules deny read we default to empty
    fun listenBlockersUids(uid: String, onSet: (Set<String>) -> Unit): ListenerRegistration {
        val path = db.collection("users").document(uid).collection("blockers")
        val reg = path.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("VoiceRepo", "blockers listen: ${e.message}")
                onSet(emptySet())
                return@addSnapshotListener
            }
            onSet(snap?.documents?.map { it.id }?.toSet() ?: emptySet())
        }
        return object : ListenerRegistration {
            override fun remove() { try { reg.remove() } catch (_: Exception) {} }
        }
    }

    fun listenBlockDoc(ownerUid: String, otherUid: String, onBlocked: (Boolean) -> Unit): ListenerRegistration {
        val doc = db.collection("users").document(ownerUid)
            .collection("blocked").document(otherUid)
        val reg = doc.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w("VoiceRepo", "block doc listen failed: ${e.message}")
                onBlocked(false)
                return@addSnapshotListener
            }
            onBlocked(snap?.exists() == true)
        }
        return object : ListenerRegistration {
            override fun remove() { try { reg.remove() } catch (_: Exception) {} }
        }
    }

    suspend fun block(uid: String, otherUid: String) {
        if (uid == otherUid) return

        // when blocking also unfollow the user if currently following so follow lists and feeds stay consistent
        runCatching {
            unfollow(uid, otherUid)
        }.onFailure { e ->
            Log.w("VoiceRepo", "best-effort unfollow on block failed", e)
        }

        db.collection("users").document(uid)
            .collection("blocked").document(otherUid)
            .set(
                mapOf(
                    "blocked" to true,
                    "ts" to FieldValue.serverTimestamp()
                ),
                SetOptions.merge()
            )
            .await()

        // best effort reciprocal marker so the blocked party can detect it via their own doc path
        // if rules deny cross user writes this safely no ops
        runCatching {
            db.collection("users").document(otherUid)
                .collection("blockers").document(uid)
                .set(mapOf("ts" to FieldValue.serverTimestamp()), SetOptions.merge())
                .await()
        }.onFailure { e ->
            Log.w("VoiceRepo", "blockers write denied/failed", e)
        }
    }

    suspend fun unblock(uid: String, otherUid: String) {
        if (uid == otherUid) return
        db.collection("users").document(uid)
            .collection("blocked").document(otherUid)
            .delete()
            .await()

        runCatching {
            db.collection("users").document(otherUid)
                .collection("blockers").document(uid)
                .delete()
                .await()
        }.onFailure { e ->
            Log.w("VoiceRepo", "blockers delete denied/failed", e)
        }
    }

    // new followed feed listener
    // emits public memos authored by accounts the viewer follows
    // for authors with a proper userUid on memos we attach a per author listener
    // for legacy memos missing userUid we keep a small public stream and filter by storage path
    fun listenFollowedMemos(
        viewerUid: String,
        onList: (List<Memo>) -> Unit
    ): ListenerRegistration {
        // live set of followed author uids
        var following: Set<String> = emptySet()

        // per author listeners mapped by author uid
        val authorRegs = mutableMapOf<String, ListenerRegistration>()
        val perAuthorItems = mutableMapOf<String, List<Memo>>()  // authoruid -> its memos

        // legacy public stream for memos that lack useruid filter these client side
        var legacyReg: ListenerRegistration? = null
        var legacyItems: List<Memo> = emptyList()

        fun rebuildAndEmit() {
            // merge author buckets and legacy items filtered by storage path
            val merged = buildMap<String, Memo> {
                // author buckets
                perAuthorItems.values.flatten().forEach { put(it.id, it) }
                // legacy filter by storage path to infer owner
                if (following.isNotEmpty()) {
                    val owners = following
                    legacyItems.forEach { m ->
                        val owner = m.ownerUid ?: ownerFromPath(m.storagePath)
                        if (owner != null && owners.contains(owner)) put(m.id, m)
                    }
                }
            }.values
                .sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
            onList(merged)
        }

        fun attachForAuthor(authorUid: String) {
            if (authorRegs.containsKey(authorUid)) return
            val q = db.collection("memos")
                .whereEqualTo("visibility", "public")
                .whereEqualTo("userUid", authorUid)   // avoid orderBy to not require composite index
                .limit(150)

            val reg = q.addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.w("VoiceRepo", "author feed($authorUid) failed: ${e.message}")
                    perAuthorItems[authorUid] = emptyList()
                    rebuildAndEmit()
                    return@addSnapshotListener
                }
                val items = snap?.documents
                    ?.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
                    ?: emptyList()
                perAuthorItems[authorUid] = items
                rebuildAndEmit()
            }
            authorRegs[authorUid] = reg
        }

        fun detachForAuthor(authorUid: String) {
            authorRegs.remove(authorUid)?.remove()
            perAuthorItems.remove(authorUid)
        }

        // Listen to following set and (re)wire author listeners
        val regFollowing = listenUserFollowing(viewerUid) { set ->
            val newSet = set
            // Add new
            newSet.filterNot { authorRegs.containsKey(it) }.forEach { attachForAuthor(it) }
            // Remove old
            authorRegs.keys.filterNot { newSet.contains(it) }.toList().forEach { detachForAuthor(it) }
            following = newSet
            rebuildAndEmit()
        }

        // legacy small public stream filter by storagepath owner
        legacyReg = db.collection("memos")
            .whereEqualTo("visibility", "public")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(200)
            .addSnapshotListener { snap, _ ->
                legacyItems = snap?.documents
                    ?.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
                    ?: emptyList()
                rebuildAndEmit()
            }

        // composite registration
        return object : ListenerRegistration {
            override fun remove() {
                try { regFollowing.remove() } catch (_: Exception) {}
                try { legacyReg?.remove() } catch (_: Exception) {}
                authorRegs.values.forEach { runCatching { it.remove() } }
                authorRegs.clear()
                perAuthorItems.clear()
            }
        }
    }

    suspend fun reportMemo(
        memoId: String,
        reason: String,
        detail: String? = null,
        ownerUid: String? = null
    ): Boolean {
        val uid = auth.currentUser?.uid ?: return false
        if (!ownerUid.isNullOrBlank() && ownerUid == uid) {
            Log.i("VoiceRepo", "reportMemo: blocked self-report memo=$memoId by=$uid")
            return false
        }
        return try {
            val report = mapOf(
                "reporterUid" to uid,
                "targetPath" to ("/memos/" + memoId),
                "targetOwnerUid" to ownerUid,
                "reason" to reason,
                "message" to detail,
                "createdAt" to FieldValue.serverTimestamp()
            )
            // create a top level report document with an auto generated id
            db.collection("reports").document()
                .set(report)
                .await()
            Log.i("VoiceRepo", "reportMemo: created report for memo=$memoId by=$uid")
            true
        } catch (e: Exception) {
            Log.w("VoiceRepo", "reportMemo failed: ${e.message}")
            false
        }
    }

    suspend fun reportComment(
        memoId: String,
        commentId: String,
        reason: String,
        detail: String? = null
    ): Boolean {
        val uid = auth.currentUser?.uid ?: return false
        return try {
            val report = mapOf(
                "reporterUid" to uid,
                "targetPath" to ("/memos/" + memoId + "/comments/" + commentId),
                "reason" to reason,
                "message" to detail,
                "createdAt" to FieldValue.serverTimestamp()
            )
            db.collection("reports").document().set(report).await()
            Log.i("VoiceRepo", "reportComment: created report for memo=$memoId comment=$commentId by=$uid")
            true
        } catch (e: Exception) {
            Log.w("VoiceRepo", "reportComment failed: ${e.message}")
            false
        }
    }

    suspend fun reportReply(
        memoId: String,
        commentId: String,
        replyId: String,
        reason: String,
        detail: String? = null
    ): Boolean {
        val uid = auth.currentUser?.uid ?: return false
        return try {
            val report = mapOf(
                "reporterUid" to uid,
                "targetPath" to ("/memos/" + memoId + "/comments/" + commentId + "/replies/" + replyId),
                "reason" to reason,
                "message" to detail,
                "createdAt" to FieldValue.serverTimestamp()
            )
            db.collection("reports").document().set(report).await()
            Log.i(
                "VoiceRepo",
                "reportReply: created report for memo=$memoId comment=$commentId reply=$replyId by=$uid"
            )
            true
        } catch (e: Exception) {
            Log.w("VoiceRepo", "reportReply failed: ${e.message}")
            false
        }
    }
}