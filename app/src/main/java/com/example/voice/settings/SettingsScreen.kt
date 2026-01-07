// file: app/src/main/java/com/example/voice/settings/SettingsScreen.kt
package com.example.voice.settings

// settings screen implements the main account and preference management ui
// this file coordinates ui state local persistence and firestore interactions
// comments explain why certain defensive checks and retries exist and describe expected side effects

import android.Manifest
import android.app.DatePickerDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import com.example.voice.ui.components.VoiceTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.scale
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.voice.util.PasswordPolicy
import com.example.voice.util.normalizeHandle
import com.google.firebase.Timestamp
import com.google.firebase.auth.EmailAuthProvider
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.ktx.auth
import com.google.firebase.auth.userProfileChangeRequest
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestoreException.Code
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import com.google.firebase.ktx.app
import com.google.firebase.storage.StorageMetadata
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.Locale
import kotlin.math.min

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit = {},
    onOpenNotifications: () -> Unit = {},
    onOpenBlockedUsers: () -> Unit = {}
) {
    // context used for content resolver image decoding and launching system settings intents
    val ctx = LocalContext.current
    // viewmodel stores local-only preferences and exposes small side-effecting helpers
    val vm: SettingsViewModel = viewModel()
    // scope is used to launch suspend work for button clicks and dialog confirmations
    val scope = rememberCoroutineScope()
    // snackbar host provides single place for all user-visible transient feedback
    val snack = remember { SnackbarHostState() }

    // firebase clients are created once and used throughout the screen for auth + firestore + storage
    val auth = Firebase.auth
    val db = Firebase.firestore
    val storage = Firebase.storage

    // reactive auth uid updates the ui when the firebase auth state changes
    // keep this small to avoid recomposing heavy ui components unnecessarily
    val uidState = remember { mutableStateOf(auth.currentUser?.uid) }
    DisposableEffect(auth) {
        // listener mirrors firebase auth state -> compose state so ui updates on sign-in/sign-out
        val listener = com.google.firebase.auth.FirebaseAuth.AuthStateListener { firebaseAuth ->
            uidState.value = firebaseAuth.currentUser?.uid
        }
        auth.addAuthStateListener(listener)
        onDispose { auth.removeAuthStateListener(listener) }
    }
    // uid is used as the authoritative key for all user-scoped documents and storage paths
    val uid = uidState.value

    // firebase identity (debug wrong project)
    // helpful when a build accidentally points to a different firebase project or app id
    @Suppress("UNUSED_VARIABLE")
    val projectId = remember { Firebase.app.options.projectId ?: "unknown" }
    @Suppress("UNUSED_VARIABLE")
    val appId = remember { Firebase.app.options.applicationId ?: "unknown" }

    // server status variables reflect whether firestore documents exist and track last errors
    // these are informational and used to adjust ui messaging and validation
    var serverUserDocExists by remember { mutableStateOf<Boolean?>(null) }
    var serverPrivateDocExists by remember { mutableStateOf<Boolean?>(null) }
    var lastFirestoreError by remember { mutableStateOf<String?>(null) }
    var loadingFromServer by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }

    // editable fields mirror auth and firestore fields for local editing
    // changes are applied when the user taps save and the save flow handles server sync
    var displayName by remember { mutableStateOf(TextFieldValue(auth.currentUser?.displayName.orEmpty())) }
    var email by remember { mutableStateOf(TextFieldValue(auth.currentUser?.email.orEmpty())) }
    var handle by remember { mutableStateOf(TextFieldValue("")) }
    var handleLocked by remember { mutableStateOf(false) } // kept for compatibility
    var bio by remember { mutableStateOf(TextFieldValue("")) }
    var avatarUrl by remember { mutableStateOf(auth.currentUser?.photoUrl?.toString()) }

    // email change is a two step flow
    // the app sends a verification link to the new email and marks pending until the user confirms
    // this avoids replacing the auth email prematurely and prevents account confusion
    var pendingEmail by remember { mutableStateOf<String?>(null) }

    // date of birth is stored in the private usersPrivate collection and can be set once
    // the ui disables editing after a value exists to match rules and privacy expectations
    var dobString by remember { mutableStateOf<String?>(null) }   // YYYY-MM-DD
    var canSetDob by remember { mutableStateOf(false) }
    var showDobPicker by remember { mutableStateOf(false) }

    // pickedAvatar holds an in memory bitmap selected by the user prior to upload
    // keeping it in memory allows immediate preview without touching disk
    var pickedAvatar by remember { mutableStateOf<Bitmap?>(null) }
    var showChangePassword by remember { mutableStateOf(false) }
    var showChangeEmail by remember { mutableStateOf(false) }

    // confirmation dialogs for maintenance operations are toggled via these booleans
    var showClearNotifications by remember { mutableStateOf(false) }
    var showClearCache by remember { mutableStateOf(false) }

    // destructive operations use dedicated busy flags so the ui can disable repeated taps
    var showDeleteAllPosts by remember { mutableStateOf(false) }
    var deletingAllPosts by remember { mutableStateOf(false) }

    var showDeleteAccount by remember { mutableStateOf(false) }
    var deletingAccount by remember { mutableStateOf(false) }

    // local only preferences come from the viewmodel backed stores
    // these flows are cold and converted to state via stateIn for composition
    val forceDark by vm.forceDark.collectAsState()
    val pushEnabled by vm.pushEnabled.collectAsState()
    val pushLikes by vm.pushLikes.collectAsState()
    val pushFollows by vm.pushFollows.collectAsState()
    val pushComments by vm.pushComments.collectAsState()

    // pendingEnablePush is used when the user toggles push on but must enable OS-level notifications first
    // we apply vm.setPushEnabled(true) only after the app has permission + system notifications enabled
    var pendingEnablePush by remember { mutableStateOf(false) }

    // notification permission handling respects android sdk differences
    // on android 13 and above the app must request runtime post notifications permission
    val needsNotifPermission = remember { Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU }
    var hasNotifPermission by remember {
        // on pre-13 devices permission is granted by default at install time
        mutableStateOf(!needsNotifPermission)
    }
    LaunchedEffect(needsNotifPermission) {
        // on first composition determine current permission so ui reflects reality without requiring user action
        if (needsNotifPermission) {
            hasNotifPermission = ContextCompat.checkSelfPermission(
                ctx,
                Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    // launcher used to request the post notifications permission when needed
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // update state so downstream ui and toggles reflect the result immediately
        hasNotifPermission = granted
        if (!granted) {
            // if user denied permission we show a snackbar and clear pending enable state
            scope.launch {
                snack.showSnackbar("Notifications permission denied")
            }
            pendingEnablePush = false
        }
    }

    // open the os level app notification settings as a fallback when the app cannot toggle notifications
    // some devices and android versions only allow enabling/disabling notifications from system settings
    fun openAppNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.parse("package:${ctx.packageName}"))
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(intent) }
            .onFailure { Log.w("SettingsScreen", "Failed to open notification settings: ${it.message}") }
    }

    // lifecycle observer checks for system changes such as revoking notification permission
    // we also detect the user enabling notifications in system settings and complete pending push enable flow
    val lifecycleOwner = LocalLifecycleOwner.current
    var systemNotificationsEnabled by remember {
        // areNotificationsEnabled() can change outside the app (system settings), so it is refreshed on resume
        mutableStateOf(NotificationManagerCompat.from(ctx).areNotificationsEnabled())
    }
    // appNotificationsEnabled is true only when runtime permission (if needed) and system setting are both enabled
    val appNotificationsEnabled = (!needsNotifPermission || hasNotifPermission) && systemNotificationsEnabled

    // observe lifecycle resume so that permission checks and system notification state are refreshed
    DisposableEffect(lifecycleOwner, needsNotifPermission) {
        val observer = LifecycleEventObserver { _, event ->
            if (event != Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver

            // permission might be toggled from settings so re-check on resume
            if (needsNotifPermission) {
                hasNotifPermission = ContextCompat.checkSelfPermission(
                    ctx,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }

            // system notifications might be enabled/disabled from settings so refresh this flag too
            systemNotificationsEnabled = NotificationManagerCompat.from(ctx).areNotificationsEnabled()

            // complete deferred push toggle if the user enabled OS notifications after we sent them to settings
            val enabledNow = (!needsNotifPermission || hasNotifPermission) && systemNotificationsEnabled
            if (pendingEnablePush && enabledNow) {
                pendingEnablePush = false
                vm.setPushEnabled(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // image picker handles selecting a new avatar image from storage
    // we decode a square thumbnail to keep memory predictable and uploads fast
    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                pickedAvatar = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { decodeSquareThumb(it, 640) }
                }
            }
        }
    }

    // helper functions used by the save and repair flows
    // handle is always stored without '@' and validated in lowercase for predictable uniqueness checks
    val handleRegex = Regex("^[a-z0-9_]{3,20}$")
    fun validHandleLower(s: String) = handleRegex.matches(s)
    fun validEmail(s: String) = Patterns.EMAIL_ADDRESS.matcher(s).matches()

    // format errors consistently so the user sees actionable codes when relevant (e.g., PERMISSION_DENIED)
    fun formatFsError(e: Exception): String {
        return when (e) {
            is FirebaseFirestoreException -> "${e.code.name}: ${e.message ?: e.localizedMessage ?: "Firestore error"}"
            else -> e.message ?: e.localizedMessage ?: e.toString()
        }
    }

    // permission denial detection used to trigger a single token refresh and retry
    // firestore can return PERMISSION_DENIED for transient token expiry or stale auth state
    fun isPermDenied(e: Throwable): Boolean =
        (e as? FirebaseFirestoreException)?.code == Code.PERMISSION_DENIED

    // refresh id token helper used when firestore returns permission denied
    // this can resolve transient token expiry issues without forcing the user to sign in again
    suspend fun awaitFreshIdToken() {
        val u = auth.currentUser ?: return
        runCatching { u.getIdToken(true).await() }
            .onFailure { Log.w("SettingsScreen", "Token refresh failed (non-fatal): ${it.message}") }
    }

    // helper to retry a suspend block once after refreshing the id token if permission was denied
    // design: retry exactly once to avoid infinite loops when rules truly block the operation
    suspend fun <T> retryOnceOnPermDenied(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: Throwable) {
            if (isPermDenied(e)) {
                Log.w("SettingsScreen", "PERMISSION_DENIED -> refreshing token and retrying once...")
                awaitFreshIdToken()
                block()
            } else {
                throw e
            }
        }
    }

    // convert firestore timestamp to yyyy-mm-dd string in local timezone
    // dob is shown in local date form but stored as timestamp for consistency with firestore rules
    fun tsToLocalDateString(ts: Timestamp): String {
        val ld = ts.toDate().toInstant().atZone(ZoneId.systemDefault()).toLocalDate()
        return ld.toString()
    }

    // parse a local date string into a firestore timestamp
    // stored as start of day in local timezone for stable display and comparisons
    fun localDateStringToTimestamp(d: String): Timestamp {
        val ld = LocalDate.parse(d)
        val instant = ld.atStartOfDay(ZoneId.systemDefault()).toInstant()
        return Timestamp(java.util.Date.from(instant))
    }

    // normalize a candidate handle by stripping invalid chars and collapsing runs to underscores
    // used during reserveHandle and manual handle editing to keep handle stable and rules-friendly
    fun slugifyForHandle(input: String): String {
        val base = input.trim().lowercase(Locale.US)
        val cleaned = base.replace(Regex("[^a-z0-9_]+"), "_")
        return cleaned.replace(Regex("_+"), "_").trim('_')
    }

    // handle taken check uses Source.SERVER so uniqueness checks are authoritative
    // returning true means someone already uses the handle (or me, checked separately in handleIsUniqueForMe)
    suspend fun isHandleTaken(h: String): Boolean {
        val q = db.collection("users").whereEqualTo("handle", h).limit(1).get(Source.SERVER).await()
        return !q.isEmpty
    }

    // reserveHandle produces a stable unique handle by trying base, then base+1..999, then a timestamp fallback
    // used when the user creates their profile for the first time and has not set a handle manually
    suspend fun reserveHandle(fromDisplayName: String): String {
        var base = slugifyForHandle(fromDisplayName)
        if (base.isBlank()) base = "user"
        if (base.length < 3) base = (base + "user").take(20)
        base = base.take(20)

        if (!isHandleTaken(base)) return base
        for (i in 1..999) {
            val suffix = i.toString()
            val headLen = kotlin.math.min(20 - suffix.length, base.length)
            val candidate = base.take(headLen) + suffix
            if (!isHandleTaken(candidate)) return candidate
        }
        val fallback = "user" + (Timestamp.now().seconds % 1_000_000).toString()
        return fallback.take(20)
    }

    // handleIsUniqueForMe checks whether a handle is unused OR already belongs to my uid
    // this lets users keep their current handle without triggering "taken" errors during edits
    suspend fun handleIsUniqueForMe(newHandle: String): Boolean {
        val u = uid ?: return false
        val q = db.collection("users").whereEqualTo("handle", newHandle).limit(1).get(Source.SERVER).await()
        if (q.isEmpty) return true
        val other = q.documents.first()
        return other.id == u
    }

    // upload bitmap to storage and return a public download url
    // operation runs synchronously for the caller and may throw on failure
    // path must match other parts of the app so profile photos are consistent everywhere
    suspend fun uploadAvatarAndGetUrl(bmp: Bitmap): String {
        val u = uid ?: error("Not signed in")
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, baos)
        val bytes = baos.toByteArray()

        // must match auth screen path
        val path = "users/$u/profile/avatar.jpg"
        val ref = storage.reference.child(path)
        val meta = StorageMetadata.Builder().setContentType("image/jpeg").build()
        ref.putBytes(bytes, meta).await()
        return ref.downloadUrl.await().toString()
    }

    // repair legacy typed fields to satisfy firestore rules
    // this attempts to detect fields that were stored with wrong types and replace or delete them
    // goal: avoid PERMISSION_DENIED due to strict rules expecting specific field types
    fun legacyFieldRepairsForRules(userSnap: DocumentSnapshot): MutableMap<String, Any> {
        val repairs = mutableMapOf<String, Any>()

        val accent = userSnap.get("accentHex")
        if (accent != null && accent !is String) repairs["accentHex"] = FieldValue.delete()

        val av = userSnap.get("avatarUrl")
        if (av != null && av !is String) repairs["avatarUrl"] = FieldValue.delete()

        val b = userSnap.get("bio")
        if (b != null && b !is String) repairs["bio"] = ""

        val dn = userSnap.get("displayName")
        if (dn != null && dn !is String) repairs["displayName"] = "User"

        val h = userSnap.get("handle")
        if (h != null && h !is String) repairs["handle"] = "user"

        return repairs
    }

    // refresh auth user profile so ui reflects server side changes such as email verification
    // reload() is safe to call and keeps the displayed email aligned with firebase auth state
    suspend fun refreshAuthEmail() {
        val u = auth.currentUser ?: return
        runCatching { u.reload().await() }
            .onFailure { Log.w("SettingsScreen", "user.reload() failed (non-fatal): ${it.message}") }
        email = TextFieldValue(auth.currentUser?.email.orEmpty())
    }

    // load authoritative profile data from the server
    // read both public users and private usersPrivate collections
    // set local ui fields based on server values and set flags used by the ui
    suspend fun refreshFromServer() {
        val u = uid ?: return
        loadingFromServer = true
        lastFirestoreError = null
        try {
            val userRef = db.collection("users").document(u)
            val privRef = db.collection("usersPrivate").document(u)

            // use Source.SERVER for consistency: this makes doc existence checks authoritative
            val userSnap = userRef.get(Source.SERVER).await()
            serverUserDocExists = userSnap.exists()

            if (userSnap.exists()) {
                // prefer server values for display name and profile fields
                displayName = TextFieldValue(userSnap.getString("displayName") ?: displayName.text)

                // normalize handle for display and editing (no '@', lowercase, rules-friendly)
                val rawHandle = userSnap.getString("handle")
                val normalized = rawHandle
                    ?.trim()
                    ?.removePrefix("@")
                    ?.lowercase(Locale.US)
                    ?.let { normalizeHandle(it) ?: it }
                    ?: ""

                handle = TextFieldValue(normalized)
                bio = TextFieldValue(userSnap.getString("bio") ?: "")
                avatarUrl = userSnap.getString("avatarUrl") ?: avatarUrl
                // once a profile exists we treat handle as locked to preserve identity across mentions
                handleLocked = true
            } else {
                // new user: clear fields to encourage first-time setup
                handle = TextFieldValue("")
                handleLocked = false
                bio = TextFieldValue("")
                // auth is authoritative for email display
                email = TextFieldValue(auth.currentUser?.email.orEmpty())
            }

            // private document contains DOB and other sensitive fields
            val privSnap = privRef.get(Source.SERVER).await()
            serverPrivateDocExists = privSnap.exists()

            val dobTs = privSnap.getTimestamp("dob")
            dobString = dobTs?.let { tsToLocalDateString(it) }
            // canSetDob is true only if the field is missing; ui prevents multiple edits
            canSetDob = !privSnap.exists() || dobTs == null
        } catch (e: Exception) {
            // store the last error for display and debugging
            lastFirestoreError = formatFsError(e)
            Log.w("SettingsScreen", "refreshFromServer failed: $lastFirestoreError", e)
            scope.launch { snack.showSnackbar("Firestore load failed: $lastFirestoreError") }
        } finally {
            loadingFromServer = false
        }
    }

    // initial load for authenticated users: reload auth state then load firestore docs
    LaunchedEffect(uid) {
        if (uid != null) {
            refreshAuthEmail()
            refreshFromServer()
        }
    }

    // repairFirestoreProfile updates or creates the public /users/{uid} document in a rules-safe way
    // it also repairs legacy wrong-typed fields to avoid future PERMISSION_DENIED errors
    suspend fun repairFirestoreProfile() {
        val u = uid ?: return

        // display name must never be blank to keep UI stable across feeds and mentions
        val dn = displayName.text.trim().ifBlank { "User" }

        // desired handle is normalized to match app-wide rules (lowercase, underscores, no '@')
        val desiredRaw = handle.text.trim()
            .removePrefix("@")
            .trim()
            .lowercase(Locale.US)

        val desiredNormalized = (normalizeHandle(desiredRaw) ?: desiredRaw).trim()

        try {
            val userRef = db.collection("users").document(u)

            // read from server with retry: some PERMISSION_DENIED are transient due to token refresh timing
            val userSnap = retryOnceOnPermDenied {
                awaitFreshIdToken()
                userRef.get(Source.SERVER).await()
            }

            val existsNow = userSnap.exists()
            serverUserDocExists = existsNow

            if (existsNow) {
                // current handle from server used to decide whether we must run uniqueness checks
                val currentHandle = userSnap.getString("handle")
                    ?.trim()
                    ?.removePrefix("@")
                    ?.trim()
                    ?.lowercase(Locale.US)
                    ?.let { normalizeHandle(it) ?: it }
                    ?: ""

                // updates keep minimal set of fields required by the app and allowed by rules
                val updates = mutableMapOf<String, Any>(
                    "displayName" to dn,
                    "bio" to bio.text.trim()
                )

                // avatarUrl is optional; delete field when cleared to avoid storing empty strings
                if (avatarUrl.isNullOrBlank()) updates["avatarUrl"] = FieldValue.delete()
                else updates["avatarUrl"] = avatarUrl!!

                // merge in repairs for old documents that may have wrong field types
                val repairs = legacyFieldRepairsForRules(userSnap)
                updates.putAll(repairs)

                // handle validation is strict and matches regex + uniqueness constraints
                if (desiredNormalized.isBlank()) throw IllegalArgumentException("Handle cannot be empty.")
                require(validHandleLower(desiredNormalized)) {
                    "Handle must be 3–20 chars (lowercase letters, digits, underscore)."
                }

                // only attempt handle change when needed; avoids unnecessary writes and collisions
                if (desiredNormalized != currentHandle) {
                    require(handleIsUniqueForMe(desiredNormalized)) { "Handle @$desiredNormalized is taken." }
                    updates["handle"] = desiredNormalized
                }

                // update with retry because rules can reject if token is stale
                retryOnceOnPermDenied {
                    awaitFreshIdToken()
                    userRef.update(updates).await()
                }
            } else {
                // create flow: ensure a handle exists (user-supplied or reserved) then create a minimal doc
                val resolvedHandle = run {
                    val candidate = desiredNormalized.ifBlank { reserveHandle(dn) }
                    require(validHandleLower(candidate)) {
                        "Handle must be 3–20 chars (lowercase letters, digits, underscore)."
                    }
                    require(handleIsUniqueForMe(candidate)) { "Handle @$candidate is taken." }
                    candidate
                }

                // public doc: keep fields stable so feeds and notifications can render without extra fetches
                val publicDoc = hashMapOf<String, Any?>(
                    "displayName" to dn,
                    "handle" to resolvedHandle,
                    "bio" to bio.text.trim(),
                    "createdAt" to FieldValue.serverTimestamp(),
                    "accentHex" to null
                )
                if (!avatarUrl.isNullOrBlank()) publicDoc["avatarUrl"] = avatarUrl

                // set with retry for the same token/permission reasons as update()
                retryOnceOnPermDenied {
                    awaitFreshIdToken()
                    userRef.set(publicDoc).await()
                }
            }

            // reload to reflect authoritative server state and update ui flags like doc existence
            refreshFromServer()
            scope.launch {
                snack.showSnackbar(if (existsNow) "Profile updated." else "Profile created in Firestore.")
            }
        } catch (e: Exception) {
            lastFirestoreError = formatFsError(e)
            Log.w("SettingsScreen", "repairFirestoreProfile failed: $lastFirestoreError", e)

            val msg =
                if (e is FirebaseFirestoreException && e.code == Code.PERMISSION_DENIED) {
                    // this message is intentionally specific: most common cause is wrong field type in existing doc
                    "PERMISSION_DENIED saving profile. Check users/{uid} doc for unexpected field types."
                } else {
                    "Save failed: $lastFirestoreError"
                }

            scope.launch { snack.showSnackbar(msg) }
        }
    }

    // saveChanges performs best-effort auth profile update, then persists Firestore profile state
    // auth update failures do not block Firestore profile repair because feeds rely on Firestore fields
    suspend fun saveChanges() {
        if (uid == null || saving) return
        saving = true
        try {
            var newAvatarUrl = avatarUrl

            // upload avatar first so we can use the returned url in both auth profile and firestore doc
            pickedAvatar?.let { bmp ->
                runCatching { newAvatarUrl = uploadAvatarAndGetUrl(bmp) }
                    .onFailure { scope.launch { snack.showSnackbar("Avatar upload failed: ${it.localizedMessage}") } }
            }

            // display name must be non-empty for consistent rendering across the app
            val dn = displayName.text.trim().ifBlank { "User" }

            // best-effort auth profile update: does not crash if auth policy blocks photo updates
            runCatching {
                val req = userProfileChangeRequest {
                    this.displayName = dn
                    photoUri = newAvatarUrl?.toUri()
                }
                auth.currentUser?.updateProfile(req)?.await()
            }.onFailure {
                scope.launch { snack.showSnackbar("Auth profile update failed: ${it.localizedMessage}") }
            }

            // update local ui state to reflect the best-known avatar and clear the pending bitmap
            avatarUrl = newAvatarUrl
            pickedAvatar = null

            // persist the Firestore profile document in a rules-safe way
            repairFirestoreProfile()
        } finally {
            saving = false
        }
    }

    // deleteAllMyPosts removes all memo documents for the user and best-effort deletes associated storage objects
    // - storage deletes are attempted only for paths under users/{uid}/ to avoid deleting shared or malformed paths
    // - firestore deletes are attempted for each document even if storage delete fails
    suspend fun deleteAllMyPosts(targetUid: String): Pair<Int, Int> {
        val q = db.collection("memos")
            .whereEqualTo("userUid", targetUid)

        // try server first for completeness; fall back to default source for resilience offline
        val snap = runCatching { q.get(Source.SERVER).await() }
            .getOrElse { q.get(Source.DEFAULT).await() }

        var deleted = 0
        var failed = 0
        var storageFailed = 0

        for (doc in snap.documents) {
            val memoId = doc.id
            val path = doc.getString("storagePath")
            if (!path.isNullOrBlank() && path.startsWith("users/$targetUid/")) {
                runCatching { storage.reference.child(path).delete().await() }
                    .onFailure {
                        storageFailed++
                        Log.w("SettingsScreen", "deleteAllMyPosts: storage delete failed memo=$memoId path=$path", it)
                    }
            }

            runCatching { doc.reference.delete().await() }
                .onSuccess { deleted++ }
                .onFailure {
                    failed++
                    Log.w("SettingsScreen", "deleteAllMyPosts: firestore delete failed memo=$memoId", it)
                }
        }

        Log.i(
            "SettingsScreen",
            "deleteAllMyPosts done uid=$targetUid deleted=$deleted failed=$failed storageFailed=$storageFailed"
        )
        return deleted to failed
    }

    // setDobOnce writes dob into usersPrivate if missing and prevents later edits
    // this matches privacy expectations and typical app policy for dob correctness
    suspend fun setDobOnce(dob: String) {
        val u = uid ?: return
        try {
            val ts = localDateStringToTimestamp(dob)
            val privRef = db.collection("usersPrivate").document(u)

            // read from server with retry so we do not overwrite a dob that was set on another device
            val snap = retryOnceOnPermDenied {
                awaitFreshIdToken()
                privRef.get(Source.SERVER).await()
            }

            val existing = snap.getTimestamp("dob")
            if (existing != null) {
                // dob already exists: reflect it locally and keep ui locked
                dobString = tsToLocalDateString(existing)
                canSetDob = false
                scope.launch { snack.showSnackbar("DOB is already set and cannot be changed.") }
                return
            }

            // create private doc if missing or update it if doc exists without dob
            if (!snap.exists()) {
                retryOnceOnPermDenied {
                    awaitFreshIdToken()
                    privRef.set(
                        mapOf(
                            "dob" to ts,
                            "createdAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                }
            } else {
                retryOnceOnPermDenied {
                    awaitFreshIdToken()
                    privRef.update(mapOf("dob" to ts)).await()
                }
            }

            refreshFromServer()
            scope.launch { snack.showSnackbar("DOB saved.") }
        } catch (e: Exception) {
            lastFirestoreError = formatFsError(e)
            Log.w("SettingsScreen", "setDobOnce failed: $lastFirestoreError", e)
            scope.launch { snack.showSnackbar("DOB save failed: $lastFirestoreError") }
        }
    }

    // ---------- Email/password flows ----------

    // correct behavior with firebase policy
    // reauth with password
    // verify before update email sends link to new email
    // do not sign out automatically
    // do not set email ui to the new value until the user verifies and we reload
    suspend fun changeEmailFlow(newEmail: String, passwordForReauth: String?) {
        // do not run email change if user is signed out in the middle of the session
        if (uid == null) return

        val cleaned = newEmail.trim()
        if (!validEmail(cleaned)) {
            scope.launch { snack.showSnackbar("Enter a valid email.") }
            return
        }

        val user = auth.currentUser
        if (user == null) {
            scope.launch { snack.showSnackbar("Not signed in.") }
            return
        }

        val currentEmail = user.email?.trim().orEmpty()
        if (currentEmail.isBlank()) {
            scope.launch { snack.showSnackbar("This account has no email address linked.") }
            return
        }

        if (cleaned.equals(currentEmail, ignoreCase = true)) {
            scope.launch { snack.showSnackbar("That’s already your current email.") }
            return
        }

        // only password provider accounts can reauth with password
        // oauth-only accounts should change email by re-signing in with the same provider then linking email/password
        val hasPasswordProvider = user.providerData.any { it.providerId == EmailAuthProvider.PROVIDER_ID }
        if (!hasPasswordProvider) {
            scope.launch {
                snack.showSnackbar(
                    "This account uses a non-password sign-in. Sign out → sign in again with the same provider → then retry changing email."
                )
            }
            return
        }

        val pw = passwordForReauth?.trim().orEmpty()
        if (pw.isBlank()) {
            scope.launch { snack.showSnackbar("Please enter your current password to change email.") }
            return
        }

        try {
            // 1) Reauth (required for sensitive changes)
            val cred = EmailAuthProvider.getCredential(currentEmail, pw)
            Log.d("SettingsScreen", "changeEmailFlow: reauth starting for $currentEmail")
            user.reauthenticate(cred).await()
            Log.d("SettingsScreen", "changeEmailFlow: reauth OK")

            // 2) Send verification link to NEW email (policy requires this)
            Log.d("SettingsScreen", "changeEmailFlow: verifyBeforeUpdateEmail -> $cleaned")
            user.verifyBeforeUpdateEmail(cleaned).await()
            Log.d("SettingsScreen", "changeEmailFlow: verification email sent to $cleaned")

            // Track "pending" until user clicks the link and we reload()
            pendingEmail = cleaned

            scope.launch {
                snack.showSnackbar("Verification sent to $cleaned. Open it to finish the change, then tap “I verified it”.")
            }
        } catch (e: FirebaseAuthUserCollisionException) {
            Log.e("SettingsScreen", "verifyBeforeUpdateEmail collision: ${e.errorCode}", e)
            scope.launch { snack.showSnackbar("That email is already in use.") }
        } catch (e: FirebaseAuthRecentLoginRequiredException) {
            Log.e("SettingsScreen", "verifyBeforeUpdateEmail requires recent login", e)
            scope.launch { snack.showSnackbar("Please sign in again, then retry changing your email.") }
        } catch (e: FirebaseAuthException) {
            Log.e("SettingsScreen", "verifyBeforeUpdateEmail failed: code=${e.errorCode}", e)
            val msg = when (e.errorCode) {
                "ERROR_WRONG_PASSWORD", "ERROR_INVALID_CREDENTIAL" -> "Wrong password."
                "ERROR_INVALID_EMAIL" -> "That email address is invalid."
                "ERROR_EMAIL_ALREADY_IN_USE" -> "That email is already in use."
                "ERROR_TOO_MANY_REQUESTS" -> "Too many attempts. Try again later."
                "ERROR_REQUIRES_RECENT_LOGIN" -> "Please sign in again, then retry."
                "ERROR_OPERATION_NOT_ALLOWED" -> "Email change blocked by project policy. (Your policy may require verifying the new email; this flow already does that.)"
                else -> "Email change failed: ${e.errorCode}"
            }
            scope.launch { snack.showSnackbar(msg) }
        } catch (e: Exception) {
            Log.e("SettingsScreen", "verifyBeforeUpdateEmail failed (unknown)", e)
            scope.launch { snack.showSnackbar("Email change failed: ${e.localizedMessage ?: "Unknown error"}") }
        }
    }

    // changePasswordFlow requires email/password provider and reauth, then updates to new password
    // PasswordPolicy is enforced client-side to reduce server roundtrips and keep UX clear
    suspend fun changePasswordFlow(currentPassword: String, newPassword: String) {
        val user = auth.currentUser ?: return
        if (user.email.isNullOrBlank()) {
            scope.launch { snack.showSnackbar("This account has no email/password sign-in.") }
            return
        }
        if (!PasswordPolicy.isValid(newPassword)) {
            scope.launch { snack.showSnackbar(PasswordPolicy.requirementText()) }
            return
        }
        try {
            val cred = EmailAuthProvider.getCredential(user.email!!, currentPassword)
            user.reauthenticate(cred).await()
            user.updatePassword(newPassword).await()
            scope.launch { snack.showSnackbar("Password updated.") }
        } catch (e: Exception) {
            Log.e("SettingsScreen", "changePassword failed", e)
            scope.launch { snack.showSnackbar("Password change failed: ${e.localizedMessage}") }
        }
    }

    // signOut clears firebase auth state and returns to previous screen
    // note: local-only preferences remain (dark mode, push toggles), matching typical app behavior
    fun signOut() {
        auth.signOut()
        scope.launch { snack.showSnackbar("Signed out.") }
        onBack()
    }

    // UI
    // header background keeps a subtle elevation feel and matches the app glass-like gradient style
    val headerBg = Brush.verticalGradient(
        listOf(
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
            MaterialTheme.colorScheme.surface
        )
    )

    Scaffold(
        topBar = {
            // top bar is shared component for consistent navigation across screens
            VoiceTopAppBar(title = "Settings", onBack = onBack)
        },
        // snackbar host is hoisted to scaffold so all child actions can display feedback
        snackbarHost = { SnackbarHost(snack) }
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                // include scaffold padding so content sits below the top bar and respects system bars
                .padding(pad)
                // scroll container: settings is a long page and must work on small screens
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // profile card hosts avatar, display name, handle, and save/remove avatar actions
            ProfileCard(
                headerBg = headerBg,
                pickedAvatar = pickedAvatar,
                avatarUrl = avatarUrl,
                displayName = displayName,
                onDisplayNameChange = { displayName = it },
                handle = handle,
                onHandleChange = {
                    // normalize handle live while preserving cursor position as best as possible
                    val raw = it.text.trim().removePrefix("@").trim().lowercase(Locale.US)
                    val norm = normalizeHandle(raw) ?: raw
                    val sel = it.selection
                    val newPos = min(sel.end, norm.length)
                    handle = TextFieldValue(norm, selection = TextRange(newPos))
                },
                // allow editing only when signed in and not currently loading or saving
                handleEnabled = uid != null && !loadingFromServer && !saving,
                handleSupportingText = if (serverUserDocExists == true)
                    "Lowercase only. Must be unique (3–20)."
                else
                    "Lowercase only. Set this once when creating your Firestore profile.",
                onPickAvatar = { pickLauncher.launch("image/*") },
                canRemoveAvatar = !avatarUrl.isNullOrBlank() || pickedAvatar != null,
                onRemoveAvatar = {
                    // clear local avatar state but do not persist until the user saves
                    pickedAvatar = null
                    avatarUrl = null
                    scope.launch { snack.showSnackbar("Avatar cleared. Save to apply.") }
                }
            )

            // Bio
            // stored in Firestore public user doc and is safe to display on profile and in mentions
            Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 1.dp) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Bio", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = bio,
                        onValueChange = { bio = it },
                        minLines = 3,
                        label = { Text("Tell people about you") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Account
            // email is displayed read-only here and changed via dedicated dialog + verify-before-update flow
            Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 1.dp) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Account", style = MaterialTheme.typography.titleMedium)

                    OutlinedTextField(
                        value = email,
                        onValueChange = { /* read-only display; changes happen via dialog */ },
                        readOnly = true,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Email") },
                        trailingIcon = {
                            // change opens the reauth+verify dialog; reset sends a reset link to current email
                            Row {
                                TextButton(onClick = { showChangeEmail = true }) { Text("Change") }
                                Spacer(Modifier.width(4.dp))
                                TextButton(onClick = {
                                    scope.launch {
                                        val e = email.text.trim()
                                        if (e.isBlank()) snack.showSnackbar("No email on this account.")
                                        else {
                                            runCatching { Firebase.auth.sendPasswordResetEmail(e).await() }
                                                .onSuccess { snack.showSnackbar("Password reset email sent.") }
                                                .onFailure { snack.showSnackbar("Reset failed: ${it.localizedMessage}") }
                                        }
                                    }
                                }) { Text("Reset") }
                            }
                        },
                        supportingText = {
                            // show explicit pending state so user understands why the email hasn't changed yet
                            if (pendingEmail != null) {
                                Text("Pending: verify ${pendingEmail!!} from your inbox, then tap “I verified it”.")
                            }
                        }
                    )

                    // "I verified it" triggers a reload() so auth state can reflect the new email
                    // we do not assume the link was clicked; we check the actual auth email after reload
                    if (pendingEmail != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Verification sent to ${pendingEmail!!}",
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            TextButton(onClick = {
                                scope.launch {
                                    val before = auth.currentUser?.email.orEmpty()
                                    refreshAuthEmail()
                                    val after = auth.currentUser?.email.orEmpty()

                                    if (after.isNotBlank() && pendingEmail!!.equals(after, ignoreCase = true)) {
                                        pendingEmail = null
                                        snack.showSnackbar("Email updated to $after.")
                                    } else {
                                        // still not updated; user likely hasn't clicked link yet
                                        snack.showSnackbar(
                                            if (before == after) "Not updated yet. Open the verification link in ${pendingEmail!!}."
                                            else "Email refreshed: $after"
                                        )
                                    }
                                }
                            }) { Text("I verified it") }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // DOB is stored in usersPrivate and is intentionally read-only after being set once
                    OutlinedTextField(
                        value = dobString ?: "Not set",
                        onValueChange = { },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Date of birth") },
                        readOnly = true,
                        supportingText = {
                            Text(
                                if (dobString == null)
                                    "DOB is stored privately in Firestore (usersPrivate). Set it once."
                                else
                                    "DOB is stored privately and cannot be changed."
                            )
                        },
                        trailingIcon = {
                            // show set button only when dob is missing and rules allow setting
                            if (dobString == null && canSetDob) {
                                TextButton(onClick = { showDobPicker = true }) { Text("Set") }
                            }
                        }
                    )

                    // password change is handled via dialog so we can collect current password for reauth
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Password", style = MaterialTheme.typography.bodyLarge)
                        TextButton(onClick = { showChangePassword = true }) { Text("Change password") }
                    }
                }
            }

            // PreferencesCard holds local UI preferences and navigation to other preference screens
            PreferencesCard(
                forceDark = forceDark,
                onForceDarkChange = { enabled -> vm.setForceDark(enabled) },
                onOpenNotifications = onOpenNotifications,
                onOpenBlockedUsers = onOpenBlockedUsers
            )

            // NotificationsCard handles OS-level notification gates and in-app push preferences
            // the OS gate is separate from pushEnabled: pushEnabled is only meaningful when appNotificationsEnabled is true
            NotificationsCard(
                appNotificationsEnabled = appNotificationsEnabled,
                onAppNotificationsToggle = { wantsOn ->
                    when {
                        // request runtime permission first on android 13+ before pushing user to settings
                        wantsOn && needsNotifPermission && !hasNotifPermission -> {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }

                        // system notifications are off; must open system settings
                        wantsOn && !systemNotificationsEnabled -> {
                            openAppNotificationSettings()
                        }

                        // disabling notifications cannot be reliably done in-app; send to settings
                        !wantsOn -> {
                            // cannot reliably disable from inside the app take user to os settings
                            openAppNotificationSettings()
                        }

                        else -> Unit
                    }
                },
                pushEnabled = pushEnabled,
                onPushEnabledToggle = { wantsOn ->
                    if (!wantsOn) {
                        // immediate disable in local preferences
                        pendingEnablePush = false
                        vm.setPushEnabled(false)
                        return@NotificationsCard
                    }

                    if (appNotificationsEnabled) {
                        // OS is ready, enable in-app push immediately
                        vm.setPushEnabled(true)
                        return@NotificationsCard
                    }

                    // user wants push notifications, but OS-level notifications aren't enabled yet
                    // defer enabling push until we detect OS notifications are enabled (on resume)
                    pendingEnablePush = true
                    when {
                        needsNotifPermission && !hasNotifPermission -> {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }

                        else -> {
                            openAppNotificationSettings()
                        }
                    }
                    scope.launch {
                        snack.showSnackbar("Enable app notifications to receive push notifications")
                    }
                },
                pushLikes = pushLikes,
                onPushLikesChange = { enabled -> vm.setPushLikes(enabled) },
                pushComments = pushComments,
                onPushCommentsChange = { enabled -> vm.setPushComments(enabled) },
                pushFollows = pushFollows,
                onPushFollowsChange = { enabled -> vm.setPushFollows(enabled) }
            )

            // MaintenanceCard groups destructive or advanced actions behind confirmations
            // each action is gated by enabled flags to avoid overlapping destructive operations
            MaintenanceCard(
                enabled = uid != null && !saving,
                onClearNotifications = { showClearNotifications = true },
                onClearCache = { showClearCache = true },
                canDeleteAllPosts = uid != null && !saving && !deletingAllPosts && !deletingAccount,
                deletingAllPosts = deletingAllPosts,
                onDeleteAllPosts = { showDeleteAllPosts = true },
                canDeleteAccount = uid != null && !saving && !deletingAllPosts && !deletingAccount,
                deletingAccount = deletingAccount,
                onDeleteAccount = { showDeleteAccount = true }
            )

            // Actions
            // save changes triggers avatar upload, auth profile update, then firestore profile repair
            // sign out clears auth and returns to previous screen
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    modifier = Modifier.weight(1f).height(48.dp),
                    enabled = uid != null && !loadingFromServer && !saving,
                    onClick = { scope.launch { saveChanges() } }
                ) { Text(if (saving) "Saving..." else "Save changes") }

                OutlinedButton(
                    modifier = Modifier.weight(1f).height(48.dp),
                    enabled = uid != null && !saving,
                    onClick = { signOut() }
                ) { Text("Sign out") }
            }

                        /*
                         bottom spacer notes
                         - compute a little extra bottom padding so the save changes and sign out
                             buttons can be fully scrolled into view on smaller devices and when
                             system navigation bars are present
                         - include the system navigation bar inset to avoid cutting off content
                         - add a modest fixed lift so the buttons are comfortably above gesture
                             nav areas on devices without a visible nav bar
                        */
                        // add extra bottom spacing so the bottom action buttons can be fully scrolled
                        // into view on small devices; choose a conservative fixed lift for simplicity
                        Spacer(Modifier.height(120.dp))
        }
    }

    // DOB picker (one-time)
    // implemented with platform DatePickerDialog to keep consistent behavior across android versions
    if (showDobPicker) {
        DisposableEffect(Unit) {
            // default to 18 years ago as a sane starting point for many users
            val cal = Calendar.getInstance().apply { add(Calendar.YEAR, -18) }
            val dp = DatePickerDialog(
                ctx,
                { _, y, m, d ->
                    val dob = String.format("%04d-%02d-%02d", y, m + 1, d)
                    // close dialog immediately then attempt to save dob once
                    showDobPicker = false
                    scope.launch { setDobOnce(dob) }
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH)
            )
            // cancel should simply close the picker without writing anything
            dp.setOnCancelListener { showDobPicker = false }
            dp.show()
            // ensure dismissal is safe on dispose to prevent window leaks
            onDispose { runCatching { dp.dismiss() } }
        }
    }

    // Dialogs
    // change email and password are separated into dialogs to reduce clutter and collect required fields (e.g., current password)
    if (showChangeEmail) {
        ChangeEmailDialog(
            currentEmail = email.text,
            onDismiss = { showChangeEmail = false },
            onConfirm = { newEmail, password ->
                showChangeEmail = false
                scope.launch { changeEmailFlow(newEmail, password) }
            }
        )
    }

    if (showChangePassword) {
        ChangePasswordDialog(
            onDismiss = { showChangePassword = false },
            onConfirm = { current, newPass ->
                showChangePassword = false
                scope.launch { changePasswordFlow(current, newPass) }
            }
        )
    }

    // clear notifications dialog delegates to viewmodel so storage/implementation detail stays out of ui
    ClearNotificationsDialog(
        open = showClearNotifications,
        onDismiss = { showClearNotifications = false },
        onConfirmClear = {
            showClearNotifications = false
            scope.launch {
                runCatching { vm.clearAllNotifications(uid) }
                    .onSuccess { snack.showSnackbar("Notifications cleared") }
                    .onFailure { e ->
                        Log.w("SettingsScreen", "clear notifications failed: ${e.message}")
                        snack.showSnackbar("Failed to clear notifications")
                    }
            }
        }
    )

    // clear cache dialog runs io work on background dispatcher then returns result to main thread for snackbar
    ClearCacheDialog(
        open = showClearCache,
        onDismiss = { showClearCache = false },
        onConfirmClear = {
            showClearCache = false
            scope.launch(Dispatchers.IO) {
                val ok = runCatching { clearAppCache(ctx) }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    snack.showSnackbar(if (ok) "Cache cleared" else "Failed to clear cache")
                }
            }
        }
    )

    // delete all posts dialog performs best-effort deletion across firestore and storage
    // long-running operation uses deletingAllPosts flag to disable repeated confirmation taps
    DeleteAllPostsDialog(
        open = showDeleteAllPosts,
        deleting = deletingAllPosts,
        onDismiss = { showDeleteAllPosts = false },
        onConfirmDelete = {
            val myUid = uid
            if (myUid.isNullOrBlank()) {
                showDeleteAllPosts = false
                return@DeleteAllPostsDialog
            }

            deletingAllPosts = true
            scope.launch {
                try {
                    val (deleted, failed) = deleteAllMyPosts(myUid)
                    val msg = when {
                        failed > 0 -> "Deleted $deleted posts ($failed failed)"
                        else -> "Deleted $deleted posts"
                    }
                    snack.showSnackbar(msg)
                    showDeleteAllPosts = false
                } catch (e: Exception) {
                    Log.e("SettingsScreen", "delete all posts failed", e)
                    snack.showSnackbar("Delete failed: ${e.localizedMessage ?: "Unknown error"}")
                } finally {
                    deletingAllPosts = false
                }
            }
        }
    )

    // delete account dialog attempts best-effort firestore cleanup then deletes the auth user
    // firestore cleanup failures do not block auth deletion because auth is the source of account existence
    DeleteAccountDialog(
        open = showDeleteAccount,
        deleting = deletingAccount,
        onDismiss = { showDeleteAccount = false },
        onConfirmDelete = {
            val myUid = uid
            if (myUid.isNullOrBlank()) {
                showDeleteAccount = false
                return@DeleteAccountDialog
            }
            deletingAccount = true
            scope.launch {
                try {
                    // Best-effort Firestore cleanup (won't affect deletion of Auth user)
                    runCatching { db.collection("users").document(myUid).delete().await() }
                    runCatching { db.collection("usersPrivate").document(myUid).delete().await() }

                    val user = auth.currentUser
                    if (user == null) {
                        snack.showSnackbar("Signed out")
                        showDeleteAccount = false
                        onBack()
                        return@launch
                    }

                    // delete requires recent login; caller handles that error explicitly
                    user.delete().await()
                    auth.signOut()
                    snack.showSnackbar("Account deleted")
                    showDeleteAccount = false
                    onBack()
                } catch (e: FirebaseAuthRecentLoginRequiredException) {
                    Log.w("SettingsScreen", "delete account requires recent login")
                    snack.showSnackbar("Please sign in again, then delete your account")
                } catch (e: FirebaseAuthException) {
                    Log.e("SettingsScreen", "delete account failed", e)
                    snack.showSnackbar("Delete failed: ${e.localizedMessage ?: e.errorCode}")
                } catch (e: Exception) {
                    Log.e("SettingsScreen", "delete account failed", e)
                    snack.showSnackbar("Delete failed: ${e.localizedMessage ?: "Unknown error"}")
                } finally {
                    deletingAccount = false
                }
            }
        }
    )
}