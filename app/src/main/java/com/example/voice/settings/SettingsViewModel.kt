package com.example.voice.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.voice.notifications.NotificationsStore
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// viewmodel for settings screen
// the viewmodel surface exposes flows for ui state and provides simple setters
// heavy lifting and side effects remain in stores or in the settings screen scope
class SettingsViewModel(
    application: Application
) : AndroidViewModel(application) {

    // application reference used for stores that require a context
    private val app: Application = application

    // appearance flow backed by datastore and converted to a stateflow
    // using a short sharing timeout to avoid keeping unnecessary coroutines alive
    val forceDark: StateFlow<Boolean> = AppearanceStore.forceDarkFlow(app)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // push related flows come from notifications store which centralizes push pref logic
    val pushEnabled: StateFlow<Boolean> = NotificationsStore.pushEnabledFlow(app)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val pushLikes: StateFlow<Boolean> = NotificationsStore.pushLikesFlow(app)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val pushFollows: StateFlow<Boolean> = NotificationsStore.pushFollowsFlow(app)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    val pushComments: StateFlow<Boolean> = NotificationsStore.pushCommentsFlow(app)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), true)

    // setters delegate to the backing stores on the io scope implicitly via viewmodel scope
    // these functions are intentionally simple so the ui can call them without heavy logic
    fun setForceDark(enabled: Boolean) {
        viewModelScope.launch {
            AppearanceStore.setForceDark(app, enabled)
        }
    }

    fun setPushEnabled(enabled: Boolean) {
        viewModelScope.launch {
            NotificationsStore.setPushEnabled(app, enabled)
        }
    }

    fun setPushLikes(enabled: Boolean) {
        viewModelScope.launch {
            NotificationsStore.setPushLikes(app, enabled)
        }
    }

    fun setPushFollows(enabled: Boolean) {
        viewModelScope.launch {
            NotificationsStore.setPushFollows(app, enabled)
        }
    }

    fun setPushComments(enabled: Boolean) {
        viewModelScope.launch {
            NotificationsStore.setPushComments(app, enabled)
        }
    }

    // helper to clear notifications stored locally for the given uid
    // suspending so callers can call it from a coroutine and show ui feedback
    suspend fun clearAllNotifications(uid: String?) {
        NotificationsStore.clearAllNotifications(app, uid)
    }
}
