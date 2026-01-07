package com.example.voice.settings

// reusable ui cards used by settings screens
// each card focuses on a single responsibility and receives callbacks for actions
// this keeps ui decoupled from business logic and makes testing easier

import android.graphics.Bitmap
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun MaintenanceCard(
    enabled: Boolean,
    onClearNotifications: () -> Unit,
    onClearCache: () -> Unit,
    canDeleteAllPosts: Boolean,
    deletingAllPosts: Boolean,
    onDeleteAllPosts: () -> Unit,
    canDeleteAccount: Boolean,
    deletingAccount: Boolean,
    onDeleteAccount: () -> Unit,
) {
    // maintenance tools for the app provided as guarded actions
    // these actions are potentially destructive so the ui can disable them when not allowed
    Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 1.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Maintenance", style = MaterialTheme.typography.titleMedium)

            // clear in app notifications stored locally
            OutlinedButton(
                modifier = Modifier.fillMaxWidth().height(48.dp),
                enabled = enabled,
                onClick = onClearNotifications
            ) {
                Text("Clear notifications")
            }

            // clear media cache and other temporary files to reclaim space
            OutlinedButton(
                modifier = Modifier.fillMaxWidth().height(48.dp),
                enabled = enabled,
                onClick = onClearCache
            ) {
                Text("Clear cache")
            }

            // destructive action to delete all posts owned by the user guarded by canDeleteAllPosts
            Button(
                modifier = Modifier.fillMaxWidth().height(48.dp),
                enabled = canDeleteAllPosts,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                onClick = onDeleteAllPosts
            ) {
                Text(if (deletingAllPosts) "Deleting..." else "Delete all posts")
            }

            // destructive action to remove the account guarded by canDeleteAccount
            Button(
                modifier = Modifier.fillMaxWidth().height(48.dp),
                enabled = canDeleteAccount,
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError
                ),
                onClick = onDeleteAccount
            ) {
                Text(if (deletingAccount) "Deleting..." else "Delete account")
            }
        }
    }
}

// profile section ui only avatar and identity fields
// behavior is owned by settings screen and passed in via callbacks so ui remains dumb and testable
@Composable
internal fun ProfileCard(
    headerBg: Brush,
    pickedAvatar: Bitmap?,
    avatarUrl: String?,
    displayName: TextFieldValue,
    onDisplayNameChange: (TextFieldValue) -> Unit,
    handle: TextFieldValue,
    onHandleChange: (TextFieldValue) -> Unit,
    handleEnabled: Boolean,
    handleSupportingText: String,
    onPickAvatar: () -> Unit,
    canRemoveAvatar: Boolean,
    onRemoveAvatar: () -> Unit
) {
    Surface(shape = RoundedCornerShape(22.dp), tonalElevation = 2.dp) {
        // header background contains avatar preview and editable identity fields
        Box(Modifier.fillMaxWidth().background(headerBg).padding(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Profile", style = MaterialTheme.typography.titleMedium)

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // show picked avatar bitmap if present otherwise try network preview
                        val bmp = pickedAvatar
                        Box(
                            Modifier
                                .size(84.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (bmp != null) {
                                Image(bmp.asImageBitmap(), null, modifier = Modifier.fillMaxSize())
                            } else if (!avatarUrl.isNullOrBlank()) {
                                val preview = remember(avatarUrl) { mutableStateOf<Bitmap?>(null) }
                                LaunchedEffect(avatarUrl) {
                                    preview.value = withContext(Dispatchers.IO) {
                                        runCatching {
                                            java.net.URL(avatarUrl).openStream().use { decodeSquareThumb(it, 200) }
                                        }.getOrNull()
                                    }
                                }
                                preview.value?.let {
                                    Image(it.asImageBitmap(), null, modifier = Modifier.fillMaxSize())
                                }
                            }
                        }

                        // actions to pick or remove the avatar image
                        OutlinedButton(onClick = onPickAvatar) { Text("Change") }
                        TextButton(enabled = canRemoveAvatar, onClick = onRemoveAvatar) { Text("Remove") }
                    }

                    Spacer(Modifier.width(14.dp))

                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        // editable display name field single line
                        OutlinedTextField(
                            value = displayName,
                            onValueChange = onDisplayNameChange,
                            label = { Text("Display name") },
                            singleLine = true
                        )

                        // editable handle field with supporting hint and optional disabling
                        OutlinedTextField(
                            value = handle,
                            onValueChange = onHandleChange,
                            label = { Text("Handle") },
                            singleLine = true,
                            enabled = handleEnabled,
                            supportingText = { Text(handleSupportingText) }
                        )
                    }
                }
            }
        }
    }
}

// local only appearance preferences kept separate from notifications toggles
@Composable
internal fun PreferencesCard(
    forceDark: Boolean,
    onForceDarkChange: (Boolean) -> Unit,
    onOpenNotifications: () -> Unit,
    onOpenBlockedUsers: () -> Unit
) {
    Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 1.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Preferences", style = MaterialTheme.typography.titleMedium)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // dark mode toggle persisted in appearance store
                Text("Dark mode")
                Switch(checked = forceDark, onCheckedChange = onForceDarkChange)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // open the notifications settings screen to manage push preferences
                Text("Notifications")
                TextButton(onClick = onOpenNotifications) { Text("Open") }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // navigate to blocked users management screen
                Text("Blocked users")
                TextButton(onClick = onOpenBlockedUsers) { Text("Open") }
            }
        }
    }
}

// notification related controls grouped together
// includes os level app notification toggle and per event push preferences
@Composable
internal fun NotificationsCard(
    appNotificationsEnabled: Boolean,
    onAppNotificationsToggle: (Boolean) -> Unit,
    pushEnabled: Boolean,
    onPushEnabledToggle: (Boolean) -> Unit,
    pushLikes: Boolean,
    onPushLikesChange: (Boolean) -> Unit,
    pushComments: Boolean,
    onPushCommentsChange: (Boolean) -> Unit,
    pushFollows: Boolean,
    onPushFollowsChange: (Boolean) -> Unit
) {
    Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 1.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Notifications", style = MaterialTheme.typography.titleMedium)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("App notifications")
                Switch(checked = appNotificationsEnabled, onCheckedChange = onAppNotificationsToggle)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Push notifications")
                Switch(checked = pushEnabled, onCheckedChange = onPushEnabledToggle)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Likes")
                    Switch(
                        checked = pushLikes,
                        enabled = pushEnabled,
                        onCheckedChange = onPushLikesChange
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Comments & replies")
                    Switch(
                        checked = pushComments,
                        enabled = pushEnabled,
                        onCheckedChange = onPushCommentsChange
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Follows")
                    Switch(
                        checked = pushFollows,
                        enabled = pushEnabled,
                        onCheckedChange = onPushFollowsChange
                    )
                }
            }
        }
    }
}
