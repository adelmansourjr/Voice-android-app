package com.example.voice.profile

import android.util.Log
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.tasks.await

// repository for profile related operations using firebase auth firestore and storage
// responsibilities
// - fetch and listen to user documents and memos
// - provide helper reads for likes and counts
// - toggle likes and delete memos with storage cleanup
// design notes
// - prefer per document reads for robustness when partial permission is possible
// - chunk wherein queries to avoid firestore limits and reduce chance of index errors
// - keep a small in memory cache for quick ui responses and to reduce repeated firestore reads
// - be defensive and fall back to default source when server reads fail

internal object ProfileRepo {
    private val db by lazy { Firebase.firestore }
    private val auth by lazy { Firebase.auth }
    private val storage by lazy { Firebase.storage }
    // small in memory cache for resolved https urls keyed by memo id
    private val urlCache = mutableMapOf<String, String>() // memoid -> https url
    // cache for recently fetched profile users keyed by uid
    private val userCache = mutableMapOf<String, ProfileUser?>()

    // fetch users by uid list using chunked wherein queries
    // returns a map uid -> profileuser for found users
    // chunking reduces risk of exceeding firestore whereIn limits and keeps queries small
    suspend fun fetchUsersByUids(uids: List<String>): Map<String, ProfileUser> {
        val out = mutableMapOf<String, ProfileUser>()
        val chunks = uids.distinct().chunked(10)
        for (chunk in chunks) {
            try {
                val snap = db.collection("users").whereIn(FieldPath.documentId(), chunk).get().await()
                for (d in snap.documents) {
                    val dto = d.toObject(UserDto::class.java)
                    val uid = d.id
                    // construct a profileuser from dto with safe fallbacks to current auth state
                    val pu = ProfileUser(
                        uid = uid,
                        displayName = dto?.displayName?.takeIf { !it.isNullOrBlank() }
                            ?: (auth.currentUser?.displayName ?: "User"),
                        handle = dto?.handle?.takeIf { !it.isNullOrBlank() }
                            ?: (auth.currentUser?.email?.substringBefore("@") ?: uid.takeLast(6)),
                        bio = dto?.bio,
                        avatarUrl = dto?.avatarUrl,
                        email = dto?.email
                    )
                    out[uid] = pu
                    // update small memory cache for subsequent listeners or ui lookups
                    userCache[uid] = pu
                }
            } catch (e: Exception) {
                // log and continue on failures so callers get best effort results
                Log.e("ProfileRepo", "fetchUsersByUids failed", e)
            }
        }

        return out
    }

    // return the authenticated uid when available
    fun ensureUid(): String? = auth.currentUser?.uid

    // listen to a user's document and emit profileuser updates via onUser callback
    // this returns a listener registration which callers must remove when no longer needed
    fun listenUser(uid: String, onUser: (ProfileUser?) -> Unit): ListenerRegistration {
        // return cached value immediately for snappy ui
        userCache[uid]?.let { cached -> onUser(cached) }

        return db.collection("users").document(uid)
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    // on error emit last known cached value as best effort
                    Log.e("ProfileRepo", "listenUser error", e)
                    onUser(userCache[uid])
                    return@addSnapshotListener
                }

                // map dto to ProfileUser with safe fallbacks
                val dto = snap?.toObject(UserDto::class.java)
                val pu = dto?.let {
                    ProfileUser(
                        uid = uid,
                        displayName = it.displayName?.takeIf { s -> !s.isNullOrBlank() }
                            ?: auth.currentUser?.displayName
                            ?: "User",
                        handle = it.handle?.takeIf { s -> !s.isNullOrBlank() }
                            ?: auth.currentUser?.email?.substringBefore("@")
                            ?: uid.takeLast(6),
                        bio = it.bio,
                        avatarUrl = it.avatarUrl,
                        email = it.email
                    )
                }
                // update cache and notify caller
                userCache[uid] = pu
                onUser(pu)
            }
    }

    // fetch a single user once using server then default fallback
    suspend fun fetchUserOnce(uid: String): ProfileUser? {
        val snap = runCatching { db.collection("users").document(uid).get(Source.SERVER).await() }
            .getOrElse { db.collection("users").document(uid).get(Source.DEFAULT).await() }
        val dto = snap.toObject(UserDto::class.java) ?: return null
        return ProfileUser(
            uid = uid,
            displayName = dto.displayName?.takeIf { !it.isNullOrBlank() }
                ?: auth.currentUser?.displayName
                ?: "User",
            handle = dto.handle?.takeIf { !it.isNullOrBlank() }
                ?: auth.currentUser?.email?.substringBefore("@")
                ?: uid.takeLast(6),
            bio = dto.bio,
            avatarUrl = dto.avatarUrl,
            email = dto.email
        )
    }

    // listen to memos authored by uid and emit ui models sorted by newest first
    fun listenUserMemos(uid: String, onList: (List<ProfileMemo>) -> Unit): ListenerRegistration {
        return db.collection("memos")
            .whereEqualTo("userUid", uid)
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.e("ProfileRepo", "listenUserMemos error", e)
                    onList(emptyList())
                    return@addSnapshotListener
                }

                val list = snap?.documents
                    ?.mapNotNull { d -> d.toObject(MemoDto::class.java)?.toUi(d.id) }
                    .orEmpty()

                onList(list.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L })
            }
    }

    // listen to the set of memo ids the current user has liked
    // used by ui to render like state without requerying every memo
    fun listenMyLikes(myUid: String, onSet: (Set<String>) -> Unit): ListenerRegistration {
        return db.collection("userLikes").document(myUid).collection("memos")
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.e("ProfileRepo", "listenMyLikes error", e)
                    onSet(emptySet())
                    return@addSnapshotListener
                }
                val ids = snap?.documents?.map { it.id }?.toSet() ?: emptySet()
                onSet(ids)
            }
    }

    // listen to another user's liked memo ids used by the likes tab
    fun listenUserLikedMemoIds(uid: String, onSet: (Set<String>) -> Unit): ListenerRegistration {
        return db.collection("userLikes").document(uid).collection("memos")
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.e("ProfileRepo", "listenUserLikedMemoIds error", e)
                    onSet(emptySet())
                    return@addSnapshotListener
                }
                val ids = snap?.documents?.map { it.id }?.toSet() ?: emptySet()
                onSet(ids)
            }
    }

    // fetch memo documents for a list of ids using per document reads
    // this approach is robust to per document deny rules and avoids failing whole batch
    suspend fun fetchMemosByIds(ids: List<String>): List<ProfileMemo> {
        val unique = ids.distinct().filter { it.isNotBlank() }
        if (unique.isEmpty()) return emptyList()

        val out = mutableListOf<ProfileMemo>()
        for (id in unique) {
            try {
                val ref = db.collection("memos").document(id)
                val snap = runCatching { ref.get(Source.SERVER).await() }
                    .getOrElse { ref.get(Source.DEFAULT).await() }

                if (!snap.exists()) continue
                val memo = snap.toObject(MemoDto::class.java)?.toUi(id) ?: continue
                out += memo
            } catch (e: Exception) {
                Log.w("ProfileRepo", "fetchMemosByIds skipped id=$id (${e.message})")
            }
        }

        return out
            .distinctBy { it.id }
            .sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
    }

    // toggle like with explicit plus or minus one update
    // this keeps counter updates simple and avoids client side racey increments
    suspend fun toggleLike(memo: ProfileMemo, myUid: String, currentlyLiked: Boolean) {
        val memoRef = db.collection("memos").document(memo.id)
        val likeRef = db.collection("userLikes").document(myUid)
            .collection("memos").document(memo.id)
        val likerRef = db.collection("memos").document(memo.id).collection("likers").document(myUid)

        val curLikes = try {
            memoRef.get().await().getLong("likes")?.toInt() ?: memo.likes
        } catch (_: Exception) {
            memo.likes
        }

        val newLikes = (curLikes + if (currentlyLiked) -1 else +1).coerceAtLeast(0)

        val batch = db.batch()
        if (currentlyLiked) {
            batch.delete(likeRef)
            batch.delete(likerRef)
        } else {
            val data = mapOf("liked" to true, "ts" to com.google.firebase.firestore.FieldValue.serverTimestamp())
            batch.set(likeRef, data)
            batch.set(likerRef, mapOf("ts" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
        }
        batch.update(memoRef, mapOf("likes" to newLikes))
        batch.commit().await()
    }

    // owner only hard delete sequence
    // delete storage object first when present then remove firestore document
    suspend fun deleteMemo(memo: ProfileMemo) {
        memo.storagePath?.let { path ->
            runCatching { storage.reference.child(path).delete().await() }
                .onFailure { Log.w("ProfileRepo", "Storage delete failed: $path", it) }
        }
        Firebase.firestore.collection("memos").document(memo.id).delete().await()
    }

    // resolve a playable https url for memo audio using cached url then storage lookup
    // cache successful download urls briefly in memory to avoid repeated downloadurl calls
    suspend fun resolvePlayableUrl(memo: ProfileMemo): String? {
        memo.audioUrl?.let { if (it.startsWith("http")) return it }
        urlCache[memo.id]?.let { return it }
        val path = memo.storagePath ?: return null
        return try {
            val ref = storage.reference.child(path)
            val url = ref.downloadUrl.await().toString()
            urlCache[memo.id] = url
            url
        } catch (e: Exception) {
            Log.e("ProfileRepo", "downloadUrl failed for $path", e)
            null
        }
    }

    suspend fun fetchUserMemosOnce(uid: String): List<ProfileMemo> {
        val snap = runCatching {
            db.collection("memos").whereEqualTo("userUid", uid).get(Source.SERVER).await()
        }.getOrElse {
            db.collection("memos").whereEqualTo("userUid", uid).get(Source.DEFAULT).await()
        }
        val list = snap.documents.mapNotNull { d -> d.toObject(MemoDto::class.java)?.toUi(d.id) }
        return list.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
    }

    suspend fun fetchCountOnce(uid: String, col: String): Int {
        val ref = db.collection("users").document(uid).collection(col)
        val snap = runCatching { ref.get(Source.SERVER).await() }
            .getOrElse { ref.get(Source.DEFAULT).await() }
        return snap.size()
    }

    suspend fun fetchUserLikedMemoIdsOnce(uid: String): Set<String> {
        val ref = db.collection("userLikes").document(uid).collection("memos")
        val snap = runCatching { ref.get(Source.SERVER).await() }
            .getOrElse { ref.get(Source.DEFAULT).await() }
        return snap.documents.map { it.id }.toSet()
    }
}
