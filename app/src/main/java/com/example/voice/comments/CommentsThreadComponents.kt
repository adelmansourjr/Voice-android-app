package com.example.voice.comments

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import com.example.voice.util.displayHandle
import com.example.voice.util.formatCompactCount
import com.example.voice.util.formatRelativeTime
import com.google.firebase.Timestamp

// ui components for comments screen
// these composables were extracted to keep the main screen file focused on layout
// design goals
// - keep each component small and focused so it is easy to reason about behavior
// - preserve existing visual structure to avoid unexpected ui regressions
// - add inline comments to explain why certain layout choices are made
@Composable
internal fun CommentThreadCard(
    commentId: String,
    memoId: String,
    uid: String,
    displayName: String?,
    handle: String?,
    avatarUrl: String?,
    createdAt: Timestamp?,
    text: String?,
    likeCount: Int,
    liked: Boolean,
    viewerUid: String?,
    blockedEither: Set<String>,
    blockedByMe: Set<String>,
    onToggleBlockUser: (targetUid: String, wantBlock: Boolean) -> Unit,
    onToggleLike: () -> Unit,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    replies: List<Pair<String, ReplyDoc>>,
    repliesAuthors: Map<String, CommentAuthor>,
    likedReplyIds: Set<String>,
    repliesTotal: Long?,
    canReport: Boolean,
    onReportComment: (reason: String, message: String) -> Unit,
    onReportReply: (replyId: String, reason: String, message: String) -> Unit,
    // delete callback called when the comment author chooses delete
    onDeleteComment: () -> Unit,
    onDeleteReply: (replyId: String) -> Unit,
    hasMoreReplies: Boolean,
    onLoadMoreReplies: () -> Unit,
    onShowLessReplies: () -> Unit,
    onReplyTo: (handle: String?, toUid: String?, toReplyId: String?) -> Unit,
    onToggleReplyLike: (String, Boolean) -> Unit,
    onOpenProfile: (String) -> Unit,
    onOpenHandle: (String) -> Unit,
    highlight: Boolean,
    highlightReplyId: String?,
) {
    // can open profile when uid is present
    // empty or blank uid means the author is not available
    val canOpen = uid.isNotBlank()
    val hairline = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)

    var commentMenuOpen by remember { mutableStateOf(false) }
    var showReportComment by remember { mutableStateOf(false) }

    // surface wraps the comment and provides a subtle card like appearance
    Surface(
        shape = MaterialTheme.shapes.large,
        tonalElevation = if (highlight) 3.dp else 1.dp,
        border = if (highlight) BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.secondary.copy(alpha = 0.65f)
        ) else null,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                // avatar box shows either the remote avatar image or a placeholder icon
                // it is clickable when the profile can be opened
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f))
                        .border(1.dp, hairline, CircleShape)
                        .let { m ->
                            if (canOpen) m.clickable { onOpenProfile(uid) } else m
                        },
                    contentAlignment = Alignment.Center
                ) {
                    // try to load the avatar from the provided url
                    // the image loader falls back to a person icon while loading or on error
                    if (!avatarUrl.isNullOrBlank()) {
                        SubcomposeAsyncImage(
                            model = avatarUrl,
                            contentDescription = "Avatar",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                            loading = {
                                Icon(
                                    imageVector = Icons.Filled.Person,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            error = {
                                Icon(
                                    imageVector = Icons.Filled.Person,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.Person,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Spacer(Modifier.width(12.dp))

                // right column contains author title time and main comment text
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // title prefers display name then falls back to a short uid hint
                        // this avoids showing empty titles for anonymous or deleted users
                        val title = displayName?.takeIf { it.isNotBlank() }
                            ?: if (uid.isNotBlank()) "User ${uid.takeLast(6)}" else "User"
                        Text(
                            title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            formatRelativeTime(createdAt),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        // compute action permissions once so the menu button can be enabled
                        val canBlockUser = viewerUid != null && uid.isNotBlank() && uid != viewerUid
                        val canDeleteComment = viewerUid != null && uid.isNotBlank() && uid == viewerUid

                        // menu button opens a dropdown with block report and delete actions
                        // enable when any available action exists so owners can reach delete
                        IconButton(
                            onClick = { commentMenuOpen = true },
                            enabled = (canReport || canBlockUser || canDeleteComment)
                        ) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "More")
                        }

                        // dropdown menu contains actions related to the comment
                        DropdownMenu(expanded = commentMenuOpen, onDismissRequest = { commentMenuOpen = false }) {
                            // show block action only when the viewer can block this user
                            if (canBlockUser) {
                                val isBlocked = blockedByMe.contains(uid)
                                DropdownMenuItem(
                                    text = { Text(if (isBlocked) "Unblock user" else "Block user") },
                                    onClick = {
                                        commentMenuOpen = false
                                        onToggleBlockUser(uid, !isBlocked)
                                    },
                                    enabled = true
                                )
                            }

                            // allow deleting your own comment
                            if (canDeleteComment) {
                                DropdownMenuItem(
                                    text = { Text("Delete") },
                                    onClick = {
                                        commentMenuOpen = false
                                        onDeleteComment()
                                    },
                                    enabled = true
                                )
                            }

                            // allow reporting when canReport is true
                            DropdownMenuItem(
                                text = { Text("Report") },
                                onClick = {
                                    commentMenuOpen = false
                                    showReportComment = true
                                },
                                enabled = canReport
                            )
                        }
                    }

                    if (!handle.isNullOrBlank()) {
                        Text(
                            displayHandle(handle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    // main comment text uses bodyMedium for readability
                    // trim nulls and extra whitespace to keep layout stable
                    Text(text?.trim().orEmpty(), style = MaterialTheme.typography.bodyMedium)
                }
            }

            Spacer(Modifier.height(10.dp))

            // actions row contains like reply and reply count controls
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LikeAction(
                    liked = liked,
                    likeCount = likeCount,
                    onClick = onToggleLike
                )

                // compute reply label using total replies when available
                // formatCompactCount makes large numbers readable in the ui
                val totalReplies = (repliesTotal ?: replies.size.toLong()).coerceAtLeast(replies.size.toLong())
                val repliesLabel = if (totalReplies > 0L) {
                    val n = formatCompactCount(totalReplies)
                    if (expanded) "Hide replies · $n" else "See replies · $n"
                } else {
                    if (expanded) "Hide replies" else "See replies"
                }
                ActionChip(
                    text = repliesLabel,
                    selected = expanded,
                    onClick = onToggleExpanded
                )
                TextButton(onClick = { onReplyTo(handle, uid, null) }, enabled = canOpen) { Text("Reply") }
            }

            // report dialog for the comment
            if (showReportComment) {
                ReportDialog(
                    title = "Report Comment",
                    question = "Why are you reporting this comment?",
                    onDismiss = { showReportComment = false },
                    onReport = { reason, message ->
                        showReportComment = false
                        onReportComment(reason, message)
                    }
                )
            }

            // replies section only renders when the comment is expanded
            if (expanded) {
                Spacer(Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp)
                ) {
                    // iterate replies and render reply rows
                    replies.forEach { (rid, r) ->
                        val replyUid = r.userUid.orEmpty()
                        if (replyUid.isNotBlank() && blockedEither.contains(replyUid)) return@forEach
                        val canBlockReply = viewerUid != null && replyUid.isNotBlank() && replyUid != viewerUid
                        val isReplyBlocked = replyUid.isNotBlank() && blockedByMe.contains(replyUid)
                        // render each reply row with actions and possible highlight
                        // compute report permission per reply so users cannot report their own replies
                        // viewer can report only when signed in and reply author is not the viewer
                        ReplyRow(
                            replyId = rid,
                            reply = r,
                            authors = repliesAuthors,
                            liked = likedReplyIds.contains(rid),
                            onOpenProfile = onOpenProfile,
                            onOpenHandle = onOpenHandle,
                            onReplyToUser = { targetHandle ->
                                onReplyTo(targetHandle, r.userUid, rid)
                            },
                            onToggleLike = { wantLike -> onToggleReplyLike(rid, wantLike) },
                            canReport = viewerUid != null && replyUid != viewerUid,
                            blocked = isReplyBlocked,
                            canBlock = canBlockReply,
                            onToggleBlock = { wantBlock -> onToggleBlockUser(replyUid, wantBlock) },
                            onReport = { reason, message -> onReportReply(rid, reason, message) },
                            canDelete = viewerUid != null && replyUid == viewerUid,
                            onDelete = { onDeleteReply(rid) },
                            highlight = !highlightReplyId.isNullOrBlank() && highlightReplyId == rid
                        )
                        Spacer(Modifier.height(10.dp))
                    }

                    // if there are more replies show a button to load more otherwise allow collapsing
                    val total = repliesTotal ?: 0L
                    val remaining = (total - replies.size.toLong()).coerceAtLeast(0L)
                    if (remaining > 0L || hasMoreReplies) {
                        val label = "See ${formatCompactCount(remaining.coerceAtLeast(1L))} more replies"
                        TextButton(onClick = onLoadMoreReplies) { Text(label) }
                    } else if (replies.size > 3) {
                        TextButton(onClick = onShowLessReplies) { Text("Show less") }
                    }

                }
            }
        }
    }
}

@Composable
internal fun ActionChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    // action chip is a compact tappable surface used for secondary actions
    // visual choices
    // - subtle background when selected to communicate state
    // - hairline border to keep the shape distinct on light and dark themes
    val bg = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    else MaterialTheme.colorScheme.surfaceVariant
    val border = MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)

    Surface(
        shape = MaterialTheme.shapes.large,
        tonalElevation = 0.dp,
        modifier = Modifier
            .clip(MaterialTheme.shapes.large)
            .clickable { onClick() }
            .border(1.dp, border, MaterialTheme.shapes.large)
            .background(bg)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun LikeAction(
    liked: Boolean,
    likeCount: Int,
    onClick: () -> Unit
) {
    // like action shows a heart icon and an optional compact count
    // design notes
    // - use color to denote liked state
    // - show count only when positive to reduce visual noise
    val tint = if (liked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(MaterialTheme.shapes.large)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Icon(
            imageVector = if (liked) Icons.Filled.Favorite else Icons.Outlined.FavoriteBorder,
            contentDescription = if (liked) "Unlike" else "Like",
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
        if (likeCount > 0) {
            Spacer(Modifier.width(6.dp))
            Text(
                text = formatCompactCount(likeCount),
                style = MaterialTheme.typography.labelLarge,
                color = tint
            )
        }
    }
}

@Composable
internal fun ReplyRow(
    replyId: String,
    reply: ReplyDoc,
    authors: Map<String, CommentAuthor>,
    liked: Boolean,
    onOpenProfile: (String) -> Unit,
    onOpenHandle: (String) -> Unit,
    onReplyToUser: (String?) -> Unit,
    onToggleLike: (Boolean) -> Unit,
    canReport: Boolean,
    blocked: Boolean,
    canBlock: Boolean,
    onToggleBlock: (Boolean) -> Unit,
    onReport: (reason: String, message: String) -> Unit,
    // permission to delete this reply when true the ui will show a delete action
    canDelete: Boolean,
    onDelete: () -> Unit,
    highlight: Boolean
) {
    // reply row gathers reply author information and prepares ui state
    // fallback logic for name avoids empty titles when author data is missing
    val uid = reply.userUid.orEmpty()
    val a = authors[uid]
    val name = a?.displayName?.takeIf { !it.isNullOrBlank() } ?: if (uid.isNotBlank()) "User ${uid.takeLast(6)}" else "User"
    val handle = a?.handle
    val likeCount = (reply.likes ?: 0L).toInt().coerceAtLeast(0)
    val text = reply.text?.trim().orEmpty()
    val createdAt = reply.createdAt

    // local ui state for the reply menu and report dialog
    var replyMenuOpen by remember(replyId) { mutableStateOf(false) }
    var showReportReply by remember(replyId) { mutableStateOf(false) }

    val highlightBg = if (highlight) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f)
    else Color.Transparent
    Surface(
        shape = MaterialTheme.shapes.large,
        tonalElevation = if (highlight) 1.dp else 0.dp,
        color = highlightBg,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f), CircleShape)
                    .let { m ->
                        if (uid.isNotBlank()) m.clickable { onOpenProfile(uid) } else m
                    },
                contentAlignment = Alignment.Center
            ) {
                if (!a?.avatarUrl.isNullOrBlank()) {
                    SubcomposeAsyncImage(
                        model = a?.avatarUrl,
                        contentDescription = "Avatar",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Spacer(Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        formatRelativeTime(createdAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!handle.isNullOrBlank()) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            displayHandle(handle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    IconButton(
                        onClick = { replyMenuOpen = true },
                        enabled = (canReport || canDelete || canBlock)
                    ) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More")
                    }

                    DropdownMenu(expanded = replyMenuOpen, onDismissRequest = { replyMenuOpen = false }) {
                        if (canBlock) {
                            DropdownMenuItem(
                                text = { Text(if (blocked) "Unblock user" else "Block user") },
                                onClick = {
                                    replyMenuOpen = false
                                    onToggleBlock(!blocked)
                                },
                                enabled = canReport
                            )
                        }
                        // allow deleting your own reply
                        if (canDelete) {
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                onClick = {
                                    replyMenuOpen = false
                                    onDelete()
                                },
                                enabled = true
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Report") },
                            onClick = {
                                replyMenuOpen = false
                                showReportReply = true
                            },
                            enabled = canReport
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))

                // support a simple mention pattern where the reply starts with @handle
                // when a mention is present render the mention as a tappable link
                if (text.startsWith("@")) {
                    val firstSpace = text.indexOf(' ')
                    val mention = if (firstSpace > 1) text.substring(1, firstSpace) else text.substring(1)
                    val rest = if (firstSpace > 0) text.substring(firstSpace).trimStart() else ""
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "@${mention}",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.clickable { onOpenHandle(mention) }
                        )
                        if (rest.isNotBlank()) {
                            Spacer(Modifier.width(6.dp))
                            Text(rest, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                } else {
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                }

                Spacer(Modifier.height(8.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LikeAction(
                        liked = liked,
                        likeCount = likeCount,
                        onClick = { onToggleLike(!liked) }
                    )
                    TextButton(
                        onClick = { onReplyToUser(handle) },
                        enabled = uid.isNotBlank()
                    ) { Text("Reply") }
                }

                // show a report dialog when user chooses to report this reply
                if (showReportReply) {
                    ReportDialog(
                        title = "Report Reply",
                        question = "Why are you reporting this reply?",
                        onDismiss = { showReportReply = false },
                        onReport = { reason, message ->
                            showReportReply = false
                            onReport(reason, message)
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun ReportDialog(
    title: String,
    question: String,
    onDismiss: () -> Unit,
    onReport: (reason: String, message: String) -> Unit
) {
    // report dialog presents a short list of reasons and an optional text field
    // reasons are kept terse to make reporting fast and consistent
    val reportReasons = remember {
        listOf(
            "Spam or misleading",
            "Hate speech or symbols",
            "Harassment or bullying",
            "Intellectual property violation",
            "Other"
        )
    }
    var selectedReason by remember { mutableStateOf(reportReasons.first()) }
    var customMessage by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .verticalScroll(androidx.compose.foundation.rememberScrollState())
            ) {
                Text(question)
                reportReasons.forEach { reason ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .clickable { selectedReason = reason }
                            .padding(vertical = 8.dp, horizontal = 4.dp)
                    ) {
                        RadioButton(
                            selected = (reason == selectedReason),
                            onClick = { selectedReason = reason }
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(text = reason)
                    }
                }
                // optional freeform details help moderators when the reason alone is not enough
                OutlinedTextField(
                    value = customMessage,
                    onValueChange = { customMessage = it },
                    label = { Text("Additional details (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2
                )
            }
        },
        confirmButton = {
            Button(onClick = { onReport(selectedReason, customMessage) }) {
                Text("Submit")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
