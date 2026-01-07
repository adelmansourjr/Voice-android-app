package com.example.voice.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.voice.R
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

// best effort device only instant notifications
// runs as a foreground service so firestore snapshot listeners can stay alive in background
// uses targeted listeners memos query plus recent comments and recent replies as triggers
// on triggers run notifications sync engine which writes room and posts os notifications
class RealtimeNotificationsService : Service() {

  companion object {
    const val ACTION_START = "com.example.voice.notifications.RealtimeNotificationsService.START"
    const val ACTION_STOP = "com.example.voice.notifications.RealtimeNotificationsService.STOP"
    const val EXTRA_UID = "uid"

    private const val TAG = "RealtimeNotifSvc"

    private const val SERVICE_CHANNEL_ID = "voice_realtime_service"
    private const val SERVICE_CHANNEL_NAME = "Voice background"

    private const val FOREGROUND_ID = 9001

    // keep these conservative to avoid creating too many listeners
    private const val MAX_MEMOS = 25
    private const val MAX_COMMENTS_PER_MEMO = 50
    private const val MAX_REPLIES_PER_COMMENT = 50

    private const val SYNC_DEBOUNCE_MS = 900L

    private const val HEARTBEAT_MS = 60_000L

    private const val MAX_USER_MARKERS = 250L
  }

  private val serviceJob = SupervisorJob()
  private val scope = CoroutineScope(serviceJob + Dispatchers.IO)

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

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_START, null -> {
        val newUid = intent?.getStringExtra(EXTRA_UID)?.takeIf { it.isNotBlank() }
        if (newUid == null) {
          Log.w(TAG, "start requested without uid")
          stopSelf()
          return START_NOT_STICKY
        }

        if (uid == newUid && memosReg != null) {
          // already running for this uid
          return START_STICKY
        }

        uid = newUid
        trackedMemoIds = emptyList()
        trackedCommentRefs = emptyList()
        trackedReplyRefs = emptyList()
        startAsForeground()
        startListeners(newUid)
        startHeartbeat(newUid)
        requestSync("start")
        return START_STICKY
      }
      else -> return START_NOT_STICKY
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    runCatching { teardownListeners() }
    runCatching { debounceJob?.cancel() }
    runCatching { heartbeatJob?.cancel() }
    runCatching { restartJob?.cancel() }
    runCatching { serviceJob.cancel() }
  }

  private fun startAsForeground() {
    ensureServiceChannel()
    val notif = buildServiceNotification()
    startForeground(FOREGROUND_ID, notif)
  }

  private fun ensureServiceChannel() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    if (nm.getNotificationChannel(SERVICE_CHANNEL_ID) != null) return

    val ch = NotificationChannel(
      SERVICE_CHANNEL_ID,
      SERVICE_CHANNEL_NAME,
      NotificationManager.IMPORTANCE_MIN
    ).apply {
      description = "Keeps Voice running to deliver realtime activity notifications"
      setShowBadge(false)
    }
    nm.createNotificationChannel(ch)
  }

  private fun buildServiceNotification(): Notification {
    return NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
      .setSmallIcon(R.drawable.ic_stat_name)
      .setContentTitle("Voice")
      .setContentText("Listening for activity")
      .setOngoing(true)
      .setSilent(true)
      .setPriority(NotificationCompat.PRIORITY_MIN)
      .build()
  }

  private fun startListeners(uid: String) {
    teardownListeners()

    val fs = Firebase.firestore

    // per user markers cheap triggers and cover follows plus my comment and reply refs changes
    followersReg = fs.collection("users").document(uid)
      .collection("followers")
      .limit(MAX_USER_MARKERS)
      .addSnapshotListener { _, e ->
        if (e != null) {
          Log.w(TAG, "followers listener error: ${e.message}")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(uid, why = "followers_error")
          requestSync("followers_error")
          return@addSnapshotListener
        }
        restartAttempt = 0
        requestSync("followers")
      }

    commentRefsReg = fs.collection("users").document(uid)
      .collection("commentRefs")
      .orderBy("ts", Query.Direction.DESCENDING)
      .limit(MAX_USER_MARKERS)
      .addSnapshotListener { snap, e ->
        if (e != null) {
          Log.w(TAG, "commentRefs listener error: ${e.message}")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(uid, why = "commentRefs_error")
          requestSync("commentRefs_error")
          return@addSnapshotListener
        }
        restartAttempt = 0
        trackedCommentRefs = snap?.documents?.mapNotNull { d ->
          val memoId = d.getString("memoId") ?: return@mapNotNull null
          val commentId = d.getString("commentId") ?: return@mapNotNull null
          memoId to commentId
        }?.distinct() ?: emptyList()
        requestSync("commentRefs")
      }

    replyRefsReg = fs.collection("users").document(uid)
      .collection("replyRefs")
      .orderBy("ts", Query.Direction.DESCENDING)
      .limit(MAX_USER_MARKERS)
      .addSnapshotListener { snap, e ->
        if (e != null) {
          Log.w(TAG, "replyRefs listener error: ${e.message}")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(uid, why = "replyRefs_error")
          requestSync("replyRefs_error")
          return@addSnapshotListener
        }
        restartAttempt = 0
        trackedReplyRefs = snap?.documents?.mapNotNull { d ->
          val memoId = d.getString("memoId") ?: return@mapNotNull null
          val commentId = d.getString("commentId") ?: return@mapNotNull null
          val replyId = d.getString("replyId") ?: return@mapNotNull null
          Triple(memoId, commentId, replyId)
        }?.distinct() ?: emptyList()
        requestSync("replyRefs")
      }

    // memos query this will fire on memo doc updates such as likes counter
    memosReg = fs.collection("memos")
      .whereEqualTo("userUid", uid)
      .limit(MAX_MEMOS.toLong())
      .addSnapshotListener { snap, e ->
        if (e != null) {
          Log.w(TAG, "memos listener error: ${e.message}")
          requestSync("memos_error")
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(uid, why = "memos_error")
          return@addSnapshotListener
        }
        restartAttempt = 0
        val memoIds = snap?.documents?.map { it.id }?.distinct() ?: emptyList()
        trackedMemoIds = memoIds
        updateMemoListeners(memoIds)
        requestSync("memos")
      }
  }

  private fun updateMemoListeners(activeMemoIds: List<String>) {
    // remove listeners for memos no longer tracked
    val toRemove = commentRegs.keys - activeMemoIds.toSet()
    toRemove.forEach { memoId ->
      commentRegs.remove(memoId)?.remove()
      // remove reply listeners for this memo
      val replyKeys = replyRegs.keys.filter { it.startsWith("$memoId:") }
      replyKeys.forEach { k -> replyRegs.remove(k)?.remove() }
    }

    // add listeners for new memos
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
          requestSync("comments_error")
          val u = uid ?: return@addSnapshotListener
          if (isPermissionDenied(e)) return@addSnapshotListener
          scheduleRestart(u, why = "comments_error")
          return@addSnapshotListener
        }

        val commentIds = snap?.documents?.map { it.id }?.distinct() ?: emptyList()
        updateReplyListeners(memoId, commentIds)
        requestSync("comments")
      }

      commentRegs[memoId] = reg
    }
  }

  private fun updateReplyListeners(memoId: String, activeCommentIds: List<String>) {
    val activeKeys = activeCommentIds.map { "$memoId:$it" }.toSet()

    // remove reply listeners for comments no longer in the recent set
    val toRemove = replyRegs.keys.filter { it.startsWith("$memoId:") && it !in activeKeys }
    toRemove.forEach { k -> replyRegs.remove(k)?.remove() }

    // add reply listeners for new comments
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
          requestSync("replies_error")
          val u = uid ?: return@addSnapshotListener
          if (isPermissionDenied(e)) {
            // avoid restart loops this specific comment replies cannot be read
            replyRegs.remove(key)?.remove()
            return@addSnapshotListener
          }
          scheduleRestart(u, why = "replies_error")
          return@addSnapshotListener
        }
        requestSync("replies")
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

  private fun startHeartbeat(uid: String) {
    heartbeatJob?.cancel()
    heartbeatJob = scope.launch {
      while (true) {
        delay(HEARTBEAT_MS)
        if (this@RealtimeNotificationsService.uid != uid) return@launch
        requestSync("heartbeat")
      }
    }
  }

  private fun scheduleRestart(uid: String, why: String) {
    restartJob?.cancel()
    restartAttempt++
    val delayMs = min(60_000L, (1L shl min(6, restartAttempt)) * 750L)
    restartJob = scope.launch {
      delay(delayMs)
      if (this@RealtimeNotificationsService.uid != uid) return@launch
      Log.w(TAG, "restarting listeners after $why (attempt=$restartAttempt delayMs=$delayMs)")
      startListeners(uid)
      requestSync("restart:$why")
    }
  }

  private fun requestSync(reason: String) {
    val myUid = uid ?: return

    debounceJob?.cancel()
    debounceJob = scope.launch {
      delay(SYNC_DEBOUNCE_MS)
      runSyncLoop(myUid, reason)
    }
  }

  private suspend fun runSyncLoop(uid: String, reason: String) {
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
          NotificationsSyncEngine.sync(applicationContext, uid, hints)
        }.onFailure { e ->
          Log.w(TAG, "sync failed: ${e.message}", e)
        }
      } while (pending.get())
    } finally {
      syncing.set(false)
    }
  }
}
