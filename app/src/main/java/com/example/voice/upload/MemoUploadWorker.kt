package com.example.voice.upload

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.StorageMetadata
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.tasks.await
import android.util.Log
import com.example.voice.util.normalizeHandle
import java.io.File
import java.util.UUID
import kotlin.math.roundToInt

class MemoUploadWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    // worker responsible for uploading a recorded memo to firebase storage and firestore
    // design goals
    // keep upload work off the ui thread and resilient to app restarts
    // provide visible progress via a foreground notification so the user understands status
    // include required metadata so storage rules can validate the upload
    // clean up temporary files after upload to avoid consuming device storage

    companion object {
        private const val TAG = "MemoUploadWorker"
        private const val CHANNEL_ID = "voice_uploads"
        private const val NOTIF_ID = 2221

        // inputs
        const val K_FILE = "file"
        const val K_IS_WAV = "is_wav"
        const val K_TITLE = "title"
        const val K_DESC = "desc"
        const val K_PUBLIC = "public"
        const val K_DURATION_MS = "duration_ms"
        const val K_DOC_ID = "doc_id"

        // progress
        const val K_PROGRESS = "progress" // int 0..100

        internal const val UNIQUE_UPLOAD_PREFIX = "memo-upload-"

        fun enqueue(
            wm: WorkManager,
            file: File,
            isWav: Boolean,
            title: String,
            description: String,
            isPublic: Boolean,
            durationMs: Long
        ): String {
            // enqueue helper builds a unique work request for a single memo upload
            // the work is constrained to network connected, and is expedited when possible
            // returned doc id is the canonical memo id used by storage and firestore
            val docId = UUID.randomUUID().toString().replace("-", "")
            val input = workDataOf(
                K_FILE to file.absolutePath,
                K_IS_WAV to isWav,
                K_TITLE to title,
                K_DESC to description,
                K_PUBLIC to isPublic,
                K_DURATION_MS to durationMs,
                K_DOC_ID to docId
            )

            // each upload is isolated in its own unique work name so retries and replacements do not collide
            // ExistingWorkPolicy.REPLACE ensures a re-recorded memo with the same docId won't queue duplicates
            val req = OneTimeWorkRequestBuilder<MemoUploadWorker>()
                .setInputData(input)
                .setConstraints(
                    Constraints.Builder()
                        // uploads require network; this prevents immediate failure when offline
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                // expedite to start sooner when possible; fall back gracefully when quota is exceeded
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()

            wm.enqueueUniqueWork(UNIQUE_UPLOAD_PREFIX + docId, ExistingWorkPolicy.REPLACE, req)
            return docId
        }
    }

    override suspend fun doWork(): Result {
        // core work method runs on a coroutine dispatcher provided by coroutine worker
        // the implementation follows these steps
        // 1 validate inputs and file existence
        // 2 start foreground notification so the upload is visible and not killed
        // 3 ensure auth, sign in anonymously if needed
        // 4 upload file with required custom metadata so storage rules accept the request
        // 5 write a firestore document representing the memo, using a server timestamp
        // 6 report progress updates and handle failures gracefully
        val path = inputData.getString(K_FILE) ?: return Result.failure()
        val file = File(path)
        val docIdAtStart = inputData.getString(K_DOC_ID) ?: "<unknown>"

        try {
            // fail early if the temp recording file does not exist (e.g., cleaned up by OS or user)
            if (!file.exists()) return Result.failure()

            // create notification channel when necessary, then start foreground
            // starting in foreground protects the worker from background restrictions
            createChannel()
            // start in foreground immediately so the worker is treated as user-visible work
            // android 14 requires a service type for foreground work in many cases
            setForeground(getForeground(0))

            val isWav = inputData.getBoolean(K_IS_WAV, true)
            val title = inputData.getString(K_TITLE) ?: "Untitled"
            val desc = inputData.getString(K_DESC) ?: ""
            val isPublic = inputData.getBoolean(K_PUBLIC, true)
            val durationMs = inputData.getLong(K_DURATION_MS, 0L)
            val docId = inputData.getString(K_DOC_ID) ?: return Result.failure()

            // ensure authentication is present, anonymous sign in is acceptable
            // user id is needed to write the storage path and associate the memo with the user
            val user = Firebase.auth.currentUser ?: Firebase.auth.signInAnonymously().await().user
            val uid = requireNotNull(user).uid

            val ext = if (isWav) "wav" else "m4a"
            // Your rules accept audio/*; use canonical content types
            // note: some ecosystems prefer audio/mp4 for m4a; keep this consistent with your rules/clients
            val contentType = if (isWav) "audio/wav" else "audio/m4a"

            val storage = Firebase.storage
            // debug logging is wrapped in try/catch to avoid crashing worker on vendor-specific Log issues
            try {
                Log.d(
                    TAG,
                    "starting upload doc=$docId file=${file.absolutePath} isWav=$isWav ext=$ext contentType=$contentType"
                )
            } catch (_: Throwable) {}

            // storage path is user-scoped and memo-scoped so rules can validate ownership and write location
            val storageRef = storage.reference.child("users/$uid/memos/${docId}.$ext")

            // custom metadata is attached to the upload so server rules can validate the request
            // including memo id inside metadata binds the uploaded object to the firestore document
            val metadata: StorageMetadata = StorageMetadata.Builder()
                .setContentType(contentType)
                .setCustomMetadata("memoId", docId)   // <-- required by your rules
                .build()

            // putFile streams from disk; this is memory-safe for large recordings
            val task = storageRef.putFile(Uri.fromFile(file), metadata)

            // progress listener updates work progress and (occasionally) the foreground notification
            // note: we update the notification every ~10% to avoid excessive foreground updates
            task.addOnProgressListener { snap ->
                val p = if (snap.totalByteCount > 0)
                    ((snap.bytesTransferred.toDouble() / snap.totalByteCount) * 100).roundToInt()
                else 0

                // progress is exposed to the UI (e.g., WorkManager observer) even if notification is hidden
                setProgressAsync(workDataOf(K_PROGRESS to p))

                // foreground notification updates are throttled by p%10 check to reduce churn
                if (p % 10 == 0) setForegroundAsync(getForeground(p))
            }

            // await upload completion, this will throw on network or rules failures
            task.await()

            // download url is used by clients to stream audio without needing to compute a storage path
            val downloadUrl = storageRef.downloadUrl.await().toString()

            // prefer the firestore profile for display name and handle when available
            // this avoids showing "User abc123" on the first post when profile already exists
            val profileSnap = runCatching {
                Firebase.firestore.collection("users").document(uid).get().await()
            }.getOrNull()

            val displayName = profileSnap?.getString("displayName")?.takeIf { !it.isNullOrBlank() }
                ?: Firebase.auth.currentUser?.displayName?.takeIf { !it.isNullOrBlank() }
                ?: "User ${uid.take(6)}"

            // normalize handle to a stable form (no '@', lowercase); fallback to email prefix then uid fragment
            val handle = normalizeHandle(profileSnap?.getString("handle"))
                ?: normalizeHandle(Firebase.auth.currentUser?.email?.substringBefore("@"))
                ?: uid.takeLast(6)

            // durationSec is bounded to match feed UX expectations (and any rules/constraints you enforce)
            val durationSec = ((durationMs / 1000L).toInt()).coerceIn(1, 15)

            // build the firestore document payload, using server timestamp for createdAt
            // include storagePath and audioUrl so clients can play or reference the file
            val payload = mapOf(
                "userUid" to uid,
                "displayName" to displayName,
                "handle" to handle,
                "title" to title,
                "description" to desc.ifBlank { null },
                "durationSec" to durationSec,
                // accentHex is included so memo cards can render without joining against user doc
                "accentHex" to "#E53935",
                "visibility" to if (isPublic) "public" else "private",
                "audioUrl" to downloadUrl,
                "storagePath" to storageRef.path,           // e.g. users/{uid}/memos/....m4a
                "createdAt" to FieldValue.serverTimestamp(),
                // likes stored as numeric counter; 0L avoids type ambiguity in firestore rules
                "likes" to 0L
            )

            // write the memo document under the pre-generated docId for stable linking and notifications
            Firebase.firestore.collection("memos").document(docId).set(payload).await()

            // mark progress complete and update foreground notification one last time
            setProgress(workDataOf(K_PROGRESS to 100))
            setForeground(getForeground(100))
            return Result.success()
        } catch (e: Exception) {
            // Log the exception so we can see the underlying cause in logcat
            try { Log.e(TAG, "upload failed for doc=$docIdAtStart", e) } catch (_: Throwable) {}
            // Keep a visible failure state instead of a silent crash
            setForeground(getForeground(-1))
            return Result.failure()
        } finally {
            // always attempt to clean up the temp file to avoid accumulating recordings on disk
            // failure to delete is non-fatal (e.g., file already removed or locked by OS)
            runCatching { file.delete() }
        }
    }

    private fun getForeground(progress: Int): ForegroundInfo {
        // foreground notification communicates upload state and prevents the worker from being killed
        // progress < 0 signals failure; 0..99 indicates in-progress; >=100 indicates completion stage
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setColor(0xFFE53935.toInt())
            .setContentTitle("Uploading voice memo")
            .setContentText(
                when {
                    progress < 0 -> "Failed"
                    progress in 0..99 -> "In progress… $progress%"
                    else -> "Finishing up…"
                }
            )
            .setOnlyAlertOnce(true)
            // ongoing prevents swipe-dismiss while upload is active, matching user expectations
            .setOngoing(progress in 0..99)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .build()

        // android 14+ requires specifying the foreground service type for many foreground workers
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC   // Android 14 requirement
            )
        } else {
            ForegroundInfo(NOTIF_ID, notif)
        }
    }

    private fun createChannel() {
        // notification channel is required on android O+ or notifications will not show
        // importance low avoids sound/vibration spam for background uploads
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr =
                applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Voice uploads",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply { description = "Background upload status for voice memos" }
                )
            }
        }
    }
}