// file: app/src/main/java/com/example/voice/comments/CommentsInputBar.kt
package com.example.voice.comments

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max

@Composable
internal fun CommentsInputBar(
    myUid: String?,
    input: String,
    onInputChange: (String) -> Unit,
    sending: Boolean,
    sendErr: String?,
    replyModeHandle: String?,
    isInReplyMode: Boolean,
    onCancelReply: () -> Unit,
    onSend: () -> Unit,
    // bottom bar padding is the app tab bar visible height passed from the parent screen
    // compact phones usually pass a smaller value because the app tab bar is reduced
    // this component reserves that height under the visible input so the input sits above the app tab bar
    bottomBarPadding: Dp = 0.dp,
) {
    val density = LocalDensity.current
    val view = LocalView.current

    val cfg = LocalConfiguration.current
    val isCompactPhone = cfg.screenWidthDp < 360 || cfg.screenHeightDp < 700

    // ime bottom inset in pixels
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottomPx > 0

    // extra lift separates the input from the app tab bar divider on medium and large devices
    // compact devices keep this smaller to preserve vertical space
    val extraLift = if (isCompactPhone) 50.dp else 25.dp

    // reserve under bar behavior (UNCHANGED)
    val reserveUnderBar = if (imeVisible) 0.dp else maxOf(bottomBarPadding + extraLift, 0.dp)

    // ---- IMPORTANT FIX ----
    // Your gap is almost always caused by "double IME handling":
    // - The Activity/window is already doing adjustResize (so the whole layout is lifted above keyboard),
    // - AND we also add IME padding, lifting it again => big white space.
    //
    // So we detect whether the root view height shrank when IME became visible.
    // If it did, we DO NOT add IME padding (because the system already moved us).
    var baselineRootHeightPx by remember { mutableIntStateOf(0) }
    val currentRootHeightPx = view.rootView.height

    LaunchedEffect(currentRootHeightPx, imeVisible) {
        // capture baseline only when keyboard is hidden (stable reference)
        if (!imeVisible && currentRootHeightPx > 0) {
            baselineRootHeightPx = currentRootHeightPx
        }
    }

    // if the window resized by a meaningful amount, assume adjustResize is active
    val resizeThresholdPx = with(density) { 64.dp.toPx().toInt() }
    val isResizedForIme =
        imeVisible &&
                baselineRootHeightPx > 0 &&
                currentRootHeightPx in 1 until (baselineRootHeightPx - resizeThresholdPx)

    // only apply IME bottom padding if the window is NOT already resized for the IME
    val imeBottomPadding: Dp =
        if (imeVisible && !isResizedForIme) {
            WindowInsets.ime.asPaddingValues().calculateBottomPadding()
        } else {
            0.dp
        }

    // keeps cursor after the @handle when reply mode prefills the text
    val replyPrefix = if (isInReplyMode && !replyModeHandle.isNullOrBlank()) {
        "@$replyModeHandle "
    } else null

    var tfv by remember {
        mutableStateOf(TextFieldValue(text = input, selection = TextRange(input.length)))
    }

    LaunchedEffect(input, replyPrefix) {
        if (tfv.text != input) {
            val clamped = tfv.selection.start.coerceIn(0, input.length)
            val desired =
                if (replyPrefix != null && input.startsWith(replyPrefix) && clamped < replyPrefix.length) {
                    replyPrefix.length
                } else clamped
            tfv = TextFieldValue(text = input, selection = TextRange(desired))
        } else if (replyPrefix != null && input.startsWith(replyPrefix) && tfv.selection.start < replyPrefix.length) {
            tfv = tfv.copy(selection = TextRange(replyPrefix.length))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // this is the ONLY keyboard lift now — and it becomes 0 when adjustResize is already lifting us
            .padding(bottom = imeBottomPadding)
    ) {
        Surface(
            tonalElevation = 0.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.fillMaxWidth()) {
                Divider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    thickness = 1.dp
                )

                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    if (isInReplyMode) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (!replyModeHandle.isNullOrBlank()) {
                                    "Replying to @${replyModeHandle}"
                                } else {
                                    "Replying"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = onCancelReply) {
                                Icon(Icons.Filled.Close, contentDescription = "Cancel reply")
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = tfv,
                            onValueChange = { v ->
                                val adjusted =
                                    if (
                                        replyPrefix != null &&
                                        v.text.startsWith(replyPrefix) &&
                                        v.selection.start < replyPrefix.length
                                    ) {
                                        v.copy(selection = TextRange(replyPrefix.length))
                                    } else v

                                tfv = adjusted
                                onInputChange(adjusted.text)
                            },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            enabled = myUid != null && !sending,
                            placeholder = {
                                val ph = when {
                                    myUid == null -> "Sign in to comment"
                                    isInReplyMode -> "Write a reply"
                                    else -> "Add a comment"
                                }
                                Text(ph)
                            }
                        )

                        Spacer(Modifier.width(10.dp))

                        IconButton(
                            onClick = onSend,
                            enabled = myUid != null && input.trim().isNotEmpty() && !sending
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
                        }
                    }

                    if (!sendErr.isNullOrBlank()) {
                        Text(
                            text = sendErr,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            }
        }

        // spacer reserves the app tab bar area under the input when the keyboard is hidden
        // when the keyboard is visible the spacer is zero to avoid a floating gap
        if (reserveUnderBar > 0.dp) {
            Spacer(Modifier.height(reserveUnderBar))
        }
    }
}