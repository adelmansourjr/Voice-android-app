package com.example.voice.settings

import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.* // ktlint-disable no-wildcard-imports
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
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
import com.example.voice.profile.UserDto
import com.example.voice.ui.components.VoiceTopAppBar
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

private data class BlockedUserLite(
    val uid: String,
    val displayName: String,
    val handle: String?,
    val avatarUrl: String?
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BlockedUsersScreen(
    onBack: () -> Unit = {},
    onOpenProfile: (String) -> Unit = {}
) {
    val scope = rememberCoroutineScope()

    var myUid by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { myUid = VoiceRepo.ensureAnonSignIn() }

    // live set of blocked uids which is the source of truth
    val blockedIds = remember { mutableStateListOf<String>() }
    // sticky display list keep shown until user leaves this screen
    // this preserves row visibility after local unblock until re entry
    val displayIds = remember { mutableStateListOf<String>() }
    DisposableEffect(myUid) {
        val uid = myUid ?: return@DisposableEffect onDispose { }
        var reg: ListenerRegistration? = null
        reg = VoiceRepo.listenBlockedUids(uid) { set ->
            // update the live source of truth
            blockedIds.apply {
                clear()
                addAll(set)
            }

            // only add new ids to the sticky display list do not remove while screen alive
            for (id in set) {
                if (!displayIds.contains(id)) displayIds.add(id)
            }
        }
        onDispose { try { reg?.remove() } catch (_: Exception) {} }
    }

    var users by remember { mutableStateOf<List<BlockedUserLite>>(emptyList()) }
    // resolve lite user profiles for display ids in background
    LaunchedEffect(displayIds.toList()) {
        val ids = displayIds.toList()
        // populate immediate placeholders so ui shows count quickly
        users = ids.map { BlockedUserLite(it, "User", null, null) }
        if (ids.isEmpty()) return@LaunchedEffect

        val resolved = try {
            fetchBlockedUsersLite(ids)
        } catch (e: Exception) {
            Log.w("BlockedUsers", "fetchBlockedUsersLite failed", e)
            emptyList()
        }
        val map = resolved.associateBy { it.uid }
        users = ids.map { map[it] ?: BlockedUserLite(it, "User", null, null) }
    }

    val currentlyBlocked = remember(blockedIds.toList()) { blockedIds.toSet() }

    // scaffold with top bar showing count of blocked users
    Scaffold(
        topBar = {
            VoiceTopAppBar(title = "Blocked users (${blockedIds.size})", onBack = onBack)
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (users.isEmpty()) {
                item {
                    Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                        Box(Modifier.padding(16.dp), contentAlignment = Alignment.Center) {
                            Text("No blocked users.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            } else {
                items(users, key = { it.uid }) { u ->
                    BlockedUserRow(
                        user = u,
                        isCurrentlyBlocked = currentlyBlocked.contains(u.uid),
                        onOpenProfile = { onOpenProfile(u.uid) },
                        onUnblock = {
                            val uid = myUid ?: return@BlockedUserRow
                            scope.launch {
                                runCatching { VoiceRepo.unblock(uid, u.uid) }
                                    .onFailure { Log.w("BlockedUsers", "unblock failed", it) }
                            }
                        },
                        onBlock = {
                            val uid = myUid ?: return@BlockedUserRow
                            scope.launch {
                                runCatching { VoiceRepo.block(uid, u.uid) }
                                    .onFailure { Log.w("BlockedUsers", "block failed", it) }
                            }
                        }
                    )
                }
            }
        }
    }
}

// fetch light user profiles for blocked uids
// strategy
// - try batch whereIn queries in chunks of 10 for efficiency
// - fall back to per document reads for unresolved ids to avoid blocking the whole set
private suspend fun fetchBlockedUsersLite(uids: List<String>): List<BlockedUserLite> = withContext(Dispatchers.IO) {
    if (uids.isEmpty()) return@withContext emptyList()
    val db = Firebase.firestore
    val outMap = mutableMapOf<String, BlockedUserLite>()

    uids.chunked(10).forEach { chunk ->
        try {
            val snap = db.collection("users")
                .whereIn(FieldPath.documentId(), chunk)
                .get().await()
            snap.documents.forEach { d ->
                val dto = d.toObject(UserDto::class.java)
                outMap[d.id] = BlockedUserLite(
                    uid = d.id,
                    displayName = dto?.displayName?.takeIf { it.isNotBlank() } ?: "User",
                    handle = dto?.handle,
                    avatarUrl = dto?.avatarUrl
                )
            }
        } catch (e: Exception) {
            // batch query failed for this chunk continue and fallback to per doc reads later
            Log.w("BlockedUsers", "batch whereIn failed for chunk, will fallback", e)
        }
    }

    // resolve any remaining ids individually so a single permission error does not block others
    val unresolved = uids.filterNot { outMap.containsKey(it) }
    unresolved.forEach { id ->
        try {
            val d = db.collection("users").document(id).get().await()
            if (d.exists()) {
                val dto = d.toObject(UserDto::class.java)
                outMap[id] = BlockedUserLite(
                    uid = d.id,
                    displayName = dto?.displayName?.takeIf { it.isNotBlank() } ?: "User",
                    handle = dto?.handle,
                    avatarUrl = dto?.avatarUrl
                )
            } else {
                outMap[id] = BlockedUserLite(id, "User", null, null)
            }
        } catch (e: Exception) {
            // per doc read failed record placeholder so ui can still display id
            Log.w("BlockedUsers", "fetch user $id failed", e)
            outMap[id] = BlockedUserLite(id, "User", null, null)
        }
    }

    uids.map { outMap[it] ?: BlockedUserLite(it, "User", null, null) }
}

@Composable
private fun BlockedUserRow(
    user: BlockedUserLite,
    isCurrentlyBlocked: Boolean,
    onOpenProfile: () -> Unit,
    onUnblock: () -> Unit,
    onBlock: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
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
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clickable(onClick = onOpenProfile),
                verticalAlignment = Alignment.CenterVertically
            ) {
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
                                Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            },
                            error = {
                                Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            }
                        )
                    } else {
                        Icon(Icons.Filled.Person, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    }
                }

                Spacer(Modifier.width(12.dp))

                Column {
                    Text(user.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    user.handle?.takeIf { it.isNotBlank() }?.let { h ->
                        Text(
                            text = if (h.startsWith("@")) h else "@$h",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (isCurrentlyBlocked) {
                TextButton(onClick = onUnblock) { Text("Unblock") }
            } else {
                TextButton(onClick = onBlock) { Text("Block") }
            }
        }
    }
}
