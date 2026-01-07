package com.example.voice.home.feed

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.example.voice.ads.NativeAdCard
import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.model.Memo
import com.example.voice.home.ui.MemoCard
import com.example.voice.util.normalizeHandle
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.launch

private sealed interface FollowingRow {
    data class MemoRow(val memo: Memo) : FollowingRow
    data class AdRow(val slot: Int) : FollowingRow
}

private fun interleaveAds(memos: List<Memo>, every: Int = 3): List<FollowingRow> {
    if (memos.isEmpty()) return emptyList()
    val out = ArrayList<FollowingRow>(memos.size + (memos.size / every))
    var slot = 0
    for (i in memos.indices) {
        out.add(FollowingRow.MemoRow(memos[i]))
        if ((i + 1) % every == 0) out.add(FollowingRow.AdRow(slot++))
    }
    return out
}

private fun ownerFromPath(storagePath: String?): String? {
    if (storagePath.isNullOrBlank()) return null
    val rx = Regex("^/?(?:.*/)?users/([^/]+)/memos/.*$")
    return rx.find(storagePath)?.groupValues?.getOrNull(1)
}

@Composable
fun FollowingFeed(
    refreshKey: Int = 0,
    blockedEitherUids: Set<String>,
    blockedByMeUids: Set<String>,
    searchQuery: String,
    isActiveId: (String) -> Boolean,
    progressOf: (String) -> Float,
    activePositionMs: () -> Long?,
    activeDurationMs: () -> Long?,
    activePlaybackSpeed: () -> Float,
    onSetPlaybackSpeed: (Float) -> Unit,
    isPlayingActive: () -> Boolean,
    onPlayPause: (Memo) -> Unit,
    onSeek: (Memo, Long) -> Unit,
    onToggleLike: (memoId: String, want: Boolean) -> Unit,
    onToggleFollow: (authorUid: String, want: Boolean) -> Unit,
    onAvatarClick: (String) -> Unit,
    onReport: (memoId: String, ownerUid: String?, reason: String, message: String) -> Unit,
    onOpenComments: (memoId: String) -> Unit,
) {
    val auth = rememberViewerAuth(providedUid = null, refreshKey = refreshKey)
    val myUid = auth.uid

    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    // 1) Live follow set
    val following = remember { mutableStateListOf<String>() }
    var regFollowing: ListenerRegistration? by remember { mutableStateOf(null) }
    var hasFollowingSnapshot by remember(refreshKey) { mutableStateOf(false) }

    DisposableEffect(myUid, refreshKey) {
        following.clear()
        hasFollowingSnapshot = false
        regFollowing?.remove()
        if (myUid != null) {
            regFollowing = VoiceRepo.listenUserFollowing(myUid) { ids ->
                hasFollowingSnapshot = true
                following.clear()
                following.addAll(ids)
            }
        }
        onDispose { regFollowing?.remove() }
    }

    // 2) Memos listeners
    val db = Firebase.firestore
    val memosById = remember { mutableStateMapOf<String, Memo>() }
    var chunkRegs by remember { mutableStateOf<List<ListenerRegistration>>(emptyList()) }

    var regPublic: ListenerRegistration? by remember { mutableStateOf(null) }
    val publicBuffer = remember { mutableStateMapOf<String, Memo>() }

    val optimisticLikeCounts = remember { mutableStateMapOf<String, Int>() }

    fun clearAllMemoListeners() {
        chunkRegs.forEach { runCatching { it.remove() } }
        chunkRegs = emptyList()
        regPublic?.remove(); regPublic = null
        memosById.clear()
        publicBuffer.clear()
    }

    DisposableEffect(myUid, following.toList(), refreshKey) {
        clearAllMemoListeners()

        // don’t attach memo listeners until we are authed and have follow snapshot
        if (myUid == null || !hasFollowingSnapshot) {
            onDispose { clearAllMemoListeners() }
            return@DisposableEffect onDispose { clearAllMemoListeners() }
        }

        val chunks = following.chunked(10)
        chunkRegs = chunks.map { chunk ->
            db.collection("memos")
                .whereEqualTo("visibility", "public")
                .whereIn("userUid", chunk)
                .addSnapshotListener { snap, _ ->
                    if (snap != null) {
                        for (d in snap.documentChanges) {
                            optimisticLikeCounts.remove(d.document.id)
                            val dto = d.document.toObject(com.example.voice.home.data.MemoDto::class.java)

                            val minutesAgo = dto.createdAt?.let {
                                val nowMs = System.currentTimeMillis()
                                val then = it.toDate().time
                                kotlin.math.max(0, ((nowMs - then) / 60000L).toInt())
                            } ?: Int.MAX_VALUE

                            val m = Memo(
                                id = d.document.id,
                                ownerUid = dto.userUid ?: ownerFromPath(dto.storagePath),
                                handle = normalizeHandle(dto.handle) ?: "user",
                                displayName = dto.displayName ?: "Unknown",
                                title = dto.title ?: "(untitled)",
                                description = dto.description,
                                minutesAgo = minutesAgo,
                                durationSec = ((dto.durationSec ?: 60L).toInt()).coerceAtLeast(1),
                                accent = run {
                                    val hex = (dto.accentHex ?: "#7C83FD").removePrefix("#")
                                    val argb = when (hex.length) {
                                        6 -> 0xFF000000.toInt() or hex.toInt(16)
                                        8 -> hex.toLong(16).toInt()
                                        else -> 0xFF7C83FD.toInt()
                                    }
                                    androidx.compose.ui.graphics.Color(
                                        (argb ushr 16 and 0xFF) / 255f,
                                        (argb ushr 8 and 0xFF) / 255f,
                                        (argb and 0xFF) / 255f,
                                        (argb ushr 24 and 0xFF) / 255f
                                    )
                                },
                                likes = (dto.likes ?: 0L).toInt().coerceAtLeast(0),
                                createdAt = dto.createdAt,
                                audioUrl = dto.audioUrl,
                                storagePath = dto.storagePath
                            )
                            memosById[m.id] = m
                        }
                    }
                }
        }

        // fallback public for legacy docs
        regPublic = VoiceRepo.listenPublicMemos { list ->
            publicBuffer.clear()
            val followed = following.toSet()
            list.forEach { m ->
                optimisticLikeCounts.remove(m.id)
                val owner = m.ownerUid ?: ownerFromPath(m.storagePath)
                if (owner != null && owner in followed) {
                    publicBuffer[m.id] = if (m.ownerUid == null) m.copy(ownerUid = owner) else m
                }
            }
        }

        onDispose { clearAllMemoListeners() }
    }

    // 3) Likes
    val liked = remember { mutableStateMapOf<String, Boolean>() }
    var regLikes: ListenerRegistration? by remember { mutableStateOf(null) }
    DisposableEffect(myUid) {
        liked.clear(); regLikes?.remove()
        if (myUid != null) {
            regLikes = VoiceRepo.listenUserLikes(myUid) { set ->
                liked.clear()
                set.forEach { liked[it] = true }
            }
        }
        onDispose { regLikes?.remove() }
    }

    // 4) Build display
    val q = searchQuery.trim()
    val qHandle = q.removePrefix("@").trim()

    val display = remember(memosById.toMap(), publicBuffer.toMap(), q, blockedEitherUids, myUid, following.toList(), hasFollowingSnapshot) {
        val union = (memosById.values + publicBuffer.values)
            .filterNot { m ->
                val owner = m.ownerUid ?: ownerFromPath(m.storagePath)
                owner != null && owner in blockedEitherUids
            }
            .distinctBy { it.id }

        val searched = if (q.isEmpty()) union else union.filter {
            it.title.contains(q, true) ||
                it.displayName.contains(q, true) ||
                it.handle.contains(qHandle, true) ||
                ("@" + it.handle).contains(q, true)
        }

        searched.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
    }

    LaunchedEffect(display) {
        VoiceRepo.trackBlockStatusesWith(display.mapNotNull { it.ownerUid })
    }

    // 5) UI
    val showSkeletons =
        auth.isLoading || (myUid != null && !hasFollowingSnapshot) // <- key fix: skeletons while follow list is still loading

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    ) {
        when {
            auth.hasFailed -> {
                item { Text("Couldn’t sign in. Check network and try again.") }
            }

            showSkeletons -> {
                items(
                    items = List(6) { it },
                    key = { "sk-$it" }
                ) {
                    MemoSkeletonCard()
                }
            }

            display.isEmpty() -> {
                val msg = when {
                    following.isEmpty() -> "You’re not following anyone yet"
                    else -> "No posts from people you follow yet"
                }
                item { Text(msg) }
            }

            else -> {
                val rows = interleaveAds(display, every = 3)
                items(
                    items = rows,
                    key = {
                        when (it) {
                            is FollowingRow.MemoRow -> it.memo.id
                            is FollowingRow.AdRow -> "ad-${it.slot}"
                        }
                    }
                ) { row ->
                    when (row) {
                        is FollowingRow.MemoRow -> {
                            val memo = row.memo
                            val isActive = isActiveId(memo.id)
                            val isPlaying = isPlayingActive()
                            val likeNow = liked[memo.id] == true
                            val likeCount = optimisticLikeCounts[memo.id] ?: memo.likes
                            val authorUid = memo.ownerUid ?: ownerFromPath(memo.storagePath)

                            val viewerUid = myUid
                            val canBlock = viewerUid != null && authorUid != null && authorUid != viewerUid
                            val isBlocked = authorUid != null && blockedByMeUids.contains(authorUid)
                            val onToggleBlockFn: ((Boolean) -> Unit)? = if (canBlock) {
                                { wantBlock ->
                                    scope.launch {
                                        runCatching {
                                            if (wantBlock) VoiceRepo.block(viewerUid!!, authorUid!!)
                                            else VoiceRepo.unblock(viewerUid!!, authorUid!!)
                                        }
                                    }
                                }
                            } else null

                            val isEitherBlocked = authorUid != null && blockedEitherUids.contains(authorUid)
                            val showFollow = (myUid != null && authorUid != null && authorUid != myUid && !isEitherBlocked)
                            val isFollowingAuthor = authorUid != null && following.contains(authorUid)

                            MemoCard(
                                memo = memo,
                                isActive = isActive,
                                progress = if (isActive) progressOf(memo.id) else 0f,
                                activePositionMs = if (isActive) activePositionMs() else null,
                                activeDurationMs = if (isActive) activeDurationMs() else null,
                                isPlaying = if (isActive) isPlaying else false,
                                liked = likeNow,
                                likeCount = likeCount,
                                onToggleLike = {
                                    val a = authorUid
                                    if (a != null && blockedEitherUids.contains(a)) return@MemoCard
                                    val want = !likeNow
                                    val currentCount = optimisticLikeCounts[memo.id] ?: memo.likes
                                    optimisticLikeCounts[memo.id] = if (want) currentCount + 1 else currentCount - 1
                                    if (want) liked[memo.id] = true else liked.remove(memo.id)
                                    onToggleLike(memo.id, want)
                                },
                                onPlayPause = { onPlayPause(memo) },
                                onSeek = { ms -> onSeek(memo, ms) },
                                playbackSpeed = activePlaybackSpeed(),
                                onSetPlaybackSpeed = onSetPlaybackSpeed,
                                isFollowing = isFollowingAuthor,
                                showFollow = showFollow,
                                onToggleFollow = if (showFollow) {
                                    { want ->
                                        val a = authorUid ?: return@MemoCard
                                        if (blockedEitherUids.contains(a)) return@MemoCard
                                        if (want) { if (!following.contains(a)) following.add(a) }
                                        else { following.remove(a) }
                                        onToggleFollow(a, want)
                                    }
                                } else null,
                                onAvatarClick = { authorUid?.let(onAvatarClick) },
                                onOpenComments = {
                                    val a = authorUid
                                    if (a != null && blockedEitherUids.contains(a)) return@MemoCard
                                    onOpenComments(memo.id)
                                },
                                onReport = { reason, message ->
                                    val a = authorUid
                                    if (a != null && blockedEitherUids.contains(a)) return@MemoCard
                                    onReport(memo.id, a, reason, message)
                                },
                                canReport = myUid != null && authorUid != myUid,
                                canBlock = canBlock,
                                blocked = isBlocked,
                                onToggleBlock = onToggleBlockFn
                            )
                        }

                        is FollowingRow.AdRow -> {
                            NativeAdCard(
                                slotKey = "following-${row.slot}",
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}