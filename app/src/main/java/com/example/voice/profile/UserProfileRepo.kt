package com.example.voice.profile

import android.util.Log
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.tasks.await

// lightweight repo for public read only profile screen
// responsibilities
// - provide server first then default fallback reads for public profile data
// - limit memo queries to public visibility to avoid exposing private content
internal object UserProfileRepo {
    private val db by lazy { Firebase.firestore }

    suspend fun fetchUserOnce(uid: String): ProfileUser? {
        val snap = runCatching { db.collection("users").document(uid).get(Source.SERVER).await() }
            .getOrElse { db.collection("users").document(uid).get(Source.DEFAULT).await() }
        if (!snap.exists()) return null
        val dto = snap.toObject(UserDto::class.java) ?: return null
        return ProfileUser(
            uid = uid,
            displayName = dto.displayName ?: "User",
            handle = dto.handle ?: uid.takeLast(6),
            bio = dto.bio,
            avatarUrl = dto.avatarUrl,
            email = dto.email
        )
    }

    suspend fun fetchUserMemosOnce(uid: String): List<ProfileMemo> {
        val q = db.collection("memos")
            .whereEqualTo("userUid", uid)
            .whereEqualTo("visibility", "public")
            .limit(300)
        val snap = runCatching { q.get(Source.SERVER).await() }
            .getOrElse { q.get(Source.DEFAULT).await() }
        val list = snap.documents.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
        return list.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
    }

    suspend fun fetchCountOnce(uid: String, col: String): Int {
        val ref = db.collection("users").document(uid).collection(col)
        val snap = runCatching { ref.get(Source.SERVER).await() }
            .getOrElse { ref.get(Source.DEFAULT).await() }
        return snap.size()
    }

    suspend fun resolvePlayableUrl(memo: ProfileMemo): String? {
        memo.audioUrl?.let { if (it.startsWith("http")) return it }
        return try {
            val path = memo.storagePath ?: return null
            val ref = Firebase.storage.reference.child(path)
            ref.downloadUrl.await().toString()
        } catch (_: Exception) {
            null
        }
    }

    // owner only hard delete sequence remove storage object then firestore doc
    suspend fun deleteMemo(memo: ProfileMemo) {
        memo.storagePath?.let { path ->
            runCatching { Firebase.storage.reference.child(path).delete().await() }
                .onFailure { Log.w("UserProfileRepo", "Storage delete failed: $path", it) }
        }
        Firebase.firestore.collection("memos").document(memo.id).delete().await()
    }

    // listen to a public user document and emit profileuser updates
    fun listenUser(uid: String, onUser: (ProfileUser?) -> Unit): ListenerRegistration {
        return db.collection("users").document(uid)
            .addSnapshotListener { snap, _ ->
                if (snap == null || !snap.exists()) {
                    onUser(null)
                    return@addSnapshotListener
                }
                val dto = snap.toObject(UserDto::class.java)
                onUser(
                    ProfileUser(
                        uid = uid,
                        displayName = dto?.displayName ?: "User",
                        handle = dto?.handle ?: uid.takeLast(6),
                        bio = dto?.bio,
                        avatarUrl = dto?.avatarUrl,
                        email = dto?.email
                    )
                )
            }
    }

    // listen to public memos for a user and emit ui models sorted by newest
    fun listenUserMemos(uid: String, onList: (List<ProfileMemo>) -> Unit): ListenerRegistration {
        return db.collection("memos")
            .whereEqualTo("userUid", uid)
            .whereEqualTo("visibility", "public")
            .limit(300)
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    onList(emptyList())
                    return@addSnapshotListener
                }
                val list = snap?.documents
                    ?.mapNotNull { it.toObject(MemoDto::class.java)?.toUi(it.id) }
                    .orEmpty()
                onList(list.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L })
            }
    }

    fun listenMyLikes(myUid: String, onSet: (Set<String>) -> Unit): ListenerRegistration {
        return Firebase.firestore.collection("userLikes").document(myUid).collection("memos")
            .addSnapshotListener { snap, _ ->
                onSet(snap?.documents?.map { it.id }?.toSet() ?: emptySet())
            }
    }

    suspend fun toggleLike(memoId: String, currentlyLiked: Boolean, myUid: String) {
        val memoRef = Firebase.firestore.collection("memos").document(memoId)
        val likeRef = Firebase.firestore.collection("userLikes").document(myUid)
            .collection("memos").document(memoId)
        val likerRef = Firebase.firestore.collection("memos").document(memoId)
            .collection("likers").document(myUid)

        Firebase.firestore.runTransaction { trx ->
            val cur = (trx.get(memoRef).getLong("likes") ?: 0L).toInt()
            val newLikes = (cur + if (currentlyLiked) -1 else +1).coerceAtLeast(0)
            if (currentlyLiked) {
                trx.delete(likeRef)
                trx.delete(likerRef)
            } else {
                trx.set(
                    likeRef,
                    mapOf(
                        "liked" to true,
                        "ts" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                    )
                )
                trx.set(likerRef, mapOf("ts" to com.google.firebase.firestore.FieldValue.serverTimestamp()))
            }
            trx.update(memoRef, "likes", newLikes)
        }.await()
    }
}
