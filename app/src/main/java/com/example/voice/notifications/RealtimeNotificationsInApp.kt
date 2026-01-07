package com.example.voice.notifications

import android.content.Context
import android.util.Log
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.min
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground-only realtime trigger for notifications.
 *
 * This keeps in-app notifications fresh (Room updates) without pull-to-refresh.
 * OS notifications are still gated by `NotificationsPoster` + `AppForeground.isForeground()`.
 */
object RealtimeNotificationsInApp {

  private const val TAG = "RealtimeNotifInApp"

  // Conservative defaults; this is a trigger, actual notification generation happens in sync engine.
  private const val MAX_MEMOS = 25
  private const val MAX_COMMENTS_PER_MEMO = 50
  private const val MAX_REPLIES_PER_COMMENT = 50

  private const val SYNC_DEBOUNCE_MS = 900L

  private const val HEARTBEAT_MS = 20_000L

  private const val MAX_USER_MARKERS = 250L

  private val started = AtomicBoolean(false)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private var uid: String? = null

  @Volatile private var trackedMemoIds: List<String> = emptyList()
  @Volatile private var trackedCommentRefs: List<Pair<String, String>> = emptyList()
  @Volatile private var trackedReplyRefs: List<Triple<String, String, String>> = emptyList()

  private var heartbeatJob: Job? = null
  private var restartJob: Job? = null
  private var restartAttempt: Int = 0

  private var debounceJob: Job? = null
  private val syncing = AtomicBoolean(false)
  private val pending = AtomicBoolean(false)

  private var memosReg: ListenerRegistration? = null
  private var followersReg: ListenerRegistration? = null
  private var commentRefsReg: ListenerRegistration? = null
  private var replyRefsReg: ListenerRegistration? = null

  private val commentRegs = mutableMapOf<String, ListenerRegistration>() // memo id to reg
  private val replyRegs = mutableMapOf<String, ListenerRegistration>() // memo id colon comment id to reg

  private fun isPermissionDenied(e: Exception): Boolean {
    return (e as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
  }

  fun start(context: Context, uid: String) {
    if (uid.isBlank()) return
    val prev = this.uid
    this.uid = uid

    val firstStart = started.compareAndSet(false, true)

    // If uid changed while running, restart everything.
    if (!firstStart && prev != null && prev != uid) {
      teardownListeners()
      trackedMemoIds = emptyList()
      trackedCommentRefs = emptyList()
      trackedReplyRefs = emptyList()
    }

    startListeners(uid, context.applicationContext)
    startHeartbeat(context.applicationContext)
    requestSync(context, reason = if (firstStart) "start" else "resume")
  }

  fun stop() {
    started.set(false)
    uid = null
    debounceJob?.cancel()
    heartbeatJob?.cancel()
    restartJob?.cancel()
    restartAttempt = 0
    teardownListeners()
  }

  private fun startListeners(uid: String, context: Context) {
    teardownListeners()

    val fs = Firebase.firestore

    // Per-user markers: these are cheap, and cover follows + likes/replies on my comments/replies.
    followersReg = fs.collection("users").document(uid)
      .collection("followers")
      .limit(MAX_USER_MARKERS)
      .addSnapshotListener { _, e ->
        if (e != null) {
          Log.w(TAG, "followers listener error: ${e.message}")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(context, uid, why = "followers_error")
          requestSync(context, reason = "followers_error")
          return@addSnapshotListener
        }
        restartAttempt = 0
        requestSync(context, reason = "followers")
      }

    commentRefsReg = fs.collection("users").document(uid)
      .collection("commentRefs")
      .orderBy("ts", Query.Direction.DESCENDING)
      .limit(MAX_USER_MARKERS)
      .addSnapshotListener { snap, e ->
        if (e != null) {
          Log.w(TAG, "commentRefs listener error: ${e.message}")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(context, uid, why = "commentRefs_error")
          requestSync(context, reason = "commentRefs_error")
          return@addSnapshotListener
        }
        restartAttempt = 0
        trackedCommentRefs = snap?.documents?.mapNotNull { d ->
          val memoId = d.getString("memoId") ?: return@mapNotNull null
          val commentId = d.getString("commentId") ?: return@mapNotNull null
          memoId to commentId
        }?.distinct() ?: emptyList()
        requestSync(context, reason = "commentRefs")
      }

    replyRefsReg = fs.collection("users").document(uid)
      .collection("replyRefs")
      .orderBy("ts", Query.Direction.DESCENDING)
      .limit(MAX_USER_MARKERS)
      .addSnapshotListener { snap, e ->
        if (e != null) {
          Log.w(TAG, "replyRefs listener error: ${e.message}")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(context, uid, why = "replyRefs_error")
          requestSync(context, reason = "replyRefs_error")
          return@addSnapshotListener
        }
        restartAttempt = 0
        trackedReplyRefs = snap?.documents?.mapNotNull { d ->
          val memoId = d.getString("memoId") ?: return@mapNotNull null
          val commentId = d.getString("commentId") ?: return@mapNotNull null
          val replyId = d.getString("replyId") ?: return@mapNotNull null
          Triple(memoId, commentId, replyId)
        }?.distinct() ?: emptyList()
        requestSync(context, reason = "replyRefs")
      }

    memosReg = fs.collection("memos")
      .whereEqualTo("userUid", uid)
      .limit(MAX_MEMOS.toLong())
      .addSnapshotListener { snap, e ->
        if (e != null) {
          Log.w(TAG, "memos listener error: ${e.message}")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(context, uid, why = "memos_error")
          requestSync(context, reason = "memos_error")
          return@addSnapshotListener
        }

        restartAttempt = 0

        val memoIds = snap?.documents?.map { it.id }?.distinct() ?: emptyList()
        trackedMemoIds = memoIds
        updateMemoListeners(memoIds, context)
        requestSync(context, reason = "memos")
      }
  }

  private fun updateMemoListeners(activeMemoIds: List<String>, context: Context) {
    // Remove listeners for memos no longer tracked
    val toRemove = commentRegs.keys - activeMemoIds.toSet()
    toRemove.forEach { memoId ->
      commentRegs.remove(memoId)?.remove()
      val replyKeys = replyRegs.keys.filter { it.startsWith("$memoId:") }
      replyKeys.forEach { k -> replyRegs.remove(k)?.remove() }
    }

    val fs = Firebase.firestore
    activeMemoIds.forEach { memoId ->
      if (commentRegs.containsKey(memoId)) return@forEach

      val q = fs.collection("memos").document(memoId)
        .collection("comments")
        .orderBy("createdAt", Query.Direction.DESCENDING)
        .limit(MAX_COMMENTS_PER_MEMO.toLong())

      val reg = q.addSnapshotListener { snap, e ->
        if (e != null) {
          Log.w(TAG, "comments listener error memo=$memoId: ${e.message}")
          val u = uid ?: return@addSnapshotListener
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(context, u, why = "comments_error")
          requestSync(context, reason = "comments_error")
          return@addSnapshotListener
        }
        val commentIds = snap?.documents?.map { it.id }?.distinct() ?: emptyList()
        updateReplyListeners(memoId, commentIds, context)
        requestSync(context, reason = "comments")
      }

      commentRegs[memoId] = reg
    }
  }

  private fun updateReplyListeners(memoId: String, activeCommentIds: List<String>, context: Context) {
    val activeKeys = activeCommentIds.map { "$memoId:$it" }.toSet()

    val toRemove = replyRegs.keys.filter { it.startsWith("$memoId:") && it !in activeKeys }
    toRemove.forEach { k -> replyRegs.remove(k)?.remove() }

    val fs = Firebase.firestore
    activeCommentIds.forEach { commentId ->
      val key = "$memoId:$commentId"
      if (replyRegs.containsKey(key)) return@forEach

      val q = fs.collection("memos").document(memoId)
        .collection("comments").document(commentId)
        .collection("replies")
        .orderBy("createdAt", Query.Direction.DESCENDING)
        .limit(MAX_REPLIES_PER_COMMENT.toLong())

      val reg = q.addSnapshotListener { _, e ->
        if (e != null) {
          Log.w(TAG, "replies listener error memo=$memoId comment=$commentId: ${e.message}")
          val u = uid ?: return@addSnapshotListener
          if (isPermissionDenied(e)) {
            // Avoid restart loops; this specific comment's replies can't be read.
            replyRegs.remove(key)?.remove()
            return@addSnapshotListener
          }
          scheduleRestart(context, u, why = "replies_error")
          requestSync(context, reason = "replies_error")
          return@addSnapshotListener
        }

        requestSync(context, reason = "replies")
      }

      replyRegs[key] = reg
    }
  }

  private fun teardownListeners() {
    memosReg?.remove()
    memosReg = null

    followersReg?.remove()
    followersReg = null

    commentRefsReg?.remove()
    commentRefsReg = null

    replyRefsReg?.remove()
    replyRefsReg = null

    commentRegs.values.forEach { it.remove() }
    commentRegs.clear()

    replyRegs.values.forEach { it.remove() }
    replyRegs.clear()
  }

  fun pokeSync(context: Context, reason: String) {
    val u = uid ?: return
    requestSync(context, reason)
    // Ensure listeners exist (in case they were cleared)
    if (memosReg == null) startListeners(u, context.applicationContext)
  }

  private fun startHeartbeat(context: Context) {
    heartbeatJob?.cancel()
    heartbeatJob = scope.launch {
      while (started.get()) {
        delay(HEARTBEAT_MS)
        if (!started.get()) break
        requestSync(context, reason = "heartbeat")
      }
    }
  }

  private fun scheduleRestart(context: Context, uid: String, why: String) {
    if (!started.get()) return
    restartJob?.cancel()

    restartAttempt++
    val delayMs = min(60_000L, (1L shl min(6, restartAttempt)) * 750L)

    restartJob = scope.launch {
      delay(delayMs)
      if (!started.get()) return@launch
      if (this@RealtimeNotificationsInApp.uid != uid) return@launch
      Log.w(TAG, "restarting listeners after $why (attempt=$restartAttempt delayMs=$delayMs)")
      startListeners(uid, context)
      requestSync(context, reason = "restart:$why")
    }
  }

  private fun requestSync(context: Context, reason: String) {
    val myUid = uid ?: return

    debounceJob?.cancel()
    debounceJob = scope.launch {
      delay(SYNC_DEBOUNCE_MS)
      runSyncLoop(context.applicationContext, myUid, reason)
    }
  }

  private suspend fun runSyncLoop(context: Context, uid: String, reason: String) {
    if (!syncing.compareAndSet(false, true)) {
      pending.set(true)
      return
    }

    try {
      do {
        pending.set(false)
        runCatching {
          Log.d(TAG, "sync trigger=$reason")
          val hints = NotificationsSyncEngine.SyncHints(
            memoIds = trackedMemoIds,
            commentRefs = trackedCommentRefs,
            replyRefs = trackedReplyRefs
          )
          NotificationsSyncEngine.sync(context, uid, hints)
        }.onFailure { e ->
          Log.w(TAG, "sync failed: ${e.message}", e)
        }
      } while (pending.get())
    } finally {
      syncing.set(false)
    }
  }
}
