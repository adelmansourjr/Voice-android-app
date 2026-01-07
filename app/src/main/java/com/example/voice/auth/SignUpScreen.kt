package com.example.voice.auth

import android.app.DatePickerDialog
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.example.voice.util.PasswordPolicy
import com.google.firebase.Timestamp
import com.google.firebase.auth.ktx.auth
import com.google.firebase.auth.userProfileChangeRequest
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.Locale

// sign up form and supporting ui
// validation and firestore writes follow the same rules as before
// this file focuses on structure and separation of concerns
@Composable
fun SignUpScreen(
    onSignedUp: () -> Unit,
    onBackToSignIn: () -> Unit
) {
    // lifecycle owner provides a coroutine scope tied to the screen lifecycle
    // focus manager supports clearing focus on ime done to dismiss the keyboard
    // context is used for date picker dialogs and content resolver access
    val lifecycleOwner = LocalLifecycleOwner.current
    val focus = LocalFocusManager.current
    val ctx = LocalContext.current

    // primary form fields stored in compose state so ui updates as the user types
    var name by remember { mutableStateOf("") }
    var handle by remember { mutableStateOf("") }
    var bio by remember { mutableStateOf("") }
    val bioMax = 160

    // auth fields and supporting ui flags for date picker and password visibility
    var email by remember { mutableStateOf("") }
    var dob by remember { mutableStateOf("") }
    var showDatePicker by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    // optional avatar uri for a profile photo selected from the system picker
    var photoUri by remember { mutableStateOf<Uri?>(null) }

    // content picker uses getcontent so it works across gallery providers and document sources
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) photoUri = uri
    }

    // decode image preview off the main thread to avoid ui freeze
    // produce state runs a coroutine keyed by photouri and updates the bitmap when selection changes
    val previewBitmap by produceState<ImageBitmap?>(initialValue = null, photoUri) {
        value = null
        val u = photoUri ?: return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                ctx.contentResolver.openInputStream(u)?.use { ins ->
                    BitmapFactory.decodeStream(ins)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }

    // strict date parsing uses localdate to avoid locale dependent parsing issues
    // timestamp is stored as start of day in the system timezone to satisfy firestore timestamp needs
    fun parseDobToTimestampStrict(dobStr: String): Timestamp {
        val ld = LocalDate.parse(dobStr)
        val instant = ld.atStartOfDay(ZoneId.systemDefault()).toInstant()
        return Timestamp(java.util.Date.from(instant))
    }

    // firebase sign up orchestrates validation normalization and firestore writes
    // handle is normalized to lowercase and stored without leading at to match server rules
    // bio is merged into the existing user document created by authrepo sign up
    suspend fun doFirebaseSignUp() {
        fun validHandleLower(s: String) = s.matches(Regex("^[a-z0-9_]{3,20}$"))

        // normalize username input to lowercase to match auth repo and firestore rules
        val desiredHandle = handle
            .trim()
            .removePrefix("@")
            .trim()
            .lowercase(Locale.US)

        if (desiredHandle.isBlank()) {
            throw IllegalArgumentException("Username is required.")
        }
        if (!validHandleLower(desiredHandle)) {
            throw IllegalArgumentException("Username must be 3–20 chars (lowercase letters, digits, underscore).")
        }

        // date of birth is validated and passed to authrepo for server side persistence
        val dobTs = parseDobToTimestampStrict(dob.trim())
        AuthRepo.signUp(email.trim(), password, name.trim(), desiredHandle, dobTs)

        // save bio safely merge avoids overwriting other fields written during sign up
        val uid = Firebase.auth.currentUser?.uid
        if (uid != null) {
            val bioClean = sanitizeBio(bio, bioMax)
            Firebase.firestore
                .collection("users")
                .document(uid)
                .set(mapOf("bio" to bioClean), SetOptions.merge())
                .await()
        }
    }

    // do sign up performs fast client side validation then runs firebase calls in a lifecycle coroutine
    // busy flag disables repeated submits and gives predictable behavior on slow networks
    fun doSignUp() = lifecycleOwner.lifecycleScope.launch {
        if (
            name.isBlank() ||
            handle.isBlank() ||
            email.isBlank() ||
            !PasswordPolicy.isValid(password) ||
            password != confirm
        ) {
            error = "Fill all fields; passwords must match and ${PasswordPolicy.requirementText()}"
            return@launch
        }
        if (dob.isBlank()) {
            error = "Please enter your date of birth."
            return@launch
        }

        // strict date parsing ensures dob format is consistent with ui hint and server storage format
        val ld = try {
            LocalDate.parse(dob.trim())
        } catch (_: Exception) {
            error = "Enter a valid date of birth (YYYY-MM-DD)."
            return@launch
        }

        // age check is performed on device for immediate feedback
        // server side enforcement should still exist in rules and backend validation
        val age = java.time.Period.between(ld, LocalDate.now()).years
        if (age < 18) {
            error = "You must be 18 or older to create an account."
            return@launch
        }

        busy = true
        error = null

        // account creation includes authrepo sign up and firestore bio merge
        val create = runCatching { doFirebaseSignUp() }
        if (create.isFailure) {
            busy = false
            error = friendly(create.exceptionOrNull()?.message)
            return@launch
        }

        // avatar upload is optional and runs after account creation
        // this avoids failing the whole sign up when the user skips photo selection
        val update = runCatching {
            val u = photoUri
            if (u != null) {
                val url = uploadCompressedAvatar(ctx, u)
                AuthRepo.setAvatarUrl(url)

                val req = userProfileChangeRequest { photoUri = Uri.parse(url) }
                Firebase.auth.currentUser?.updateProfile(req)?.await()
            }
        }
        if (update.isFailure) {
            error = friendly(update.exceptionOrNull()?.message)
        }

        busy = false
        onSignedUp()
    }

    // outer column uses vertical scroll so the form is usable on small screens and with the keyboard visible
    // spacing by arrangement spacedby maintains consistent rhythm across device sizes
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // header row provides a back action and a title
        // this stays compact for small devices while keeping a clear hierarchy
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBackToSignIn) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
            }
            Spacer(Modifier.width(8.dp))
            AuthTitle("Create account")
        }

        // subtitle gives context and reduces user uncertainty during onboarding
        Text("Join VOICE and start sharing memos.", color = MaterialTheme.colorScheme.onSurfaceVariant)

        // avatar preview area centered to create a clear first step without crowding the form
        // circular surface and border provide a recognizable profile photo affordance on all screens
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f),
                tonalElevation = 2.dp,
                modifier = Modifier
                    .size(96.dp)
                    .shadow(10.dp, CircleShape, clip = false)
                    .clip(CircleShape)
                    .border(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f), CircleShape)
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    // image shows a cropped preview when selected and falls back to a camera icon otherwise
                    // content scale crop ensures the avatar fills the circle without stretching
                    if (previewBitmap != null) {
                        Image(
                            bitmap = previewBitmap!!,
                            contentDescription = "Profile photo",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Icon(Icons.Filled.CameraAlt, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        // photo picker button stays centered and uses a rounded shape for a friendly tap target
        OutlinedButton(
            onClick = { imagePicker.launch("image/*") },
            modifier = Modifier.align(Alignment.CenterHorizontally),
            shape = RoundedCornerShape(14.dp)
        ) { Text(if (photoUri == null) "Add profile photo" else "Change photo") }

        // display name field uses the shared auth field component for consistent styling
        // ime action next moves focus through the form efficiently on all devices
        AuthField(
            value = name,
            onValueChange = { name = it },
            label = "Display name",
            leadingIcon = { Icon(Icons.Filled.Person, null) },
            imeAction = ImeAction.Next
        )

        // username field uses a plain at marker to reinforce handle format
        // normalization and validation occurs again in signup before any server write
        AuthField(
            value = handle,
            onValueChange = { handle = it },
            label = "Username",
            leadingIcon = { Text("@") },
            imeAction = ImeAction.Next
        )

        // helper text reduces validation errors especially on smaller screens where users type quickly
        Text(
            "Lowercase letters, numbers, underscore (3–20).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // bio field uses a dedicated component to enforce max length and keep layout consistent
        AuthBioField(
            value = bio,
            onValueChange = { bio = it },
            label = "Bio",
            maxLen = bioMax
        )

        // bio guidance row uses space between so it stays readable on different widths
        // right aligned counter provides immediate feedback without needing separate dialogs
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                "A short intro people will see on your profile.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "${bio.length.coerceAtMost(bioMax)}/$bioMax",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // date of birth field stays single line to prevent height jumps on compact screens
        // trailing pick button opens a platform date picker for faster input than manual typing
        OutlinedTextField(
            value = dob,
            onValueChange = { dob = it },
            label = { Text("Date of birth (YYYY-MM-DD)") },
            leadingIcon = { Text("🎂") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = ImeAction.Next),
            trailingIcon = { TextButton(onClick = { showDatePicker = true }) { Text("Pick") } }
        )

        // age requirement row provides a clear policy statement and a permanence warning
        // short text keeps this readable on small screens without truncation
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("18+ required", style = MaterialTheme.typography.bodySmall)
            Text("This date of birth cannot be changed later.", style = MaterialTheme.typography.bodySmall)
        }

        // date picker is shown only when requested to avoid work during normal recompositions
        // initial date is set to 18 years ago to reduce scrolling for the most common eligible case
        if (showDatePicker) {
            LaunchedEffect(showDatePicker) {
                val cal = Calendar.getInstance()
                cal.add(Calendar.YEAR, -18)
                val dp = DatePickerDialog(
                    ctx,
                    { _, y, m, d ->
                        dob = String.format("%04d-%02d-%02d", y, m + 1, d)
                        showDatePicker = false
                    },
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH),
                    cal.get(Calendar.DAY_OF_MONTH)
                )
                dp.setOnCancelListener { showDatePicker = false }
                dp.show()
            }
        }

        // email field uses consistent auth field styling and moves focus forward with ime next
        AuthField(
            value = email,
            onValueChange = { email = it },
            label = "Email",
            leadingIcon = { Icon(Icons.Filled.AlternateEmail, null) },
            imeAction = ImeAction.Next
        )

        // password field provides a visibility toggle without changing the underlying value
        // visual transformation switches between masked and clear text based on the toggle
        AuthField(
            value = password,
            onValueChange = { password = it },
            label = "Password",
            leadingIcon = { Icon(Icons.Filled.Key, null) },
            trailingIcon = {
                IconButton(onClick = { showPass = !showPass }) {
                    Icon(
                        imageVector = if (showPass) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = null
                    )
                }
            },
            visual = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
            imeAction = ImeAction.Next
        )

        // confirm password uses ime done to submit which improves usability on small screens
        // focus clear reduces accidental reopens of the keyboard after submission
        AuthField(
            value = confirm,
            onValueChange = { confirm = it },
            label = "Confirm password",
            leadingIcon = { Icon(Icons.Filled.Key, null) },
            trailingIcon = {
                IconButton(onClick = { showConfirm = !showConfirm }) {
                    Icon(
                        imageVector = if (showConfirm) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = null
                    )
                }
            },
            visual = if (showConfirm) VisualTransformation.None else PasswordVisualTransformation(),
            imeAction = ImeAction.Done,
            onImeDone = { focus.clearFocus(); doSignUp() }
        )

        // error surface uses animated visibility so layout changes feel smooth across device sizes
        // assist chip makes the message visually distinct while remaining compact
        AnimatedVisibility(visible = error != null) {
            AssistChip(
                onClick = {},
                label = { Text(error ?: "") },
                colors = AssistChipDefaults.assistChipColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    labelColor = MaterialTheme.colorScheme.onErrorContainer
                )
            )
        }

        // primary action button triggers signup and reflects busy state
        // keeping it at the end works well with scrolling on small screens
        RedButton("Sign up", busy) { doSignUp() }
    }
}