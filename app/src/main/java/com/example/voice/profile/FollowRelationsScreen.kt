// file: app/src/main/java/com/example/voice/profile/FollowRelationsScreen.kt
package com.example.voice.profile

import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.* // ktlint-disable no-wildcard-imports
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.* // Material3
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.SubcomposeAsyncImage
import com.example.voice.home.data.VoiceRepo
import com.example.voice.ui.components.VoiceTopAppBar
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

enum class RelationMode { FOLLOWING, FOLLOWERS }

data class UserLite(
    val uid: String,
    val displayName: String,
    val handle: String?,
    val avatarUrl: String?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FollowRelationsScreen(
    targetUid: String,               // whose relations we’re viewing
    mode: RelationMode,              // FOLLOWING or FOLLOWERS
    onBack: () -> Unit = {},
    onOpenProfile: (String) -> Unit = {}
) {
    val db = remember { Firebase.firestore }
    val scope = rememberCoroutineScope()

    val blockedEither by VoiceRepo.blockedEitherFlow.collectAsState(initial = emptySet())

    // Resolve my UID (anon OK)
    var myUid by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { myUid = VoiceRepo.ensureAnonSignIn() }

    // the set of relation uids to display
    val relationIds = remember { mutableStateListOf<String>() }
    // sticky display list keep shown until the user leaves
    // this matches requested ux where a row remains after unfollow until re entry
    val displayRelationIds = remember { mutableStateListOf<String>() }
    // the set of my following uids used to render follow button state
    val myFollowing = remember { mutableStateListOf<String>() }

    // Live listeners
    DisposableEffect(targetUid, mode, myUid) {
        var regA: ListenerRegistration? = null
        var regMine: ListenerRegistration? = null

        // Listen to the chosen relation list for the target user
        when (mode) {
            RelationMode.FOLLOWING -> {
                // Use VoiceRepo to get the union of NEW + LEGACY following lists.
                regA = VoiceRepo.listenUserFollowing(targetUid) { set ->
                    relationIds.apply { clear(); addAll(set) }
                    // Only add new IDs; never remove while this screen is alive.
                    for (id in set) {
                        if (!displayRelationIds.contains(id)) displayRelationIds.add(id)
                    }
                }
            }
            RelationMode.FOLLOWERS -> {
                // Use VoiceRepo helper for followers (reads /users/{targetUid}/followers).
                regA = VoiceRepo.listenUserFollowers(targetUid) { set ->
                    relationIds.apply { clear(); addAll(set) }
                    // Only add new IDs; never remove while this screen is alive.
                    for (id in set) {
                        if (!displayRelationIds.contains(id)) displayRelationIds.add(id)
                    }
                }
            }
        }

        // Also listen to *my* following set to render the button state
        myUid?.let { uid ->
            // Use VoiceRepo.listenUserFollowing so we reflect both new and legacy following docs.
            regMine = VoiceRepo.listenUserFollowing(uid) { set ->
                myFollowing.apply { clear(); addAll(set) }
            }
        }

        onDispose {
            try { regA?.remove() } catch (_: Exception) {}
            try { regMine?.remove() } catch (_: Exception) {}
        }
    }

    // resolve userlite profiles for current relation ids using batch wherein in chunks of 10
    // show placeholders immediately then resolve profiles robustly so ui shows counts fast
    var users by remember { mutableStateOf<List<UserLite>>(emptyList()) }

    LaunchedEffect(myUid, displayRelationIds.toList()) {
        if (!myUid.isNullOrBlank()) {
            // proactively track block statuses for the users we are about to display
            VoiceRepo.trackBlockStatusesWith(displayRelationIds.toSet())
        }
    }

    val visibleUsers = remember(users, blockedEither) {
        users.filterNot { blockedEither.contains(it.uid) }
    }

    LaunchedEffect(displayRelationIds.toList()) {
        val idsList = displayRelationIds.toList()
        // immediate placeholders so ui reflects the document count while resolving
        users = idsList.map { id -> UserLite(id, "User", null, null) }
        if (idsList.isEmpty()) return@LaunchedEffect

        val resolved = try {
            fetchUsersLiteRobust(idsList)
        } catch (e: Exception) {
            Log.w("FollowRelations", "fetchUsersLiteRobust failed", e)
            emptyList<UserLite>()
        }

        // keep original order from relation ids fallback to placeholder when missing
        val resolvedMap = resolved.associateBy { it.uid }
        users = idsList.map { resolvedMap[it] ?: UserLite(it, "User", null, null) }
    }

    Scaffold(
        topBar = {
            val title = if (mode == RelationMode.FOLLOWING) "Following" else "Followers"
            VoiceTopAppBar(title = "$title (${visibleUsers.size})", onBack = onBack)
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(visibleUsers, key = { it.uid }) { u ->
                val iFollow = myFollowing.contains(u.uid)
                val isMe = myUid != null && u.uid == myUid
                UserRow(
                    user = u,
                    isMe = isMe,
                    following = iFollow,
                    onClick = { onOpenProfile(u.uid) },
                    onToggleFollow = {
                        if (blockedEither.contains(u.uid)) return@UserRow
                        val me = myUid ?: return@UserRow
                        scope.launch {
                            try {
                                if (iFollow) VoiceRepo.unfollow(me, u.uid)
                                else VoiceRepo.follow(me, u.uid)
                            } catch (e: Exception) {
                                Log.e("FollowRelations", "toggle follow failed", e)
                            }
                        }
                    }
                )
            }
        }
    }
}

/* ---------------- Helpers ---------------- */

private suspend fun fetchUsersLiteRobust(uids: List<String>): List<UserLite> = withContext(Dispatchers.IO) {
    if (uids.isEmpty()) return@withContext emptyList()
    val db = Firebase.firestore
    val outMap = mutableMapOf<String, UserLite>()

    // Try batch whereIn for chunks of up to 10 — it's faster and cheaper.
    uids.chunked(10).forEach { chunk ->
        try {
            val snap = db.collection("users")
                .whereIn(FieldPath.documentId(), chunk)
                .get().await()
            snap.documents.forEach { d ->
                val dto = d.toObject(UserDto::class.java)
                outMap[d.id] = UserLite(
                    uid = d.id,
                    displayName = dto?.displayName?.takeIf { !it.isNullOrBlank() } ?: "User",
                    handle = dto?.handle,
                    avatarUrl = dto?.avatarUrl
                )
            }
        } catch (e: Exception) {
            // Batch query failed (permissions, index, or other). We'll fall back to per-doc reads below.
            Log.w("FollowRelations", "batch whereIn failed for chunk, will fallback", e)
        }
    }

    // For any IDs still unresolved, fetch individually so a single failing doc doesn't block others.
    val unresolved = uids.filterNot { outMap.containsKey(it) }
    unresolved.forEach { id ->
        try {
            val d = db.collection("users").document(id).get().await()
            if (d.exists()) {
                val dto = d.toObject(UserDto::class.java)
                outMap[id] = UserLite(
                    uid = d.id,
                    displayName = dto?.displayName?.takeIf { !it.isNullOrBlank() } ?: "User",
                    handle = dto?.handle,
                    avatarUrl = dto?.avatarUrl
                )
            } else {
                outMap[id] = UserLite(id, "User", null, null)
            }
        } catch (e: Exception) {
            Log.w("FollowRelations", "fetch user $id failed", e)
            outMap[id] = UserLite(id, "User", null, null)
        }
    }

    // Return list preserving the input order
    uids.map { outMap[it] ?: UserLite(it, "User", null, null) }
}

@Composable
private fun UserRow(
    user: UserLite,
    isMe: Boolean,
    following: Boolean,
    onClick: () -> Unit,
    onToggleFollow: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            MaterialTheme.colorScheme.surface,
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.15f)
                        )
                    )
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Avatar
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center
            ) {
                if (!user.avatarUrl.isNullOrBlank()) {
                    SubcomposeAsyncImage(
                        model = user.avatarUrl,
                        contentDescription = "Avatar",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        loading = {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            }
                        },
                        error = {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    )
                } else {
                    Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }

            Spacer(Modifier.width(12.dp))

            // Name + handle
            Column(Modifier.weight(1f)) {
                Text(
                    text = user.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                user.handle?.let {
                    Text(
                        text = "@$it",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Follow / Following button (disabled for self)
            val label = if (following) "Following" else "Follow"
            val bg = if (following)
                MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
            else
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)

            FilledTonalButton(
                onClick = onToggleFollow,
                enabled = !isMe,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = bg,
                    contentColor = if (following) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) { Text(label) }
        }
    }
}