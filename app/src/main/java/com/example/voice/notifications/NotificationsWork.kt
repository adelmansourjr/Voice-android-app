package com.example.voice.notifications

// helpers to schedule periodic and one time notification sync work
// this uses workmanager with sensible constraints to avoid wasting battery

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object NotificationsWork {

  private const val UNIQUE_PERIODIC = "notif_sync_periodic"
  private const val UNIQUE_ONCE = "notif_sync_once"

  fun ensurePeriodic(context: Context) {
    val constraints = Constraints.Builder()
      .setRequiredNetworkType(NetworkType.CONNECTED)
      .build()

    val req = PeriodicWorkRequestBuilder<NotificationsSyncWorker>(15, TimeUnit.MINUTES)
      .setConstraints(constraints)
      .build()

    WorkManager.getInstance(context)
      .enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, req)
  }

  // backwards compatible alias used by main activity
  fun schedule(context: Context) {
    ensurePeriodic(context)
  }

  suspend fun runOnce(context: Context) {
    val constraints = Constraints.Builder()
      .setRequiredNetworkType(NetworkType.CONNECTED)
      .build()

    val req = OneTimeWorkRequestBuilder<NotificationsSyncWorker>()
      .setConstraints(constraints)
      .build()

    WorkManager.getInstance(context)
      .enqueueUniqueWork(UNIQUE_ONCE, ExistingWorkPolicy.REPLACE, req)
  }
}