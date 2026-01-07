package com.example.voice.notifications

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

// helper to start and stop the realtime notifications foreground service
// this service is best effort and runs only on device while backgrounded
object RealtimeNotifications {

  private val started = AtomicBoolean(false)

  fun start(context: Context, uid: String) {
    if (uid.isBlank()) return
    started.set(true)

    val i = Intent(context, RealtimeNotificationsService::class.java)
      .setAction(RealtimeNotificationsService.ACTION_START)
      .putExtra(RealtimeNotificationsService.EXTRA_UID, uid)

    ContextCompat.startForegroundService(context, i)
  }

  fun stop(context: Context) {
    started.set(false)
    val i = Intent(context, RealtimeNotificationsService::class.java)
      .setAction(RealtimeNotificationsService.ACTION_STOP)
    // stop via action so the service can clean up listeners
    runCatching { context.startService(i) }
    runCatching { context.stopService(i) }
  }
}
