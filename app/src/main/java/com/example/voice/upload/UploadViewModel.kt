package com.example.voice.upload

import android.app.Application
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn

@OptIn(ExperimentalCoroutinesApi::class)
class UploadViewModel(app: Application) : AndroidViewModel(app) {
    private val wm = WorkManager.getInstance(app)

    // upload viewmodel centralizes ui state and exposes workmanager status
    // flows are used so the ui can observe progress and work state reactively

    private val _title = MutableStateFlow(TextFieldValue(""))
    val title: StateFlow<TextFieldValue> = _title.asStateFlow()

    private val _desc = MutableStateFlow(TextFieldValue(""))
    val desc: StateFlow<TextFieldValue> = _desc.asStateFlow()

    private val _activeDocId = MutableStateFlow<String?>(null)
    val activeDocId: StateFlow<String?> = _activeDocId.asStateFlow()

    // activeWorkName maps the active doc id to the unique work name used by workmanager
    // stateIn keeps the flow hot while the ui is actively subscribed
    private val activeWorkName: StateFlow<String?> = _activeDocId
        .map { id -> id?.let { UNIQUE_UPLOAD_PREFIX + it } }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // workInfo reflects the current workinfo for the active upload if any
    // flatMapLatest switches observation whenever a different doc id becomes active
    val workInfo: StateFlow<WorkInfo?> = activeWorkName
        .flatMapLatest { name ->
            if (name == null) flowOf(null)
            else wm.getWorkInfosForUniqueWorkFlow(name).map { it.firstOrNull() }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    // workProgress extracts the integer progress from workinfo progress data
    // distinctUntilChanged prevents unnecessary ui updates for the same value
    val workProgress: StateFlow<Int> = workInfo
        .map { it?.progress?.getInt(MemoUploadWorker.K_PROGRESS, 0) ?: 0 }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    // workState exposes the current work manager state for the active upload
    val workState: StateFlow<WorkInfo.State?> = workInfo
        .map { it?.state }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun setTitle(v: TextFieldValue) {
        _title.value = v
    }

    fun setDesc(v: TextFieldValue) {
        _desc.value = v
    }

    fun clearActiveUpload() {
        _activeDocId.value = null
    }

    // enqueueUpload enqueues a one time work request for the provided file path
    // after enqueuing the viewmodel clears title and desc and publishes the active doc id
    // ui observes workProgress and workState to provide upload feedback
    fun enqueueUpload(
        filePath: String,
        durationMs: Long,
        isWav: Boolean,
        isPublic: Boolean,
    ): String {
        val docId = MemoUploadWorker.enqueue(
            wm = wm,
            file = java.io.File(filePath),
            isWav = isWav,
            title = _title.value.text.trim().ifBlank { "Untitled" },
            description = _desc.value.text.trim().ifBlank { "" },
            isPublic = isPublic,
            durationMs = durationMs
        )

        _activeDocId.value = docId
        _title.value = TextFieldValue("")
        _desc.value = TextFieldValue("")
        return docId
    }
}
