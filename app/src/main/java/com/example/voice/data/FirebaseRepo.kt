package com.example.voice.data

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await

// firestore document model matches firestore fields used by the app
// this type mirrors the document shape stored under memos
// unknown fields are ignored by firestore so keeping extra keys is safe
data class MemoDoc(
    val userUid: String? = null,
    val handle: String? = null,
    val displayName: String? = null,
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

object FirebaseRepo {
    private const val TAG = "FirebaseRepo"

    private val db = Firebase.firestore
    private val auth get() = Firebase.auth

    private fun currentUidOrNull(): String? = auth.currentUser?.uid

    // public memos flow for the main feed
    // filter by visibility equals public to avoid permission denied errors
    // order by createdAt descending and limit results to keep queries efficient
    fun memosFlow(limit: Long = 50) = callbackFlow<List<Pair<String, MemoDoc>>> {
        val q = db.collection("memos")
            .whereEqualTo("visibility", "public")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(limit)

        val reg = q.addSnapshotListener { snap, err ->
            if (err != null) {
                Log.w(TAG, "memosFlow listener error: ${err.message}", err)
                trySend(emptyList())
                return@addSnapshotListener
            }

            val list = snap?.documents?.map { d ->
                d.id to (d.toObject(MemoDoc::class.java) ?: MemoDoc())
            } ?: emptyList()

            trySend(list)
        }

        awaitClose { reg.remove() }
    }

    // observable boolean for whether current user likes a memo
    // when there is no signed in user emit false and close the flow
    // this avoids permission denied when reading user likes for anonymous viewers
    fun likedFlow(memoId: String) = callbackFlow<Boolean> {
        val uid = currentUidOrNull()
        if (uid == null) {
            trySend(false)
            close()
            return@callbackFlow
        }

        val reg = db.collection("userLikes").document(uid)
            .collection("memos").document(memoId)
            .addSnapshotListener { s, e ->
                if (e != null) {
                    Log.w(TAG, "likedFlow error: ${e.message}", e)
                    trySend(false)
                } else {
                    trySend(s?.exists() == true)
                }
            }

        awaitClose { reg.remove() }
    }

    // observable like count for a memo
    // on errors emit zero to keep the ui stable
    fun likeCountFlow(memoId: String) = callbackFlow<Int> {
        val reg = db.collection("memos").document(memoId)
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.w(TAG, "likeCountFlow error: ${e.message}", e)
                    trySend(0)
                } else {
                    trySend((snap?.getLong("likes") ?: 0L).toInt())
                }
            }

        awaitClose { reg.remove() }
    }

    // count of memos this user liked
    // requires authentication otherwise emit zero
    fun myLikesCountFlow() = callbackFlow<Int> {
        val uid = currentUidOrNull()
        if (uid == null) {
            trySend(0)
            close()
            return@callbackFlow
        }

        val reg = db.collection("userLikes").document(uid).collection("memos")
            .addSnapshotListener { snap, e ->
                if (e != null) {
                    Log.w(TAG, "myLikesCountFlow error: ${e.message}", e)
                    trySend(0)
                } else {
                    trySend(snap?.size() ?: 0)
                }
            }

        awaitClose { reg.remove() }
    }

    // toggle like atomically using a transaction
    // transaction updates the userLikes marker and the memo likes counter together
    // this function will attempt anonymous signin if there is no authenticated user
    suspend fun toggleLike(memoId: String) {
        // ensure signed in to perform user likes writes
        if (auth.currentUser == null) {
            try {
                auth.signInAnonymously().await()
            } catch (e: Exception) {
                Log.w(TAG, "toggleLike: anon sign-in failed: ${e.message}", e)
                return
            }
        }

        val uid = auth.currentUser?.uid ?: return

        val memoRef = db.collection("memos").document(memoId)
        val userLikeRef = db.collection("userLikes").document(uid)
            .collection("memos").document(memoId)
        val likerRef = db.collection("memos").document(memoId)
            .collection("likers").document(uid)

        try {
            db.runTransaction { tx ->
                val likeSnap = tx.get(userLikeRef)
                val memoSnap = tx.get(memoRef)

                val currentLikes = (memoSnap.getLong("likes") ?: 0L)

                if (likeSnap.exists()) {
                    // unlike
                    tx.delete(userLikeRef)
                    tx.delete(likerRef)
                    tx.update(memoRef, "likes", kotlin.math.max(0L, currentLikes - 1L))
                } else {
                    // like
                    tx.set(
                        userLikeRef,
                        mapOf(
                            "liked" to true,
                            "ts" to FieldValue.serverTimestamp()
                        )
                    )
                    tx.set(
                        likerRef,
                        mapOf(
                            "ts" to FieldValue.serverTimestamp()
                        )
                    )
                    tx.update(memoRef, "likes", currentLikes + 1L)
                }
            }.await()
        } catch (e: Exception) {
            val msg = when (e) {
                is FirebaseFirestoreException -> "${e.code.name}: ${e.message}"
                else -> e.message ?: e.toString()
            }
            Log.e(TAG, "toggleLike failed memoId=$memoId ($msg)", e)
        }
    }
}