package com.example.voice.notifications

import android.content.Context
import android.util.Log
import com.example.voice.home.data.VoiceRepo
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
import java.util.Date
import kotlin.math.max

object NotificationsSyncEngine {

    private const val TAG = "NotifSync"

    private const val MAX_TRACKED_MEMOS = 500
    private const val MAX_COMMENT_REFS = 3000
    private const val MAX_REPLY_REFS = 4000

    // NEW: keep “thread replies on my memos” bounded so sync remains fast
    private const val MAX_THREAD_REPLY_MEMOS = 50
    private const val MAX_THREAD_COMMENTS_PER_MEMO = 50

    private fun ts(ms: Long): Timestamp = Timestamp(Date(ms))

    private fun stateKeyFollowers(uid: String) = "followers:$uid"
    private fun stateKeyMemoLikes(uid: String, memoId: String) = "memoLikes:$uid:$memoId"
    private fun stateKeyMemoComments(uid: String, memoId: String) = "memoComments:$uid:$memoId"
    private fun stateKeyCommentLikes(uid: String, memoId: String, commentId: String) = "commentLikes:$uid:$memoId:$commentId"
    private fun stateKeyCommentReplies(uid: String, memoId: String, commentId: String) = "commentReplies:$uid:$memoId:$commentId"
    private fun stateKeyReplyLikes(uid: String, memoId: String, commentId: String, replyId: String) = "replyLikes:$uid:$memoId:$commentId:$replyId"
    private fun stateKeyRepliesToReply(uid: String, memoId: String, commentId: String, replyId: String) = "repliesToReply:$uid:$memoId:$commentId:$replyId"

    // NEW: separate watermark for “replies anywhere in threads of my memos”
    private fun stateKeyMemoThreadReplies(uid: String, memoId: String, commentId: String) =
        "memoThreadReplies:$uid:$memoId:$commentId"

    private fun notifIdForReply(uid: String, memoId: String, commentId: String, replyDocId: String) =
        "REPLYDOC:$uid:$memoId:$commentId:$replyDocId"

    private fun denyKey(stateKey: String) = "deny:$stateKey"

    // Avoid permanently disabling sections; retry after a cooldown.
    private const val DENY_TTL_MS = 24L * 60L * 60L * 1000L

    private suspend fun isDenied(dao: NotificationsDao, stateKey: String): Boolean {
        val v = dao.getState(denyKey(stateKey)) ?: 0L
        // Back-compat: older builds stored `1L` as a boolean deny; treat it as expired so we retry.
        if (v <= 1L) return false
        return System.currentTimeMillis() < v
    }

    private suspend fun markDenied(dao: NotificationsDao, stateKey: String) {
        val until = System.currentTimeMillis() + DENY_TTL_MS
        dao.putState(NotifStateEntity(denyKey(stateKey), until))
    }

    private fun isPermissionDenied(e: Throwable): Boolean {
        return (e as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
    }

    data class SyncHints(
        val memoIds: List<String>? = null,
        val commentRefs: List<Pair<String, String>>? = null,
        val replyRefs: List<Triple<String, String, String>>? = null
    )

    suspend fun sync(context: Context, myUid: String, hints: SyncHints? = null) {
        Log.d(TAG, "sync start uid=$myUid")
        val db = NotificationsDb.get(context)
        val dao = db.dao()
        val fs = Firebase.firestore

        dao.deleteOlderThan(myUid, System.currentTimeMillis() - 30L * 24L * 60L * 60L * 1000L)
        dao.trimToMax(myUid, 200)

        val inserted1 = syncFollowers(dao, fs, myUid)

        val memoIds = hints?.memoIds?.distinct()?.take(MAX_TRACKED_MEMOS)
            ?: fetchMemoIds(fs, myUid, MAX_TRACKED_MEMOS)
        Log.d(TAG, "memos tracked=${memoIds.size}")

        val inserted2 = syncMemoLikesAndComments(dao, fs, myUid, memoIds)

        val commentRefs = hints?.commentRefs?.distinct()?.take(MAX_COMMENT_REFS)
            ?: fetchCommentRefs(fs, myUid, MAX_COMMENT_REFS)
        Log.d(TAG, "commentRefs=${commentRefs.size}")

        val inserted3 = syncMyCommentLikesAndReplies(dao, fs, myUid, commentRefs)

        val replyRefs = hints?.replyRefs?.distinct()?.take(MAX_REPLY_REFS)
            ?: fetchReplyRefs(fs, myUid, MAX_REPLY_REFS)
        Log.d(TAG, "replyRefs=${replyRefs.size}")

        val inserted4 = syncMyReplyLikesAndRepliesToReply(dao, fs, myUid, replyRefs)

        Log.d(
            TAG,
            "inserted followers=${inserted1.size} memo(likes+comments+threadReplies)=${inserted2.size} comment(likes+replies)=${inserted3.size} reply(likes+repliesToReply)=${inserted4.size}"
        )

        val latest = dao.getLatest(myUid, 50)
        val newlyToPush = latest.filter { !it.pushed && !it.seen }.sortedBy { it.createdAtMs }

        Log.d(TAG, "latest=${latest.size} newlyToPush=${newlyToPush.size}")

        val pushEnabled = runCatching { NotificationsStore.pushEnabledFlow(context).first() }
            .getOrDefault(true)

        val pushLikes = runCatching { NotificationsStore.pushLikesFlow(context).first() }
            .getOrDefault(true)
        val pushFollows = runCatching { NotificationsStore.pushFollowsFlow(context).first() }
            .getOrDefault(true)
        val pushComments = runCatching { NotificationsStore.pushCommentsFlow(context).first() }
            .getOrDefault(true)

        fun allowedByType(n: NotificationEntity): Boolean {
            return when (n.type) {
                NotificationType.FOLLOW -> pushFollows
                NotificationType.LIKE, NotificationType.LIKE_COMMENT, NotificationType.LIKE_REPLY -> pushLikes
                NotificationType.COMMENT, NotificationType.REPLY, NotificationType.REPLY_TO_REPLY -> pushComments
            }
        }

        val blocked = VoiceRepo.blockedEitherFlow.value
        val toPost = newlyToPush
            .filter(::allowedByType)
            .filter { n ->
                val actor = n.actorUid
                actor.isNullOrBlank() || !blocked.contains(actor)
            }

        if (pushEnabled && toPost.isNotEmpty()) {
            NotificationsPoster.post(context, myUid, toPost)
            dao.markPushed(myUid, toPost.map { it.id })
        }

        dao.trimToMax(myUid, 200)
        Log.d(TAG, "sync end uid=$myUid")
    }

    private suspend fun fetchMemoIds(
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String,
        max: Int
    ): List<String> {
        val snap = fs.collection("memos")
            .whereEqualTo("userUid", myUid)
            .limit(max.toLong())
            .get().await()

        return snap.documents.map { it.id }.distinct().take(max)
    }

    private suspend fun fetchCommentRefs(
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String,
        max: Int
    ): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        var last: DocumentSnapshot? = null
        while (out.size < max) {
            var q = fs.collection("users").document(myUid)
                .collection("commentRefs")
                .orderBy("ts", Query.Direction.DESCENDING)
                .limit(500)
            if (last != null) q = q.startAfter(last!!)

            val snap = q.get().await()
            val docs = snap.documents
            if (docs.isEmpty()) break
            out += docs.mapNotNull { d ->
                val memoId = d.getString("memoId") ?: return@mapNotNull null
                val commentId = d.getString("commentId") ?: return@mapNotNull null
                memoId to commentId
            }
            last = docs.last()
            if (docs.size < 500) break
        }
        return out.distinct().take(max)
    }

    private suspend fun fetchReplyRefs(
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String,
        max: Int
    ): List<Triple<String, String, String>> {
        val out = mutableListOf<Triple<String, String, String>>()
        var last: DocumentSnapshot? = null
        while (out.size < max) {
            var q = fs.collection("users").document(myUid)
                .collection("replyRefs")
                .orderBy("ts", Query.Direction.DESCENDING)
                .limit(500)
            if (last != null) q = q.startAfter(last!!)

            val snap = q.get().await()
            val docs = snap.documents
            if (docs.isEmpty()) break
            out += docs.mapNotNull { d ->
                val memoId = d.getString("memoId") ?: return@mapNotNull null
                val commentId = d.getString("commentId") ?: return@mapNotNull null
                val replyId = d.getString("replyId") ?: return@mapNotNull null
                Triple(memoId, commentId, replyId)
            }
            last = docs.last()
            if (docs.size < 500) break
        }
        return out.distinct().take(max)
    }

    private suspend fun syncFollowers(
        dao: NotificationsDao,
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String
    ): List<Long> {
        val key = stateKeyFollowers(myUid)
        val last = dao.getState(key) ?: 0L

        val snaps = fs.collection("users").document(myUid)
            .collection("followers")
            .orderBy("ts", Query.Direction.ASCENDING)
            .whereGreaterThan("ts", ts(last))
            .limit(200)
            .get().await()

        var maxMs = last
        val list = snaps.documents.mapNotNull { d ->
            val actorUid = d.id
            val t = (d.getTimestamp("ts") ?: return@mapNotNull null)
            val ms = t.toDate().time
            maxMs = max(maxMs, ms)
            NotificationEntity(
                id = "FOLLOW:$myUid:$actorUid:$ms",
                userUid = myUid,
                type = NotificationType.FOLLOW,
                actorUid = actorUid,
                memoId = null,
                commentId = null,
                replyId = null,
                createdAtMs = ms,
                seen = false,
                pushed = false
            )
        }

        val inserted = dao.insertIgnore(list)
        if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
        return inserted
    }

    private suspend fun syncMemoLikesAndComments(
        dao: NotificationsDao,
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String,
        memoIds: List<String>
    ): List<Long> {
        val insertedAll = mutableListOf<Long>()

        for ((idx, memoId) in memoIds.withIndex()) {
            run {
                val key = stateKeyMemoLikes(myUid, memoId)
                if (isDenied(dao, key)) return@run
                val last = dao.getState(key) ?: 0L

                val snaps = try {
                    fs.collection("memos").document(memoId)
                        .collection("likers")
                        .orderBy("ts", Query.Direction.ASCENDING)
                        .whereGreaterThan("ts", ts(last))
                        .limit(200)
                        .get().await()
                } catch (e: Exception) {
                    if (isPermissionDenied(e)) {
                        Log.w(TAG, "PERMISSION_DENIED reading memo likers; skipping. memo=$memoId")
                        markDenied(dao, key)
                        return@run
                    }
                    throw e
                }

                var maxMs = last
                val list = snaps.documents.mapNotNull { d ->
                    val actorUid = d.id
                    val t = d.getTimestamp("ts") ?: return@mapNotNull null
                    val ms = t.toDate().time
                    maxMs = max(maxMs, ms)
                    NotificationEntity(
                        id = "LIKE_MEMO:$myUid:$memoId:$actorUid:$ms",
                        userUid = myUid,
                        type = NotificationType.LIKE,
                        actorUid = actorUid,
                        memoId = memoId,
                        commentId = null,
                        replyId = null,
                        createdAtMs = ms,
                        seen = false,
                        pushed = false
                    )
                }

                insertedAll += dao.insertIgnore(list)
                if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
            }

            run {
                val key = stateKeyMemoComments(myUid, memoId)
                if (isDenied(dao, key)) return@run
                val last = dao.getState(key) ?: 0L

                val snaps = try {
                    fs.collection("memos").document(memoId)
                        .collection("comments")
                        .orderBy("createdAt", Query.Direction.ASCENDING)
                        .whereGreaterThan("createdAt", ts(last))
                        .limit(200)
                        .get().await()
                } catch (e: Exception) {
                    if (isPermissionDenied(e)) {
                        Log.w(TAG, "PERMISSION_DENIED reading memo comments; skipping. memo=$memoId")
                        markDenied(dao, key)
                        return@run
                    }
                    throw e
                }

                var maxMs = last
                val list = snaps.documents.mapNotNull { d ->
                    val actorUid = d.getString("userUid") ?: return@mapNotNull null
                    val t = d.getTimestamp("createdAt") ?: return@mapNotNull null
                    val ms = t.toDate().time
                    maxMs = max(maxMs, ms)

                    NotificationEntity(
                        id = "COMMENT:$myUid:$memoId:${d.id}:$actorUid:$ms",
                        userUid = myUid,
                        type = NotificationType.COMMENT,
                        actorUid = actorUid,
                        memoId = memoId,
                        commentId = d.id,
                        replyId = null,
                        createdAtMs = ms,
                        seen = false,
                        pushed = false
                    )
                }

                insertedAll += dao.insertIgnore(list)
                if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
            }

            if (idx < MAX_THREAD_REPLY_MEMOS) {
                insertedAll += syncMemoThreadReplies(dao, fs, myUid, memoId)
            }
        }

        return insertedAll
    }

    private suspend fun syncMemoThreadReplies(
        dao: NotificationsDao,
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String,
        memoId: String
    ): List<Long> {
        val insertedAll = mutableListOf<Long>()

        val commentDocs = try {
            fs.collection("memos").document(memoId)
                .collection("comments")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .limit(MAX_THREAD_COMMENTS_PER_MEMO.toLong())
                .get().await()
                .documents
        } catch (e: Exception) {
            if (isPermissionDenied(e)) {
                Log.w(TAG, "PERMISSION_DENIED reading memo comments for thread replies; skipping. memo=$memoId")
                return emptyList()
            }
            throw e
        }

        for (c in commentDocs) {
            val commentId = c.id

            run {
                val key = stateKeyMemoThreadReplies(myUid, memoId, commentId)
                if (isDenied(dao, key)) return@run
                val last = dao.getState(key) ?: 0L

                val snaps = try {
                    fs.collection("memos").document(memoId)
                        .collection("comments").document(commentId)
                        .collection("replies")
                        .orderBy("createdAt", Query.Direction.ASCENDING)
                        .whereGreaterThan("createdAt", ts(last))
                        .limit(200)
                        .get().await()
                } catch (e: Exception) {
                    if (isPermissionDenied(e)) {
                        Log.w(TAG, "PERMISSION_DENIED reading thread replies; skipping. memo=$memoId comment=$commentId")
                        markDenied(dao, key)
                        return@run
                    }
                    throw e
                }

                var maxMs = last
                val list = snaps.documents.mapNotNull { d ->
                    val actorUid = d.getString("userUid") ?: return@mapNotNull null
                    val t = d.getTimestamp("createdAt") ?: return@mapNotNull null
                    val ms = t.toDate().time
                    if (ms <= last) return@mapNotNull null
                    maxMs = max(maxMs, ms)

                    val replyToUid = d.getString("replyToUid")
                    val replyToReplyId = d.getString("replyToReplyId")

                    val type = if (replyToUid == myUid) {
                        if (!replyToReplyId.isNullOrBlank()) NotificationType.REPLY_TO_REPLY else NotificationType.REPLY
                    } else {
                        NotificationType.COMMENT
                    }

                    NotificationEntity(
                        id = notifIdForReply(myUid, memoId, commentId, d.id),
                        userUid = myUid,
                        type = type,
                        actorUid = actorUid,
                        memoId = memoId,
                        commentId = commentId,
                        replyId = d.id,
                        createdAtMs = ms,
                        seen = false,
                        pushed = false
                    )
                }

                insertedAll += dao.insertIgnore(list)
                if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
            }
        }

        return insertedAll
    }

    private suspend fun syncMyCommentLikesAndReplies(
        dao: NotificationsDao,
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String,
        commentRefs: List<Pair<String, String>>
    ): List<Long> {
        val insertedAll = mutableListOf<Long>()

        for ((memoId, commentId) in commentRefs) {

            run {
                val key = stateKeyCommentLikes(myUid, memoId, commentId)
                if (isDenied(dao, key)) return@run
                val last = dao.getState(key) ?: 0L

                val snaps = try {
                    fs.collection("memos").document(memoId)
                        .collection("comments").document(commentId)
                        .collection("likers")
                        .orderBy("ts", Query.Direction.ASCENDING)
                        .whereGreaterThan("ts", ts(last))
                        .limit(200)
                        .get().await()
                } catch (e: Exception) {
                    if (isPermissionDenied(e)) {
                        Log.w(TAG, "PERMISSION_DENIED reading comment likers; skipping. memo=$memoId comment=$commentId")
                        markDenied(dao, key)
                        return@run
                    }
                    throw e
                }

                var maxMs = last
                val list = snaps.documents.mapNotNull { d ->
                    val actorUid = d.id
                    val t = d.getTimestamp("ts") ?: return@mapNotNull null
                    val ms = t.toDate().time
                    maxMs = max(maxMs, ms)

                    NotificationEntity(
                        id = "LIKE_COMMENT:$myUid:$memoId:$commentId:$actorUid:$ms",
                        userUid = myUid,
                        type = NotificationType.LIKE_COMMENT,
                        actorUid = actorUid,
                        memoId = memoId,
                        commentId = commentId,
                        replyId = null,
                        createdAtMs = ms,
                        seen = false,
                        pushed = false
                    )
                }

                insertedAll += dao.insertIgnore(list)
                if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
            }

            run {
                val key = stateKeyCommentReplies(myUid, memoId, commentId)
                if (isDenied(dao, key)) return@run
                val last = dao.getState(key) ?: 0L

                val snaps = try {
                    fs.collection("memos").document(memoId)
                        .collection("comments").document(commentId)
                        .collection("replies")
                        .orderBy("createdAt", Query.Direction.ASCENDING)
                        .whereGreaterThan("createdAt", ts(last))
                        .limit(500)
                        .get().await()
                } catch (e: Exception) {
                    if (isPermissionDenied(e)) {
                        Log.w(TAG, "PERMISSION_DENIED reading replies; skipping. memo=$memoId comment=$commentId")
                        markDenied(dao, key)
                        return@run
                    }
                    throw e
                }

                var maxMs = last
                val list = snaps.documents.mapNotNull { d ->
                    val actorUid = d.getString("userUid") ?: return@mapNotNull null
                    val t = d.getTimestamp("createdAt") ?: return@mapNotNull null
                    val ms = t.toDate().time
                    if (ms <= last) return@mapNotNull null
                    maxMs = max(maxMs, ms)

                    val replyToReplyId = d.getString("replyToReplyId")
                    val replyToUid = d.getString("replyToUid")

                    val type = if (replyToUid == myUid) {
                        if (!replyToReplyId.isNullOrBlank()) NotificationType.REPLY_TO_REPLY else NotificationType.REPLY
                    } else {
                        NotificationType.COMMENT
                    }

                    NotificationEntity(
                        id = notifIdForReply(myUid, memoId, commentId, d.id),
                        userUid = myUid,
                        type = type,
                        actorUid = actorUid,
                        memoId = memoId,
                        commentId = commentId,
                        replyId = d.id,
                        createdAtMs = ms,
                        seen = false,
                        pushed = false
                    )
                }

                insertedAll += dao.insertIgnore(list)
                if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
            }
        }

        return insertedAll
    }

    private suspend fun syncMyReplyLikesAndRepliesToReply(
        dao: NotificationsDao,
        fs: com.google.firebase.firestore.FirebaseFirestore,
        myUid: String,
        replyRefs: List<Triple<String, String, String>>
    ): List<Long> {
        val insertedAll = mutableListOf<Long>()

        for ((memoId, commentId, replyId) in replyRefs) {

            run {
                val key = stateKeyReplyLikes(myUid, memoId, commentId, replyId)
                if (isDenied(dao, key)) return@run
                val last = dao.getState(key) ?: 0L

                val snaps = try {
                    fs.collection("memos").document(memoId)
                        .collection("comments").document(commentId)
                        .collection("replies").document(replyId)
                        .collection("likers")
                        .orderBy("ts", Query.Direction.ASCENDING)
                        .whereGreaterThan("ts", ts(last))
                        .limit(200)
                        .get().await()
                } catch (e: Exception) {
                    if (isPermissionDenied(e)) {
                        Log.w(TAG, "PERMISSION_DENIED reading reply likers; skipping. memo=$memoId comment=$commentId reply=$replyId")
                        markDenied(dao, key)
                        return@run
                    }
                    throw e
                }

                var maxMs = last
                val list = snaps.documents.mapNotNull { d ->
                    val actorUid = d.id
                    val t = d.getTimestamp("ts") ?: return@mapNotNull null
                    val ms = t.toDate().time
                    maxMs = max(maxMs, ms)

                    NotificationEntity(
                        id = "LIKE_REPLY:$myUid:$memoId:$commentId:$replyId:$actorUid:$ms",
                        userUid = myUid,
                        type = NotificationType.LIKE_REPLY,
                        actorUid = actorUid,
                        memoId = memoId,
                        commentId = commentId,
                        replyId = replyId,
                        createdAtMs = ms,
                        seen = false,
                        pushed = false
                    )
                }

                insertedAll += dao.insertIgnore(list)
                if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
            }

            run {
                val key = stateKeyRepliesToReply(myUid, memoId, commentId, replyId)
                if (isDenied(dao, key)) return@run
                val last = dao.getState(key) ?: 0L

                val snaps = try {
                    fs.collection("memos").document(memoId)
                        .collection("comments").document(commentId)
                        .collection("replies")
                        .whereEqualTo("replyToReplyId", replyId)
                        .limit(500)
                        .get().await()
                } catch (e: Exception) {
                    if (isPermissionDenied(e)) {
                        Log.w(TAG, "PERMISSION_DENIED reading replies-to-reply; skipping. memo=$memoId comment=$commentId reply=$replyId")
                        markDenied(dao, key)
                        return@run
                    }
                    throw e
                }

                var maxMs = last
                val list = snaps.documents.mapNotNull { d ->
                    val actorUid = d.getString("userUid") ?: return@mapNotNull null
                    val targetReplyId = d.getString("replyToReplyId")
                    if (targetReplyId != replyId) return@mapNotNull null

                    val t = d.getTimestamp("createdAt") ?: return@mapNotNull null
                    val ms = t.toDate().time
                    if (ms <= last) return@mapNotNull null
                    maxMs = max(maxMs, ms)

                    NotificationEntity(
                        id = notifIdForReply(myUid, memoId, commentId, d.id),
                        userUid = myUid,
                        type = NotificationType.REPLY_TO_REPLY,
                        actorUid = actorUid,
                        memoId = memoId,
                        commentId = commentId,
                        replyId = d.id,
                        createdAtMs = ms,
                        seen = false,
                        pushed = false
                    )
                }

                insertedAll += dao.insertIgnore(list)
                if (maxMs > last) dao.putState(NotifStateEntity(key, maxMs))
            }
        }

        return insertedAll
    }
}