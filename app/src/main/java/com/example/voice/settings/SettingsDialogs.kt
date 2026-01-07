package com.example.voice.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.example.voice.util.PasswordPolicy

@Composable
internal fun ChangeEmailDialog(
    currentEmail: String,
    onDismiss: () -> Unit,
    onConfirm: (newEmail: String, passwordForReauth: String?) -> Unit
) {
    var newEmail by remember { mutableStateOf(TextFieldValue(currentEmail)) }
    var password by remember { mutableStateOf(TextFieldValue("")) }

    // change email dialog collects the new email and the current password for reauth when needed
    // the ui does not perform validation here except trimming input
    // the caller implements the confirm action including reauth and server interactions

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onConfirm(newEmail.text.trim(), password.text.trim().ifBlank { null }) }) {
                Text("Update")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        title = { Text("Change email") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = newEmail,
                    onValueChange = { newEmail = it },
                    singleLine = true,
                    label = { Text("New email") }
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    label = { Text("Current password (required)") }
                )
                Text(
                    "We’ll send a verification link to the NEW email. You must open it to complete the change.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}

@Composable
internal fun ChangePasswordDialog(
    onDismiss: () -> Unit,
    onConfirm: (currentPassword: String, newPassword: String) -> Unit
) {
    var current by remember { mutableStateOf(TextFieldValue("")) }
    var newPass by remember { mutableStateOf(TextFieldValue("")) }

    // change password dialog collects current and new password
    // password strength and policy checks are performed by the caller or viewmodel
    // the dialog keeps visual transformation for password privacy

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onConfirm(current.text, newPass.text) }) { Text("Change") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        title = { Text("Change password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = current,
                    onValueChange = { current = it },
                    singleLine = true,
                    label = { Text("Current password") },
                    visualTransformation = PasswordVisualTransformation()
                )
                OutlinedTextField(
                    value = newPass,
                    onValueChange = { newPass = it },
                    singleLine = true,
                    label = { Text("New password") },
                    visualTransformation = PasswordVisualTransformation()
                )
                Text(
                    "Requires email/password sign-in. ${PasswordPolicy.requirementText()}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}

@Composable
internal fun ClearNotificationsDialog(
    open: Boolean,
    onDismiss: () -> Unit,
    onConfirmClear: () -> Unit
) {
    if (!open) return

    // confirmation dialog shown before clearing local notifications list
    // this only clears the device local list and does not affect server side data

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear notifications") },
        text = {
            Text(
                "This deletes your local notifications list on this device. " +
                    "New notifications may reappear as activity happens."
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirmClear) { Text("Clear") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
internal fun ClearCacheDialog(
    open: Boolean,
    onDismiss: () -> Unit,
    onConfirmClear: () -> Unit
) {
    if (!open) return

    // confirmation dialog before clearing cached files
    // the operation is typically fast but may delete media cached for playback

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clear cache") },
        text = {
            Text("Clears cached files on this device. Your account and posts won’t be deleted.")
        },
        confirmButton = {
            TextButton(onClick = onConfirmClear) { Text("Clear") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
internal fun DeleteAllPostsDialog(
    open: Boolean,
    deleting: Boolean,
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit
) {
    if (!open) return

    // confirmation dialog for deleting all posts owned by the signed in user
    // this is destructive and the ui disables the confirm button while deleting

    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = { Text("Delete all posts") },
        text = {
            Text(
                "This will permanently delete all your posts and their audio files. " +
                    "This can’t be undone."
            )
        },
        confirmButton = {
            TextButton(enabled = !deleting, onClick = onConfirmDelete) {
                Text(if (deleting) "Deleting..." else "Delete")
            }
        },
        dismissButton = {
            TextButton(enabled = !deleting, onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
internal fun DeleteAccountDialog(
    open: Boolean,
    deleting: Boolean,
    onDismiss: () -> Unit,
    onConfirmDelete: () -> Unit
) {
    if (!open) return

    // confirmation dialog for deleting the authenticated account
    // ui explains that firestore cleanup is best effort and full deletion may depend on server rules

    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        title = { Text("Delete account") },
        text = {
            Text(
                "This will permanently delete your account sign-in. " +
                    "Your profile data deletion is best-effort (may depend on rules)."
            )
        },
        confirmButton = {
            TextButton(enabled = !deleting, onClick = onConfirmDelete) { Text("Delete") }
        },
        dismissButton = {
            TextButton(enabled = !deleting, onClick = onDismiss) { Text("Cancel") }
        }
    )
}
