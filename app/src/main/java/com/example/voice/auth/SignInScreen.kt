package com.example.voice.auth

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AlternateEmail
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

// sign in form and related client side behavior
// side effects interact with firebase directly to preserve legacy behavior
@Composable
fun SignInScreen(
    onSignedIn: () -> Unit,
    onCreateAccount: () -> Unit,
    onContinueGuest: (() -> Unit)? = null
) {
    // lifecycle owner provides a coroutine scope tied to the screen lifecycle
    // focus manager is used to clear focus when submitting to dismiss the keyboard
    val lifecycleOwner = LocalLifecycleOwner.current
    val focus = LocalFocusManager.current

    // form fields are stored in compose state so ui updates as the user types
    // showpass controls the password visibility toggle for usability on small screens
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPass by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    // firebase sign in performs the auth call and returns or throws
    // the caller controls ui state so errors and loading are consistent across devices
    suspend fun doFirebaseSignIn() {
        Firebase.auth.signInWithEmailAndPassword(email.trim(), password).await()
    }

    // do sign in runs validation then performs network work inside a lifecycle coroutine
    // busy prevents double submits which can happen more often on larger screens with faster interaction
    fun doSignIn() = lifecycleOwner.lifecycleScope.launch {
        if (email.isBlank() || password.isBlank()) {
            error = "Enter your email and password."
            return@launch
        }

        busy = true
        error = null

        runCatching { doFirebaseSignIn() }
            .onSuccess { onSignedIn() }
            .onFailure { error = friendly(it.message) }

        busy = false
    }

    // scroll container ensures the form remains usable on small screens and when the keyboard is visible
    // spacing by arrangement spacedby keeps consistent vertical rhythm across different device heights
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // header provides a stable entry point for the screen on all sizes
        // short subtitle reduces cognitive load for users moving quickly through auth flows
        AuthHeader("Welcome back", "Sign in to continue.")

        // email field uses the shared auth field component to keep styling consistent
        // ime action next moves focus forward which reduces friction on compact devices
        AuthField(
            value = email,
            onValueChange = { email = it },
            label = "Email",
            leadingIcon = { Icon(Icons.Filled.AlternateEmail, null) },
            imeAction = ImeAction.Next
        )

        // password field includes a visibility toggle to reduce typing errors
        // ime done triggers submit and clears focus to dismiss the keyboard on smaller screens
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
            imeAction = ImeAction.Done,
            onImeDone = { focus.clearFocus(); doSignIn() }
        )

        // error message uses animated visibility so layout changes feel smooth on all devices
        // assist chip keeps the message compact so it does not dominate on small screens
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

        // primary action button triggers sign in and reflects busy state
        // full width layout is handled by the shared red button component
        RedButton("Sign in", busy) { doSignIn() }

        // secondary actions row provides reset and signup navigation
        // arrangement space between keeps both actions reachable across different widths
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            // password reset uses the typed email so the user does not need another screen
            // disabled while busy to avoid overlapping requests which can happen on slow networks
            TextButton(
                onClick = {
                    lifecycleOwner.lifecycleScope.launch {
                        if (email.isBlank()) {
                            error = "Enter your email to receive a reset link."
                            return@launch
                        }
                        busy = true
                        error = null
                        runCatching { Firebase.auth.sendPasswordResetEmail(email.trim()).await() }
                            .onSuccess { error = "Reset email sent (check your inbox)." }
                            .onFailure { error = friendly(it.message) }
                        busy = false
                    }
                },
                enabled = !busy
            ) { Text("Forgot password") }

            // create account link allows switching to the signup flow
            // disabled while busy to reduce accidental navigation during network calls
            TextButton(onClick = onCreateAccount, enabled = !busy) { Text("Create an account") }
        }

        // guest mode removed: the app intentionally does not surface an anonymous
        // continue-as-guest action from the sign in screen to encourage full
        // authentication flows. the onContinueGuest parameter is preserved to
        // avoid breaking callers but the ui control is no longer shown.
    }
}