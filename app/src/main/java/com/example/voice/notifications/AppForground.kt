package com.example.voice.notifications

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

// app foreground helpers
// tracks whether the app is in the foreground and controls realtime notification delivery
// design note
// keep lifecycle handling small and fast to avoid blocking app startup
// prefer in app listeners while foregrounded and a lighter service while backgrounded
object AppForeground {
  private val isFg = AtomicBoolean(false)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  fun init(app: Application) {
    ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
      override fun onStart(owner: LifecycleOwner) {
        isFg.set(true)
        // stop realtime background service when app is foregrounded
        RealtimeNotifications.stop(app)

        // keep periodic fallback installed so work manager can recover missed events
        NotificationsWork.ensurePeriodic(app)

        // start in app realtime triggers so notifications refresh without manual pull
        // this avoids forcing a full sync when the app is active
        scope.launch(Dispatchers.IO) {
          val uid = Firebase.auth.currentUser?.uid
          if (!uid.isNullOrBlank()) {
            RealtimeNotificationsInApp.start(app, uid)
            // kick an immediate one shot sync in case listeners were cold started
            runCatching { NotificationsWork.runOnce(app) }
          }
        }
      }

      override fun onStop(owner: LifecycleOwner) {
        isFg.set(false)

        // stop in app triggers when app backgrounds so the service can take over
        RealtimeNotificationsInApp.stop()

        // start realtime background service best effort when app backgrounds
        scope.launch(Dispatchers.IO) {
          // keep periodic fallback installed as a safety net
          NotificationsWork.ensurePeriodic(app)

          val enabled = runCatching { NotificationsStore.pushEnabledFlow(app).first() }.getOrDefault(true)
          if (!enabled) {
            RealtimeNotifications.stop(app)
            return@launch
          }

          val uid = Firebase.auth.currentUser?.uid
          if (uid.isNullOrBlank()) {
            RealtimeNotifications.stop(app)
            return@launch
          }
          RealtimeNotifications.start(app, uid)

          // kick a one shot sync in case the service is throttled or killed
          runCatching { NotificationsWork.runOnce(app) }
        }
      }
    })
  }

  fun isForeground(): Boolean = isFg.get()
}

// backward compatible alias used by voice app
// this keeps older callers working without changing initialization
object ForegroundNotifications {
  fun install(app: Application) {
    AppForeground.init(app)
  }
}