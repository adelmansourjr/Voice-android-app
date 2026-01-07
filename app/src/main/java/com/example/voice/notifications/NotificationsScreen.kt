// file: app/src/main/java/com/example/voice/notifications/NotificationsScreen.kt
package com.example.voice.notifications

// notifications ui screen
// renders a per user notification timeline and exposes click targets for each event
// ui stays mostly stateless and delegates persistence sync and mutations to the viewmodel
// layout choices keep rows readable on compact phones while still filling wider screens cleanly
//
// fix notes (reply notifications not showing in the screen)
// - out-of-app notif posting can be correct while the in-app timeline looks stale
// - this screen previously relied mostly on the initial open + pull-to-refresh
// - on some nav stacks the screen can re-enter without being fully recreated, so flows can look "stuck"
// - we add a lifecycle onResume refresh so the list re-syncs when the screen becomes visible again
// - we also harden click handlers so markSeen never receives a null uid

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.ExperimentalMaterialApi
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.pullrefresh.PullRefreshIndicator
import androidx.compose.material.pullrefresh.pullRefresh
import androidx.compose.material.pullrefresh.rememberPullRefreshState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import com.example.voice.ui.components.VoiceTopAppBar
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import com.example.voice.auth.AuthRepo
import com.example.voice.home.data.VoiceRepo
import com.example.voice.util.displayHandle
import com.example.voice.util.formatRelativeTime
import com.google.firebase.Timestamp
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Date

// small projection of user data needed for a notification row
// caching only handle and avatar avoids pulling full profiles repeatedly
private data class UserSummary(
    val handle: String?,
    val avatarUrl: String?
)

// in memory cache keyed by uid to reduce repeated firestore reads while scrolling
// on larger screens users may scroll faster so this reduces redundant network work
private object UserSummaryCache {
    private val map = mutableMapOf<String, UserSummary?>() // uid -> summary? (null means missing/unavailable)
    fun get(uid: String): UserSummary? = map[uid]
    fun put(uid: String, summary: UserSummary?) { map[uid] = summary }
    fun contains(uid: String): Boolean = map.containsKey(uid)
}

@Composable
private fun rememberUserSummary(uid: String?): UserSummary? {
    // remembers the cached value for a given uid and loads it once if missing
    // on compact devices this avoids jank during fast list flings by skipping repeated loads
    var summary by remember(uid) { mutableStateOf(uid?.let { UserSummaryCache.get(it) }) }
    androidx.compose.runtime.LaunchedEffect(uid) {
        if (uid != null && summary == null && !UserSummaryCache.contains(uid)) {
            val loaded = runCatching {
                val snap = Firebase.firestore.collection("users").document(uid).get().await()
                UserSummary(
                    handle = snap.getString("handle"),
                    avatarUrl = snap.getString("avatarUrl")
                )
            }.getOrNull()
            UserSummaryCache.put(uid, loaded)
            summary = loaded
        }
    }
    return summary
}

@Composable
private fun NotificationAvatar(
    actorUid: String?,
    handleForFallback: String,
    avatarUrl: String?,
    onClick: (() -> Unit)? = null,
) {
    // avatar surface keeps a fixed size to align rows consistently across screen widths
    // fixed sizing prevents text wrapping differences between compact and medium devices
    val borderCol = MaterialTheme.colorScheme.outline.copy(alpha = 0.28f)

    // fallbackLetter uses the handle first, then falls back to uid when handle is empty
    // this keeps a stable and non-empty avatar placeholder for system and edge events
    val fallbackLetter = handleForFallback
        .removePrefix("@")
        .trim()
        .firstOrNull()
        ?.uppercase()
        ?: actorUid?.take(1)?.uppercase()
        ?: "?"

    // click modifier is optional so the avatar can be non interactive for system events
    val clickable = if (onClick != null) Modifier.clickable { onClick() } else Modifier
    Box(
        Modifier
            .size(42.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f), CircleShape)
            .border(1.dp, borderCol, CircleShape)
            .then(clickable),
        contentAlignment = Alignment.Center
    ) {
        if (!avatarUrl.isNullOrBlank()) {
            SubcomposeAsyncImage(
                model = avatarUrl,
                contentDescription = "Avatar",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .matchParentSize()
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                loading = {
                    // loading state shows fallback letter to avoid empty circles during slow networks
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(fallbackLetter, style = MaterialTheme.typography.titleSmall)
                    }
                },
                error = {
                    // error state uses a person icon so rows remain visually consistent
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
            )
        } else {
            Text(fallbackLetter, style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
private fun NewBadge() {
    // new badge is small and pill shaped so it fits next to follow controls on compact screens
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        tonalElevation = 0.dp
    ) {
        Text(
            text = "NEW",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun FollowPill(following: Boolean, enabled: Boolean = true, onToggle: () -> Unit) {
    // follow pill keeps a stable width and height so row alignment stays consistent
    // this prevents the trailing area from jumping on different device widths
    val shape = RoundedCornerShape(999.dp)
    if (following) {
        Surface(
            onClick = { if (enabled) onToggle() },
            enabled = enabled,
            shape = shape,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
            border = ButtonDefaults.outlinedButtonBorder
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text("Following", style = MaterialTheme.typography.labelMedium)
            }
        }
    } else {
        FilledTonalButton(
            onClick = { if (enabled) onToggle() },
            enabled = enabled,
            shape = shape,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
        ) { Text("Follow", style = MaterialTheme.typography.labelMedium) }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterialApi::class)
@Composable
fun NotificationsScreen(
    onBack: () -> Unit,
    onOpenFollowerProfile: (String) -> Unit,
    onOpenLikedMemo: (String) -> Unit,
    onOpenCommentThread: (memoId: String, commentId: String?, replyId: String?) -> Unit,
) {
    // screen wires ui to viewmodel flows and routes user taps to navigation callbacks
    // the list is filtered for blocked users before rendering to keep behavior consistent with feeds
    val context = LocalContext.current
    val vm: NotificationsViewModel = viewModel()
    val scope = rememberCoroutineScope()
    val user by AuthRepo.userFlow.collectAsState(initial = AuthRepo.currentUser())
    val myUid = user?.uid
    val blockedEither by VoiceRepo.blockedEitherFlow.collectAsState(initial = emptySet())
    val lifecycleOwner = LocalLifecycleOwner.current

    // when the screen opens request a sync so the timeline is current
    // on slower devices this runs once and avoids repeated refresh triggers from recomposition
    //
    // important: only call with a real uid
    // passing null here can cause viewmodel state to bind incorrectly or skip loading
    androidx.compose.runtime.LaunchedEffect(myUid) {
        val uid = myUid
        if (uid.isNullOrBlank()) return@LaunchedEffect
        vm.onScreenOpened(uid)

        // first paint reliability: force a refresh so newly-created reply events show immediately
        // this helps when the user navigates here after receiving a system notification
        vm.refresh()
    }

    // ensure the list becomes fresh when returning to this screen without full recreation
    // this is the common case for bottom tabs or when the screen remains in backstack
    // it fixes "notification received out-of-app but not visible in notifications screen yet"
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, myUid) {
        val observer = LifecycleEventObserver { _, event ->
            if (event != Lifecycle.Event.ON_RESUME) return@LifecycleEventObserver
            val uid = myUid
            if (!uid.isNullOrBlank()) {
                vm.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val refreshing by vm.refreshing.collectAsState()
    val pullRefreshState = rememberPullRefreshState(
        refreshing = refreshing,
        onRefresh = {
            vm.refresh()
        }
    )

    val followingSet by vm.followingSet.collectAsState()
    val pendingFollow by vm.pendingFollow.collectAsState()

    val notifications by vm.notifications.collectAsState()

    // filter notifications to remove items from blocked accounts before rendering
    // this keeps list height stable across devices since filtering happens before lazy layout work
    val visibleNotifications = remember(notifications, blockedEither) {
        if (blockedEither.isEmpty()) notifications
        else notifications.filterNot { n ->
            val actor = n.actorUid
            !actor.isNullOrBlank() && blockedEither.contains(actor)
        }
    }

    // mark as read when leaving the screen rather than on entry
    // this avoids marking notifications as seen when a user briefly opens the screen on small devices by accident
    androidx.compose.runtime.LaunchedEffect(myUid) {
        val uid = myUid
        if (uid.isNullOrBlank()) return@LaunchedEffect
        try {
            awaitCancellation()
        } finally {
            // when navigating away this coroutine is cancelled
            // non cancellable section persists the read state even during fast navigation
            withContext(NonCancellable) {
                vm.markAllSeen(uid)
            }
        }
    }

    Scaffold(
        topBar = {
            VoiceTopAppBar(title = "Notifications", onBack = onBack)
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .pullRefresh(pullRefreshState)
        ) {
            if (visibleNotifications.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("No notifications yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(visibleNotifications, key = { it.id }) { n ->
                        val actorUid = n.actorUid
                        val memoId = n.memoId
                        val commentId = n.commentId
                        val replyId = n.replyId

                        // resolve actor summary for display
                        // caching helps on medium screens where more rows are visible at once
                        val summary = rememberUserSummary(actorUid)

                        // handleText fallback is important for reply notifications:
                        // some events can arrive before the profile read finishes, so show a stable placeholder
                        val rawHandleText = displayHandle(summary?.handle)
                        val handleText = remember(rawHandleText, actorUid) {
                            val cleaned = rawHandleText.trim()
                            if (cleaned.isBlank() || cleaned == "@") {
                                // keep deterministic fallback so message doesn't look empty
                                if (!actorUid.isNullOrBlank()) "@${actorUid.take(6)}" else "@user"
                            } else cleaned
                        }

                        val avatarUrl = summary?.avatarUrl
                        val relTime = if (n.createdAtMs > 0L) {
                            formatRelativeTime(Timestamp(Date(n.createdAtMs)))
                        } else ""

                        // message is built once per type and handle so recompositions do not rebuild spans
                        // limited max lines prevents tall rows on compact devices
                        val message = remember(n.type, handleText) {
                            buildAnnotatedString {
                                when (n.type) {
                                    NotificationType.FOLLOW,
                                    NotificationType.LIKE,
                                    NotificationType.COMMENT,
                                    NotificationType.REPLY,
                                    NotificationType.REPLY_TO_REPLY -> {
                                        withStyle(SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) {
                                            append(handleText)
                                        }
                                        append(
                                            when (n.type) {
                                                NotificationType.FOLLOW -> " followed you"
                                                NotificationType.LIKE -> " liked your post"
                                                NotificationType.COMMENT -> " commented on your post"
                                                NotificationType.REPLY -> " replied to your comment"
                                                NotificationType.REPLY_TO_REPLY -> " replied to your reply"
                                                else -> ""
                                            }
                                        )
                                    }
                                    NotificationType.LIKE_COMMENT -> {
                                        if (!actorUid.isNullOrBlank()) {
                                            withStyle(SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) {
                                                append(handleText)
                                            }
                                            append(" liked your comment")
                                        } else {
                                            append("Your comment got a like")
                                        }
                                    }
                                    NotificationType.LIKE_REPLY -> {
                                        if (!actorUid.isNullOrBlank()) {
                                            withStyle(SpanStyle(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) {
                                                append(handleText)
                                            }
                                            append(" liked your reply")
                                        } else {
                                            append("Your reply got a like")
                                        }
                                    }
                                }
                            }
                        }

                        // follow pill is shown only when the actor can be followed and is not blocked
                        // keeping this logic here avoids passing extra branching into the row composable
                        val showFollow = n.type == NotificationType.FOLLOW &&
                                !myUid.isNullOrBlank() &&
                                !actorUid.isNullOrBlank() &&
                                actorUid != myUid &&
                                !blockedEither.contains(actorUid)

                        // effective following uses pending override so ui updates instantly during network operations
                        val effectiveFollowing = if (actorUid != null) {
                            pendingFollow[actorUid] ?: followingSet.contains(actorUid)
                        } else false

                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            tonalElevation = if (n.seen) 0.dp else 2.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                NotificationAvatar(
                                    actorUid = actorUid,
                                    handleForFallback = handleText,
                                    avatarUrl = avatarUrl,
                                    onClick = if (!actorUid.isNullOrBlank()) {
                                        { onOpenFollowerProfile(actorUid) }
                                    } else null
                                )
                                Spacer(Modifier.width(12.dp))

                                Column(
                                    Modifier
                                        .weight(1f)
                                        // main click target is the text area so it is easy to tap on phones
                                        // on tablets the wide row still keeps the action predictable
                                        .clickable {
                                            // never pass null uid into viewmodel mutations
                                            // some navigation stacks can briefly render before auth state arrives
                                            val uid = myUid
                                            if (!uid.isNullOrBlank()) vm.markSeen(uid, n.id)

                                            when (n.type) {
                                                NotificationType.FOLLOW -> {
                                                    if (!actorUid.isNullOrBlank()) onOpenFollowerProfile(actorUid)
                                                }
                                                NotificationType.LIKE -> {
                                                    if (!memoId.isNullOrBlank()) onOpenLikedMemo(memoId)
                                                }
                                                NotificationType.COMMENT,
                                                NotificationType.REPLY,
                                                NotificationType.REPLY_TO_REPLY,
                                                NotificationType.LIKE_COMMENT,
                                                NotificationType.LIKE_REPLY -> {
                                                    // reply notifications must route to the thread using memoId plus optional comment/reply ids
                                                    // commentId / replyId can be null for older events, so the thread screen must handle nulls
                                                    if (!memoId.isNullOrBlank()) onOpenCommentThread(memoId, commentId, replyId)
                                                }
                                            }
                                        }
                                ) {
                                    Text(
                                        text = message,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (relTime.isNotBlank()) {
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = relTime,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }

                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (!n.seen) NewBadge()
                                    if (showFollow) {
                                        val targetUid = actorUid!!
                                        val busy = pendingFollow.containsKey(targetUid)
                                        FollowPill(
                                            following = effectiveFollowing,
                                            enabled = !busy && !blockedEither.contains(targetUid),
                                            onToggle = {
                                                vm.toggleFollow(
                                                    myUid = myUid,
                                                    targetUid = targetUid,
                                                    currentlyFollowing = effectiveFollowing,
                                                    blocked = blockedEither.contains(targetUid)
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            PullRefreshIndicator(
                refreshing = refreshing,
                state = pullRefreshState,
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }
    }
}