package com.example.voice.home.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await

@Stable
data class ViewerAuthState(
    val uid: String?,
    val isLoading: Boolean,
    val hasFailed: Boolean,
)

/**
 * Ensures we have a viewer uid.
 * - If providedUid exists -> use it
 * - Else if Firebase.auth.currentUser exists -> use it
 * - Else attempt anonymous sign-in (retries)
 *
 * This prevents “infinite skeleton” caused by never attaching listeners.
 */
@Composable
fun rememberViewerAuth(
    providedUid: String?,
    refreshKey: Int,
): ViewerAuthState {
    var uid by remember(providedUid, refreshKey) { mutableStateOf<String?>(providedUid) }
    var loading by remember(providedUid, refreshKey) { mutableStateOf(providedUid == null) }
    var failed by remember(providedUid, refreshKey) { mutableStateOf(false) }

    LaunchedEffect(providedUid, refreshKey) {
        // reset when keys change
        uid = providedUid
        loading = (providedUid == null)
        failed = false

        if (providedUid != null) return@LaunchedEffect

        // 1) already authed?
        Firebase.auth.currentUser?.uid?.let {
            uid = it
            loading = false
            return@LaunchedEffect
        }

        // 2) retry anon sign-in (network/auth can be flaky on cold start)
        val delays = longArrayOf(0L, 600L, 1200L, 1800L, 2500L)
        var got: String? = null
        for (d in delays) {
            if (d > 0) delay(d)
            got = runCatching { Firebase.auth.signInAnonymously().await().user?.uid }.getOrNull()
            if (!got.isNullOrBlank()) break
        }

        if (!got.isNullOrBlank()) {
            uid = got
            loading = false
            failed = false
        } else {
            // fail closed: stop infinite loading and show a message instead
            uid = null
            loading = false
            failed = true
        }
    }

    return ViewerAuthState(
        uid = uid,
        isLoading = loading && uid == null && !failed,
        hasFailed = failed && uid == null,
    )
}