package com.example.voice.profile

// compose ui components used by profile screens
// these components aim to be small, reusable and easy to test in isolation
// follow button and stat pills are lightweight and keep presentation logic in ui layer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.example.voice.util.displayHandle

@Composable
internal fun FollowButton(
    isFollowing: Boolean,
    enabled: Boolean,
    onClick: () -> Unit = {}
) {
    // follow button shows simple follow state and action
    // use enabled flag to disable interaction for self or when action is not permitted
    val colors = if (isFollowing) ButtonDefaults.buttonColors() else ButtonDefaults.outlinedButtonColors()
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = colors,
        modifier = Modifier.defaultMinSize(minWidth = 100.dp)
    ) {
        Text(if (isFollowing) "Following" else "Follow")
    }
}

@Composable
internal fun StatPill(
    label: String,
    value: Int,
    onClick: (() -> Unit)? = null
) {
    // small rounded pill showing a numeric stat and label
    // optional onClick to navigate to details such as followers list
    /*
     responsive stat pill notes
     - use boxwithconstraints to detect narrow available width per pill
     - on very narrow widths reduce font sizes and padding so the full label text
       (for example memos followers following) can remain visible without truncation
     - this preserves the pill location and general layout while improving legibility
    */
    val clickable = if (onClick != null) Modifier.clickable { onClick() } else Modifier
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        tonalElevation = 0.dp,
        modifier = clickable
    ) {
        BoxWithConstraints {
            // treat very small pill widths as compact and use smaller typography
            val compact = maxWidth < 96.dp
            val horizontalPad = if (compact) 4.dp else 8.dp
            val verticalPad = if (compact) 2.dp else 4.dp
            val valueStyle = if (compact) MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp) else MaterialTheme.typography.labelMedium
            val labelStyle = if (compact) MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp) else MaterialTheme.typography.labelSmall

            Row(
                Modifier.padding(horizontal = horizontalPad, vertical = verticalPad),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("$value", style = valueStyle, maxLines = 1, softWrap = false)
                Spacer(Modifier.width(2.dp))
                Text(
                    label,
                    style = labelStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
internal fun ProfileHeaderCard(
    user: ProfileUser?,
    memosCount: Int,
    followersCount: Int,
    followingCount: Int,
    onFollowersClick: (() -> Unit)? = null,
    onFollowingClick: (() -> Unit)? = null,
    onAvatarClick: (() -> Unit)? = null,
    headerBrush: Brush = Brush.linearGradient(
        listOf(
            MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
            MaterialTheme.colorScheme.surface
        )
    ),
    trailingContent: (@Composable () -> Unit)? = null,
) {
    // header card composes avatar title handle bio and stat pills
    // image loading uses coil and falls back to an icon placeholder for robustness
    // trailing content allows insertion of a follow button or other actions
    Surface(
        shape = RoundedCornerShape(22.dp),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier
                .background(headerBrush)
                .padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val avatarModifier = Modifier
                    .size(74.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
                    .then(if (onAvatarClick != null) Modifier.clickable { onAvatarClick() } else Modifier)

                Box(avatarModifier, contentAlignment = Alignment.Center) {
                    val url = user?.avatarUrl
                    if (!url.isNullOrBlank()) {
                        SubcomposeAsyncImage(
                            model = url,
                            contentDescription = "Avatar",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                            loading = {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    androidx.compose.material3.Icon(
                                        Icons.Filled.Person,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            },
                            error = {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    androidx.compose.material3.Icon(
                                        Icons.Filled.Person,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        )
                    } else {
                        androidx.compose.material3.Icon(
                            Icons.Filled.Person,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Spacer(Modifier.width(14.dp))

                Column(Modifier.weight(1f)) {
                    Text(
                        user?.displayName.orEmpty(),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!user?.handle.isNullOrBlank()) {
                        Text(
                            displayHandle(user?.handle),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    trailingContent?.let {
                        it()
                    }

                    /*
                     stat pills layout
                     - give each pill equal weight so they receive the same available width
                     - equal width makes the compact logic inside each pill trigger consistently
                     - this preserves the visual location and spacing while ensuring labels
                       like following fit the same as the other pills on small devices
                    */
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) { StatPill(label = "Memos", value = memosCount) }
                        Box(Modifier.weight(1f)) { StatPill(label = "Followers", value = followersCount, onClick = onFollowersClick) }
                        Box(Modifier.weight(1f)) { StatPill(label = "Following", value = followingCount, onClick = onFollowingClick) }
                    }
                }
            }

            if (!user?.bio.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(user!!.bio!!, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
