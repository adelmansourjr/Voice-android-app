package com.example.voice.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase

// entry point for auth ui
// this composable observes firebase auth state and chooses which ui to render
// when there is no signed in user the composable renders a consistent glassy auth layout
// when a user is present the composable renders the onauthenticated content
// keeping this gate simple reduces duplication and centralizes the sign in entry
@Composable
fun AuthGate(
    modifier: Modifier = Modifier,
    onAuthenticated: @Composable () -> Unit,
    enableGuest: Boolean = true,
    forceDark: Boolean = false
) {
    val auth = Firebase.auth
    var user by remember { mutableStateOf(auth.currentUser) }

    DisposableEffect(Unit) {
        val listener = com.google.firebase.auth.FirebaseAuth.AuthStateListener { fa ->
            user = fa.currentUser
        }
        auth.addAuthStateListener(listener)
        onDispose { auth.removeAuthStateListener(listener) }
    }

    // voice branding color used for the auth entry
    val voiceRed = Color(0xFFEA4335)
    val dark = forceDark
    val scheme = if (dark) {
        darkColorScheme(
            primary = voiceRed,
            onPrimary = Color.White,
            primaryContainer = Color(0xFF8C1D18),
            onPrimaryContainer = Color(0xFFFFDAD4),
            secondary = voiceRed,
            onSecondary = Color.White,
            secondaryContainer = Color(0xFF8C1D18),
            onSecondaryContainer = Color(0xFFFFDAD4),
            surface = Color(0xFF0F1113),
            background = Color(0xFF0B0C0D)
        )
    } else {
        lightColorScheme(
            primary = voiceRed,
            onPrimary = Color.White,
            primaryContainer = Color(0xFFFFDAD4),
            onPrimaryContainer = Color(0xFF410E0B),
            secondary = voiceRed,
            onSecondary = Color.White,
            secondaryContainer = Color(0xFFFFDAD4),
            onSecondaryContainer = Color(0xFF410E0B),
            surface = Color(0xFFFFFFFF),
            background = Color(0xFFF7F8FA)
        )
    }

    val heroGrad = Brush.verticalGradient(
        listOf(
            scheme.primary.copy(alpha = 0.25f),
            scheme.primary.copy(alpha = 0.12f),
            scheme.surface
        )
    )

    // apply a theme scoped to the auth ui so colors are consistent
    MaterialTheme(colorScheme = scheme) {
        Box(
            modifier
                .fillMaxSize()
                .background(heroGrad)
        ) {
            // when there is no signed in user render the sign in ui
            if (user == null) {
                // top hero area with centered chip and headline
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    scheme.primary.copy(alpha = 0.35f),
                                    scheme.primary.copy(alpha = 0.18f)
                                )
                            )
                        )
                ) {
                    AssistChip(
                        onClick = {},
                        label = { Text("VOICE") },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 24.dp),
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = scheme.onPrimary.copy(alpha = 0.12f),
                            labelColor = scheme.onPrimary
                        )
                    )
                    Text(
                        "Sign in",
                        style = MaterialTheme.typography.headlineLarge,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 26.dp)
                    )
                }

                // main card container for auth navigation and forms
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 18.dp)
                        .padding(top = 150.dp, bottom = 20.dp),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Surface(
                        shape = RoundedCornerShape(26.dp),
                        tonalElevation = 6.dp,
                        shadowElevation = 18.dp,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .wrapContentHeight()
                            .border(
                                1.dp,
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.20f),
                                RoundedCornerShape(26.dp)
                            )
                    ) {
                        // internal navigation between sign in and sign up screens
                        // this keeps the auth modal self contained and easy to reuse
                        AuthNav(enableGuest)
                    }
                }

                Text(
                    "By continuing you agree to our Terms & Privacy.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 10.dp)
                )
            } else {
                onAuthenticated()
            }
        }
    }
}

@Composable
internal fun AuthNav(enableGuest: Boolean) {
    var route by remember { mutableStateOf("signin") }
    when (route) {
        "signin" -> SignInScreen(
            onSignedIn = { },
            onCreateAccount = { route = "signup" },
            onContinueGuest = if (enableGuest) ({ }) else null
        )

        "signup" -> SignUpScreen(
            onSignedUp = { },
            onBackToSignIn = { route = "signin" }
        )

        else -> Box(
            Modifier
                .fillMaxWidth()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator()
        }
    }
}
