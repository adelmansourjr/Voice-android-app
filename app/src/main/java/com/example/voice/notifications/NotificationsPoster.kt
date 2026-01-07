package com.example.voice.notifications

// helper to post system notifications for newly inserted events
// this adapts local notification rows into os level notifications
// design note
// respect app foreground state and os level toggles before posting

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.voice.MainActivity
import com.example.voice.R

object NotificationsPoster {

  private const val TAG = "NotifPoster"

  private const val CHANNEL_ID = "voice_social"
  private const val CHANNEL_NAME = "Voice activity"

  private fun ensureChannel(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val existing = nm.getNotificationChannel(CHANNEL_ID)
      if (existing == null) {
        val ch = NotificationChannel(
          CHANNEL_ID,
          CHANNEL_NAME,
          NotificationManager.IMPORTANCE_DEFAULT
        )
        ch.description = "Likes, comments, replies, follows"
        nm.createNotificationChannel(ch)
      }
    }
  }

  fun post(context: Context, uid: String, newlyInserted: List<NotificationEntity>) {
    if (newlyInserted.isEmpty()) return

    // if you only want os notifications when not in app
    if (AppForeground.isForeground()) {
      Log.d(TAG, "skip: app is foreground")
      return
    }

    // system level app notification toggle or channel disabled
    if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
      Log.w(TAG, "skip: notifications disabled at OS level")
      return
    }

    // android 13 runtime permission
    if (Build.VERSION.SDK_INT >= 33) {
      val granted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.POST_NOTIFICATIONS
      ) == PackageManager.PERMISSION_GRANTED
      if (!granted) {
        Log.w(TAG, "skip: POST_NOTIFICATIONS not granted")
        return
      }
    }

    ensureChannel(context)
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    newlyInserted.take(8).forEachIndexed { idx, n ->
      val (title, text) = buildText(n)

      val intent = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra("notif_type", n.type.name)
        putExtra("notif_memoId", n.memoId)
        putExtra("notif_commentId", n.commentId)
        putExtra("notif_replyId", n.replyId)
        putExtra("notif_actorUid", n.actorUid)
      }

      val pi = PendingIntent.getActivity(
        context,
        (n.id.hashCode()),
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
      )

      val notif = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_name) // set your notif icon
        .setContentTitle(title)
        .setContentText(text)
        .setAutoCancel(true)
        .setContentIntent(pi)
        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        .build()

      nm.notify(n.id.hashCode() + idx, notif)
    }
  }

  private fun buildText(n: NotificationEntity): Pair<String, String> {
    val title = when (n.type) {
      NotificationType.FOLLOW -> "New follower"
      NotificationType.LIKE -> "New like"
      NotificationType.COMMENT -> "New comment"
      NotificationType.REPLY -> "New reply"
      NotificationType.REPLY_TO_REPLY -> "New reply"
      NotificationType.LIKE_COMMENT -> "Comment liked"
      NotificationType.LIKE_REPLY -> "Reply liked"
    }

    val who = n.actorUid?.let { "Someone" } ?: "Someone"
    val text = when (n.type) {
      NotificationType.FOLLOW -> "$who followed you"
      NotificationType.LIKE -> "$who liked your post"
      NotificationType.COMMENT -> "$who commented on your post"
      NotificationType.REPLY -> "$who replied to your comment"
      NotificationType.REPLY_TO_REPLY -> "$who replied to your reply"
      NotificationType.LIKE_COMMENT -> "$who liked your comment"
      NotificationType.LIKE_REPLY -> "$who liked your reply"
    }
    return title to text
  }
}