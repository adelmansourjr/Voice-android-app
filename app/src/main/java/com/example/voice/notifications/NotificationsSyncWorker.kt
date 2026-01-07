package com.example.voice.notifications

// workmanager worker that runs a full notifications sync
// runs on a background thread and respects auth state

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.ktx.Firebase

class NotificationsSyncWorker(
  appContext: Context,
  params: WorkerParameters
) : CoroutineWorker(appContext, params) {

  override suspend fun doWork(): Result {
    val uid = Firebase.auth.currentUser?.uid ?: return Result.success()
    return runCatching {
      NotificationsSyncEngine.sync(applicationContext, uid)
    }.fold(
      onSuccess = { Result.success() },
      onFailure = { e ->
        // permission issues will not be fixed by retrying avoid retry loops
        if ((e as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
          Result.success()
        } else {
          Result.retry()
        }
      }
    )
  }
}