package com.example.voice.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

// minimal app level wiring used by main activity
// keeps channel creation in one place without changing existing notification posting logic
object NotificationsSystemNotifier {

  private const val CHANNEL_ID = "voice_social"
  private const val CHANNEL_NAME = "Voice activity"

  fun ensureChannel(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      if (nm.getNotificationChannel(CHANNEL_ID) == null) {
        val ch = NotificationChannel(
          CHANNEL_ID,
          CHANNEL_NAME,
          NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
          description = "Likes, comments, replies, follows"
        }
        nm.createNotificationChannel(ch)
      }
    }
  }
}
