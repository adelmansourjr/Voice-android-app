package com.example.voice.comments

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.AggregateSource
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.tasks.await
import kotlin.math.max

// simple data classes map to firestore comment and reply documents
// fields mirror firestore keys so conversion is straightforward
data class CommentDoc(
    val memoId: String? = null,
    val userUid: String? = null,
    val text: String? = null,
    val likes: Long? = null,
    val createdAt: Timestamp? = null,
    val editedAt: Timestamp? = null
)

data class ReplyDoc(
    val memoId: String? = null,
    val commentId: String? = null,
    val userUid: String? = null,
    val text: String? = null,
    val replyToHandle: String? = null,
    val replyToUid: String? = null,
    val replyToReplyId: String? = null,
    val likes: Long? = null,
    val createdAt: Timestamp? = null,
    val editedAt: Timestamp? = null
)

data class UiComment(
    val id: String,
    val memoId: String,
    val userUid: String,
    val text: String,
    val createdAt: Timestamp?,
    val editedAt: Timestamp?,
    val authorDisplayName: String?,
    val authorHandle: String?
)

private data class UserDto(
    val displayName: String? = null,
    val handle: String? = null,
    val avatarUrl: String? = null
)

data class CommentAuthor(
    val displayName: String?,
    val handle: String?,
    val avatarUrl: String?
)

object CommentsRepo {
    private const val TAG = "CommentsRepo"

    private val db by lazy { Firebase.firestore }
    private val auth by lazy { Firebase.auth }

    fun listenComments(
        memoId: String,
        onList: (List<Pair<String, CommentDoc>>) -> Unit,
        onError: (Throwable) -> Unit = {}
    ): ListenerRegistration {
        // query to listen to comments for a memo
        // ordered ascending so older comments appear first which matches feed behavior
        val q = db.collection("memos").document(memoId)
            .collection("comments")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .limit(200)

        // the snapshot listener converts documents to simple dto pairs and invokes callback
        return q.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w(TAG, "listenComments failed: ${e.message}", e)
                onError(e)
                onList(emptyList())
                return@addSnapshotListener
            }
            val list = snap?.documents?.map { d ->
                d.id to (d.toObject(CommentDoc::class.java) ?: CommentDoc())
            } ?: emptyList()
            onList(list)
        }
    }

    fun listenReplies(
        memoId: String,
        commentId: String,
        onList: (List<Pair<String, ReplyDoc>>) -> Unit,
        onError: (Throwable) -> Unit = {}
    ): ListenerRegistration {
        val q = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)
            .collection("replies")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .limit(200)

        return q.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w(TAG, "listenReplies failed: ${e.message}", e)
                onError(e)
                onList(emptyList())
                return@addSnapshotListener
            }
            val list = snap?.documents?.map { d ->
                d.id to (d.toObject(ReplyDoc::class.java) ?: ReplyDoc())
            } ?: emptyList()
            onList(list)
        }
    }

    suspend fun fetchCommentsOnce(memoId: String): List<Pair<String, CommentDoc>> {
        // one shot fetch used for pull to refresh and initial load
        val snap = db.collection("memos").document(memoId)
            .collection("comments")
            .orderBy("createdAt", Query.Direction.ASCENDING)
            .limit(200)
            .get()
            .await()

        return snap.documents.map { d ->
            d.id to (d.toObject(CommentDoc::class.java) ?: CommentDoc())
        }
    }

    suspend fun addComment(memoId: String, text: String) {
        val uid = auth.currentUser?.uid ?: error("Not signed in")
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Comment is empty" }

        // Must match rules exactly:
        // keys: memoId, userUid, text, createdAt, editedAt
        val payload = mapOf(
            "memoId" to memoId,
            "userUid" to uid,
            "text" to trimmed,
            "likes" to 0,
            "createdAt" to FieldValue.serverTimestamp(),
            "editedAt" to null
        )

        // create a new comment doc and a user marker for fast user centric lookups
        val commentRef = db.collection("memos").document(memoId)
            .collection("comments")
            .document()

        val markerRef = db.collection("users").document(uid)
            .collection("commentRefs")
            .document("${memoId}_${commentRef.id}")

        // commit both writes in a single batch to avoid partial state
        db.batch()
            .set(commentRef, payload)
            .set(
                markerRef,
                mapOf(
                    "memoId" to memoId,
                    "commentId" to commentRef.id,
                    "ts" to FieldValue.serverTimestamp()
                )
            )
            .commit()
            .await()
    }

    fun listenMyLikedComments(
        uid: String,
        memoId: String,
        onSet: (Set<String>) -> Unit
    ): ListenerRegistration {
        val q = db.collection("userLikes").document(uid)
            .collection("comments")
            .whereEqualTo("memoId", memoId)

        // listen for this users liked comments for the given memo
        return q.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w(TAG, "listenMyLikedComments failed: ${e.message}")
                onSet(emptySet())
                return@addSnapshotListener
            }
            onSet(snap?.documents?.map { it.getString("commentId") ?: "" }?.filter { it.isNotBlank() }?.toSet() ?: emptySet())
        }
    }

    suspend fun toggleCommentLike(
        uid: String,
        memoId: String,
        commentId: String,
        wantLike: Boolean
    ) {
        val commentRef = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)
        val likerRef = commentRef.collection("likers").document(uid)
        val markerRef = db.collection("userLikes").document(uid)
            .collection("comments").document("${memoId}_${commentId}")

        db.runTransaction { trx ->
            val curLikes = trx.get(commentRef).getLong("likes") ?: 0L
            if (wantLike) {
                trx.set(
                    markerRef,
                    mapOf(
                        "liked" to true,
                        "ts" to FieldValue.serverTimestamp(),
                        "memoId" to memoId,
                        "commentId" to commentId
                    )
                )
                trx.set(
                    likerRef,
                    mapOf(
                        "ts" to FieldValue.serverTimestamp()
                    )
                )
                trx.update(commentRef, "likes", curLikes + 1L)
            } else {
                trx.delete(markerRef)
                trx.delete(likerRef)
                trx.update(commentRef, "likes", max(0L, curLikes - 1L))
            }
        }.await()
    }

    suspend fun addReply(
        memoId: String,
        commentId: String,
        text: String,
        replyToHandle: String?,
        replyToUid: String? = null,
        replyToReplyId: String? = null,
    ) {
        val uid = auth.currentUser?.uid ?: error("Not signed in")
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "Reply is empty" }

        val h = replyToHandle?.trim()?.trimStart('@')?.takeIf { it.isNotBlank() }
        val payloadText = if (h != null) {
            val prefix = "@${h}"
            if (trimmed.startsWith(prefix)) trimmed else "$prefix $trimmed"
        } else trimmed

        val payload = mapOf(
            "memoId" to memoId,
            "commentId" to commentId,
            "userUid" to uid,
            "text" to payloadText,
            "replyToHandle" to h,
            "replyToUid" to replyToUid?.takeIf { it.isNotBlank() },
            "replyToReplyId" to replyToReplyId?.takeIf { it.isNotBlank() },
            "likes" to 0,
            "createdAt" to FieldValue.serverTimestamp(),
            "editedAt" to null
        )

        // create reply doc and a user marker for reverse lookup
        val replyRef = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)
            .collection("replies")
            .document()

        val markerRef = db.collection("users").document(uid)
            .collection("replyRefs")
            .document("${memoId}_${commentId}_${replyRef.id}")

        db.batch()
            .set(replyRef, payload)
            .set(
                markerRef,
                mapOf(
                    "memoId" to memoId,
                    "commentId" to commentId,
                    "replyId" to replyRef.id,
                    "ts" to FieldValue.serverTimestamp()
                )
            )
            .commit()
            .await()
    }

    data class RepliesPage(
        val items: List<Pair<String, ReplyDoc>>,
        val lastDoc: DocumentSnapshot?,
        val hasMore: Boolean
    )

    suspend fun fetchRepliesPage(
        memoId: String,
        commentId: String,
        limit: Long,
        after: DocumentSnapshot?
    ): RepliesPage {
        var q = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)
            .collection("replies")
            .orderBy("createdAt", Query.Direction.ASCENDING)

        if (after != null) q = q.startAfter(after)

        val snap = q.limit(limit + 1).get().await()
        val docs = snap.documents
        val hasMore = docs.size > limit
        val slice = if (hasMore) docs.take(limit.toInt()) else docs
        val list = slice.map { d -> d.id to (d.toObject(ReplyDoc::class.java) ?: ReplyDoc()) }
        val last = slice.lastOrNull()
        return RepliesPage(list, last, hasMore)
    }

    suspend fun fetchRepliesCount(
        memoId: String,
        commentId: String,
    ): Long {
        val q = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)
            .collection("replies")
        // use aggregate count on server to avoid downloading all replies
        return q.count().get(AggregateSource.SERVER).await().count
    }

    fun listenMyLikedReplies(
        uid: String,
        memoId: String,
        commentId: String,
        onSet: (Set<String>) -> Unit
    ): ListenerRegistration {
        val q = db.collection("userLikes").document(uid)
            .collection("replies")
            .whereEqualTo("memoId", memoId)
            .whereEqualTo("commentId", commentId)

        // listen for liked replies for a given comment and memo
        return q.addSnapshotListener { snap, e ->
            if (e != null) {
                Log.w(TAG, "listenMyLikedReplies failed: ${e.message}")
                onSet(emptySet())
                return@addSnapshotListener
            }
            val ids = snap?.documents
                ?.mapNotNull { it.getString("replyId") }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                ?: emptySet()
            onSet(ids)
        }
    }

    suspend fun toggleReplyLike(
        uid: String,
        memoId: String,
        commentId: String,
        replyId: String,
        wantLike: Boolean
    ) {
        val replyRef = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)
            .collection("replies").document(replyId)

        val likerRef = replyRef.collection("likers").document(uid)

        val markerRef = db.collection("userLikes").document(uid)
            .collection("replies").document("${memoId}_${commentId}_${replyId}")

        db.runTransaction { trx ->
            val curLikes = trx.get(replyRef).getLong("likes") ?: 0L
            if (wantLike) {
                trx.set(
                    markerRef,
                    mapOf(
                        "liked" to true,
                        "ts" to FieldValue.serverTimestamp(),
                        "memoId" to memoId,
                        "commentId" to commentId,
                        "replyId" to replyId
                    )
                )
                trx.set(
                    likerRef,
                    mapOf(
                        "ts" to FieldValue.serverTimestamp()
                    )
                )
                trx.update(replyRef, "likes", curLikes + 1L)
            } else {
                trx.delete(markerRef)
                trx.delete(likerRef)
                trx.update(replyRef, "likes", max(0L, curLikes - 1L))
            }
        }.await()
    }

    suspend fun resolveUidByHandle(handle: String): String? {
        val h = handle.trim().trimStart('@')
        if (h.isBlank()) return null
        val snap = db.collection("users")
            .whereEqualTo("handle", h)
            .limit(1)
            .get()
            .await()
        return snap.documents.firstOrNull()?.id
    }

    suspend fun deleteReply(memoId: String, commentId: String, replyId: String): Boolean {
        val uid = auth.currentUser?.uid ?: return false
        val replyRef = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)
            .collection("replies").document(replyId)

        val snap = try { replyRef.get().await() } catch (e: Exception) { return false }
        val owner = snap.getString("userUid")
        if (owner.isNullOrBlank() || owner != uid) {
            // only allow deleting your own reply
            return false
        }

        return try {
            val batch = db.batch()
            batch.delete(replyRef)
            // remove user marker if present
            val markerRef = db.collection("users").document(uid)
                .collection("replyRefs").document("${memoId}_${commentId}_${replyId}")
            batch.delete(markerRef)
            batch.commit().await()
            true
        } catch (e: Exception) {
            Log.w(TAG, "deleteReply failed: ${e.message}")
            false
        }
    }

    suspend fun deleteComment(memoId: String, commentId: String): Boolean {
        val uid = auth.currentUser?.uid ?: return false
        val commentRef = db.collection("memos").document(memoId)
            .collection("comments").document(commentId)

        val snap = try { commentRef.get().await() } catch (e: Exception) { return false }
        val owner = snap.getString("userUid")
        if (owner.isNullOrBlank() || owner != uid) {
            // only allow deleting your own comment
            return false
        }

        return try {
            // delete the comment doc and its user marker
            // also delete replies under the comment and their markers in batches
            val repliesSnap = commentRef.collection("replies").get().await()
            // perform deletions in batches to avoid very large write batches
            val docs = repliesSnap.documents
            // first batch includes comment and its marker
            val firstBatch = db.batch()
            firstBatch.delete(commentRef)
            val commentMarker = db.collection("users").document(uid)
                .collection("commentRefs").document("${memoId}_${commentId}")
            firstBatch.delete(commentMarker)

            // include up to 400 reply deletions in first batch
            docs.take(400).forEach { d ->
                val rid = d.id
                val replyRef = commentRef.collection("replies").document(rid)
                firstBatch.delete(replyRef)
                val rUid = d.getString("userUid")
                if (!rUid.isNullOrBlank()) {
                    val markerRef = db.collection("users").document(rUid)
                        .collection("replyRefs").document("${memoId}_${commentId}_${rid}")
                    firstBatch.delete(markerRef)
                }
            }
            firstBatch.commit().await()

            // delete any remaining replies in further batches
            val remaining = docs.drop(400)
            remaining.chunked(400).forEach { chunk ->
                val b = db.batch()
                chunk.forEach { d ->
                    val rid = d.id
                    val replyRef = commentRef.collection("replies").document(rid)
                    b.delete(replyRef)
                    val rUid = d.getString("userUid")
                    if (!rUid.isNullOrBlank()) {
                        val markerRef = db.collection("users").document(rUid)
                            .collection("replyRefs").document("${memoId}_${commentId}_${rid}")
                        b.delete(markerRef)
                    }
                }
                b.commit().await()
            }

            true
        } catch (e: Exception) {
            Log.w(TAG, "deleteComment failed: ${e.message}")
            false
        }
    }

    suspend fun fetchUsersByUids(uids: List<String>): Map<String, CommentAuthor> {
        val unique = uids.distinct().filter { it.isNotBlank() }
        if (unique.isEmpty()) return emptyMap()

        val out = mutableMapOf<String, CommentAuthor>()
        val chunks = unique.chunked(10)
        for (chunk in chunks) {
            val snap = db.collection("users")
                .whereIn(FieldPath.documentId(), chunk)
                .get()
                .await()
            for (d in snap.documents) {
                val dto = d.toObject(UserDto::class.java)
                out[d.id] = CommentAuthor(
                    displayName = dto?.displayName,
                    handle = dto?.handle,
                    avatarUrl = dto?.avatarUrl
                )
            }
        }
        return out
    }
}
