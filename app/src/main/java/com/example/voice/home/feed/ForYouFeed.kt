// file: app/src/main/java/com/example/voice/home/feed/ForYouFeed.kt
package com.example.voice.home.feed

import android.util.Log
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.voice.ads.NativeAdCard
import com.example.voice.home.data.MemoDto
import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.model.Memo
import com.example.voice.home.ui.MemoCard
import com.example.voice.util.normalizeHandle
import com.google.firebase.auth.ktx.auth
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.QuerySnapshot
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max

private const val TAG = "ForYouFeed"

/* -------------------- rows -------------------- */

private sealed interface ForYouRow {
    data class MemoRow(val memo: Memo) : ForYouRow
    data class AdRow(val slot: Int) : ForYouRow
    data class SkeletonRow(val slot: Int) : ForYouRow
}

private fun interleaveAds(rows: List<ForYouRow>, every: Int = 3): List<ForYouRow> {
    if (rows.isEmpty()) return emptyList()
    val out = ArrayList<ForYouRow>(rows.size + (rows.size / every))
    var slot = 0
    var memoCount = 0
    for (r in rows) {
        out.add(r)
        if (r is ForYouRow.MemoRow) {
            memoCount++
            if (memoCount % every == 0) out.add(ForYouRow.AdRow(slot++))
        }
    }
    return out
}

/* -------------------- tiny helpers (local) -------------------- */

private fun ownerFromPath(storagePath: String?): String? {
    if (storagePath.isNullOrBlank()) return null
    val rx = Regex("^/?(?:.*/)?users/([^/]+)/memos/.*$")
    return rx.find(storagePath)?.groupValues?.getOrNull(1)
}

private fun accentFromHex(hexAny: String?): Color {
    val hex = (hexAny ?: "#7C83FD").removePrefix("#")
    val argb = when (hex.length) {
        6 -> 0xFF000000.toInt() or hex.toInt(16)
        8 -> hex.toLong(16).toInt()
        else -> 0xFF7C83FD.toInt()
    }
    return Color(
        (argb ushr 16 and 0xFF) / 255f,
        (argb ushr 8 and 0xFF) / 255f,
        (argb and 0xFF) / 255f,
        (argb ushr 24 and 0xFF) / 255f
    )
}

private fun MemoDto.toMemo(docId: String): Memo {
    val minutesAgo = createdAt?.let {
        val nowMs = System.currentTimeMillis()
        val then = it.toDate().time
        max(0, ((nowMs - then) / 60000L).toInt())
    } ?: Int.MAX_VALUE

    val owner = userUid ?: ownerFromPath(storagePath)

    return Memo(
        id = docId,
        ownerUid = owner,
        handle = normalizeHandle(handle) ?: "user",
        displayName = displayName ?: "Unknown",
        title = title ?: "(untitled)",
        description = description,
        minutesAgo = minutesAgo,
        durationSec = ((durationSec ?: 60L).toInt()).coerceAtLeast(1),
        accent = accentFromHex(accentHex),
        likes = (likes ?: 0L).toInt().coerceAtLeast(0),
        createdAt = createdAt,
        audioUrl = audioUrl,
        storagePath = storagePath
    )
}

/* -------------------- local skeleton (no extra file) -------------------- */

@Composable
private fun MemoSkeletonCardLocal(modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "memo_skeleton_local")
    val phase by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100),
            repeatMode = RepeatMode.Reverse
        ),
        label = "phase"
    )

    val base = 0.16f + (phase * 0.10f)
    val shape = RoundedCornerShape(14.dp)

    Card(
        modifier = modifier.padding(vertical = 6.dp),
        colors = CardDefaults.cardColors()
    ) {
        val brush = Brush.linearGradient(
            listOf(
                Color.Black.copy(alpha = base),
                Color.Black.copy(alpha = base * 0.55f),
                Color.Black.copy(alpha = base)
            )
        )

        Column(Modifier.padding(14.dp)) {
            Spacer(
                modifier = Modifier
                    .height(74.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(brush)
            )

            Spacer(modifier = Modifier.height(12.dp))

            Spacer(
                modifier = Modifier
                    .height(14.dp)
                    .width(210.dp)
                    .clip(shape)
                    .background(brush)
            )

            Spacer(modifier = Modifier.height(10.dp))

            Spacer(
                modifier = Modifier
                    .height(12.dp)
                    .width(160.dp)
                    .clip(shape)
                    .background(brush)
            )
        }
    }
}

/* -------------------- local auth (no extra file) -------------------- */

private data class LocalAuthState(
    val uid: String?,
    val isLoading: Boolean,
    val hasFailed: Boolean
)

@Composable
private fun rememberViewerAuthLocal(
    providedUid: String?,
    refreshKey: Int
): LocalAuthState {
    var uid by remember(providedUid, refreshKey) { mutableStateOf(providedUid) }
    var isLoading by remember(providedUid, refreshKey) { mutableStateOf(providedUid == null) }
    var hasFailed by remember(providedUid, refreshKey) { mutableStateOf(false) }

    LaunchedEffect(providedUid, refreshKey) {
        if (providedUid != null) {
            uid = providedUid
            isLoading = false
            hasFailed = false
            return@LaunchedEffect
        }

        isLoading = true
        hasFailed = false

        Firebase.auth.currentUser?.uid?.let {
            uid = it
            isLoading = false
            return@LaunchedEffect
        }

        var tries = 0
        while (tries < 4) {
            val got = runCatching { Firebase.auth.signInAnonymously().await().user?.uid }.getOrNull()
            if (!got.isNullOrBlank()) {
                uid = got
                isLoading = false
                return@LaunchedEffect
            }
            tries++
            delay(350L)
        }

        uid = null
        isLoading = false
        hasFailed = true
    }

    return LocalAuthState(uid = uid, isLoading = isLoading, hasFailed = hasFailed)
}

/* -------------------- merged public listener (RULES-SAFE + MY MEMOS) -------------------- */

private class CompositeReg(private val regs: List<ListenerRegistration>) : ListenerRegistration {
    override fun remove() {
        regs.forEach { runCatching { it.remove() } }
    }
}

private fun listenPublicMemosMergedLocal(
    myUid: String,
    limit: Long = 80,
    onUpdate: (List<Memo>) -> Unit,
    onError: (Throwable) -> Unit
): ListenerRegistration {
    val db = Firebase.firestore

    val bucketPublic = LinkedHashMap<String, Memo>(256)
    val bucketNull = LinkedHashMap<String, Memo>(256)
    val bucketMine = LinkedHashMap<String, Memo>(256)

    fun fillBucket(tag: String, target: MutableMap<String, Memo>, snap: QuerySnapshot?) {
        target.clear()
        val docs = snap?.documents.orEmpty()
        Log.d(TAG, "bucket[$tag] docs=${docs.size}")
        docs.forEach { doc ->
            val dto = runCatching { doc.toObject(MemoDto::class.java) }.getOrNull() ?: return@forEach
            target[doc.id] = dto.toMemo(doc.id)
        }
    }

    fun publish() {
        val merged = LinkedHashMap<String, Memo>(bucketPublic.size + bucketNull.size + bucketMine.size + 32)
        for ((k, v) in bucketPublic) merged[k] = v
        for ((k, v) in bucketNull) merged[k] = v
        for ((k, v) in bucketMine) merged[k] = v

        val out = merged.values
            .distinctBy { it.id }
            .sortedByDescending { it.createdAt?.toDate()?.time ?: 0L }
            .take(limit.toInt())

        Log.d(TAG, "publish merged=${merged.size} out=${out.size}")
        onUpdate(out)
    }

    val regPublic = db.collection("memos")
        .whereEqualTo("visibility", "public")
        .limit(limit)
        .addSnapshotListener { snap, err ->
            if (err != null) {
                Log.w(TAG, "public bucket failed: ${err.message}")
                onError(err)
                return@addSnapshotListener
            }
            fillBucket("public", bucketPublic, snap)
            publish()
        }

    val regNull = db.collection("memos")
        .whereEqualTo("visibility", null)
        .limit(limit)
        .addSnapshotListener { snap, err ->
            if (err != null) {
                Log.w(TAG, "null bucket failed: ${err.message}")
                onError(err)
                return@addSnapshotListener
            }
            fillBucket("null", bucketNull, snap)
            publish()
        }

    val regMine = db.collection("memos")
        .whereEqualTo("userUid", myUid)
        .limit(limit)
        .addSnapshotListener { snap, err ->
            if (err != null) {
                Log.w(TAG, "mine bucket failed: ${err.message}")
                onError(err)
                return@addSnapshotListener
            }
            fillBucket("mine", bucketMine, snap)
            publish()
        }

    return CompositeReg(listOf(regPublic, regNull, regMine))
}

/* -------------------- ForYouFeed -------------------- */

@Composable
fun ForYouFeed(
    uid: String?,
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
    val auth = rememberViewerAuthLocal(providedUid = uid, refreshKey = refreshKey)
    val effectiveUid = auth.uid

    val memos = remember { mutableStateListOf<Memo>() }
    val feed = remember { mutableStateListOf<Memo>() }
    val reserve = remember { mutableStateListOf<Memo>() }

    val shownIds = remember { HashSet<String>(2048) }
    val recentlyShown = remember { ArrayDeque<String>(96) }

    fun markRecentlyShown(id: String) {
        if (recentlyShown.contains(id)) return
        recentlyShown.addLast(id)
        while (recentlyShown.size > 80) recentlyShown.removeFirst()
    }

    val liked = remember { mutableStateMapOf<String, Boolean>() }
    val following = remember { mutableStateListOf<String>() }
    val optimisticLikeCounts = remember { mutableStateMapOf<String, Int>() }

    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var regMemos: ListenerRegistration? by remember { mutableStateOf(null) }
    var regLikes: ListenerRegistration? by remember { mutableStateOf(null) }
    var regFollowing: ListenerRegistration? by remember { mutableStateOf(null) }

    var publicVersion by remember { mutableStateOf(0) }
    var lastFillAtMs by remember { mutableStateOf(0L) }
    var nextRevealAtMemoIndex by remember { mutableStateOf(3) }

    // ✅ Refresh shuffle seed (changes ONLY on refreshKey)
    var refreshSeed by remember { mutableStateOf(System.currentTimeMillis()) }

    // ✅ Personalization seed (changes on interactions; affects *new reserve* generation)
    var personalSeed by remember { mutableStateOf(refreshSeed) }

    var hasPublicSnapshot by remember { mutableStateOf(false) }
    var timedOut by remember(refreshKey) { mutableStateOf(false) }
    var lastLoadError by remember { mutableStateOf<String?>(null) }

    val q = searchQuery.trim()
    val qHandle = q.removePrefix("@").trim()

    // Local interaction history (in-session personalization)
    val interactions = remember { ArrayDeque<ForYouAlgo.InteractionEvent>(72) }
    var interactionsVersion by remember { mutableStateOf(0) }

    // Token cache (huge perf win): algorithm accepts tokenProvider lambda
    val tokenCache = remember { HashMap<String, Set<String>>(256) }
    fun tokensFor(m: Memo): Set<String> {
        return tokenCache[m.id] ?: run {
            val t = ForYouAlgo.tokensForMemo(m)
            tokenCache[m.id] = t
            t
        }
    }

    fun pushInteraction(type: ForYouAlgo.InteractionType, memoId: String?, authorUid: String?) {
        val now = System.currentTimeMillis()

        // ✅ prevent SEEK spam if MemoCard calls onSeek frequently
        if (type == ForYouAlgo.InteractionType.SEEK) {
            val last = interactions.lastOrNull()
            if (last != null && last.type == ForYouAlgo.InteractionType.SEEK && last.memoId == memoId && now - last.atMs < 2000L) {
                return
            }
        }

        interactions.addLast(ForYouAlgo.InteractionEvent(type, memoId, authorUid, now))
        while (interactions.size > 60) interactions.removeFirst()
        interactionsVersion++

        // Changes future reserve ordering without reshuffling already-visible items
        personalSeed =
            personalSeed * 33L +
                    (type.ordinal * 9973L) +
                    (memoId?.hashCode()?.toLong() ?: 7L) +
                    now
    }

    /* -------------------- Refresh behavior (shuffle on refreshKey) -------------------- */

    LaunchedEffect(refreshKey) {
        if (q.isNotEmpty()) return@LaunchedEffect

        val now = System.currentTimeMillis()
        refreshSeed = now
        personalSeed = now

        // Clear discovery state so we regenerate from updated signals
        feed.clear()
        reserve.clear()
        shownIds.clear()
        recentlyShown.clear()
        nextRevealAtMemoIndex = 3
        lastFillAtMs = 0L

        // keep interactions; they represent session intent
        interactionsVersion++

        // force prime even if memos didn’t change
        publicVersion++
    }

    /* -------------------- Listener attach -------------------- */

    DisposableEffect(effectiveUid, refreshKey) {
        regMemos?.remove()

        timedOut = false
        lastLoadError = null
        if (memos.isNotEmpty()) hasPublicSnapshot = true

        if (effectiveUid == null) {
            onDispose { regMemos?.remove() }
            return@DisposableEffect onDispose { regMemos?.remove() }
        }

        Log.d(TAG, "attach feed listener uid=$effectiveUid refreshKey=$refreshKey")

        regMemos = listenPublicMemosMergedLocal(
            myUid = effectiveUid,
            limit = 80,
            onUpdate = { list ->
                hasPublicSnapshot = true
                timedOut = false
                lastLoadError = null

                list.forEach { optimisticLikeCounts.remove(it.id) }
                memos.clear()
                memos.addAll(list.distinctBy { it.id })

                // memo pool changed => regenerate reserve when needed
                publicVersion++
            },
            onError = { err ->
                lastLoadError = err.message ?: err::class.java.simpleName
            }
        )

        onDispose { regMemos?.remove() }
    }

    /* -------------------- likes + following listeners -------------------- */

    DisposableEffect(effectiveUid) {
        regLikes?.remove(); liked.clear()
        regFollowing?.remove(); following.clear()

        if (effectiveUid != null) {
            regLikes = VoiceRepo.listenUserLikes(effectiveUid) { set ->
                liked.clear()
                set.forEach { liked[it] = true }
                interactionsVersion++
            }
            regFollowing = VoiceRepo.listenUserFollowing(effectiveUid) { set ->
                following.clear()
                following.addAll(set)
                interactionsVersion++
            }
        }
        onDispose { regLikes?.remove(); regFollowing?.remove() }
    }

    /* -------------------- watchdog -------------------- */

    LaunchedEffect(effectiveUid, refreshKey) {
        timedOut = false
        if (effectiveUid == null) return@LaunchedEffect

        val start = System.currentTimeMillis()
        while (!hasPublicSnapshot && System.currentTimeMillis() - start < 8500L) {
            delay(250L)
        }
        if (!hasPublicSnapshot) timedOut = true
    }

    /* -------------------- visibility pool (blocking fail-safe) -------------------- */

    val visiblePool: List<Memo> by remember(publicVersion, blockedEitherUids) {
        derivedStateOf<List<Memo>> {
            val src = memos.toList()
            if (blockedEitherUids.isEmpty()) return@derivedStateOf src

            val filtered = src.filterNot { it.ownerUid != null && it.ownerUid in blockedEitherUids }
            if (filtered.isEmpty() && src.isNotEmpty()) src else filtered
        }
    }

    fun syncVisibleItemsFromPool() {
        if (feed.isEmpty() && reserve.isEmpty()) return
        val byId = HashMap<String, Memo>(visiblePool.size * 2)
        visiblePool.forEach { byId[it.id] = it }

        var i = 0
        while (i < feed.size) {
            val cur = feed[i]
            val next = byId[cur.id]
            if (next == null) feed.removeAt(i)
            else {
                if (next != cur) feed[i] = next
                i++
            }
        }

        i = 0
        while (i < reserve.size) {
            val cur = reserve[i]
            val next = byId[cur.id]
            if (next == null) reserve.removeAt(i)
            else {
                if (next != cur) reserve[i] = next
                i++
            }
        }
    }

    fun cooldownSet(): Set<String> = recentlyShown.toHashSet()

    fun recentAuthorCounts(window: Int = 10): Map<String, Int> {
        if (feed.isEmpty()) return emptyMap()
        val out = HashMap<String, Int>(16)
        val slice = feed.asReversed().take(window)
        for (m in slice) {
            val a = m.ownerUid ?: continue
            out[a] = (out[a] ?: 0) + 1
        }
        return out
    }

    /**
     * ✅ Key behavior:
     * - Reserve acts like a “cache” (~12 items).
     * - Interactions update `personalSeed` and the signals (likes/follows/interactions list).
     * - We DO NOT reshuffle already visible feed rows.
     * - But the NEXT reserve refill will use the newest signals.
     * - On refreshKey, we clear and regenerate.
     */
    fun refillReserve(targetReserve: Int) {
        if (q.isNotEmpty()) return
        if (visiblePool.isEmpty()) return

        val now = System.currentTimeMillis()
        if (now - lastFillAtMs < 350L) return
        lastFillAtMs = now

        val ranked = ForYouAlgo.rankForYou(
            ForYouAlgo.RankArgs(
                memos = visiblePool,
                myUid = effectiveUid,
                followingUids = following.toSet(),
                likedMemoIds = liked.keys.toSet(),
                interactions = interactions.toList(),
                nowMs = now,
                seed = personalSeed,
                cooldownMemoIds = cooldownSet(),
                recentAuthorCounts = recentAuthorCounts(10),
                tokenProvider = ::tokensFor
            )
        )

        var added = 0
        for (m in ranked) {
            if (reserve.size >= targetReserve) break
            if (shownIds.contains(m.id)) continue
            shownIds.add(m.id)
            reserve.add(m)
            added++
        }

        // soft reset if we exhausted everything (keep what’s already in feed)
        if (reserve.size < targetReserve && added == 0 && shownIds.size >= visiblePool.size) {
            val keep = HashSet<String>(feed.size + 8)
            feed.forEach { keep.add(it.id) }
            shownIds.clear()
            shownIds.addAll(keep)
            reserve.clear()

            personalSeed += 1337L

            val ranked2 = ForYouAlgo.rankForYou(
                ForYouAlgo.RankArgs(
                    memos = visiblePool,
                    myUid = effectiveUid,
                    followingUids = following.toSet(),
                    likedMemoIds = liked.keys.toSet(),
                    interactions = interactions.toList(),
                    nowMs = now,
                    seed = personalSeed,
                    cooldownMemoIds = cooldownSet(),
                    recentAuthorCounts = recentAuthorCounts(10),
                    tokenProvider = ::tokensFor
                )
            )

            for (m in ranked2) {
                if (reserve.size >= targetReserve) break
                if (shownIds.contains(m.id)) continue
                shownIds.add(m.id)
                reserve.add(m)
            }
        }
    }

    fun ensurePrimed() {
        if (q.isNotEmpty()) return
        if (feed.isNotEmpty()) return
        if (visiblePool.isEmpty()) return

        refillReserve(targetReserve = 18)

        var moved = 0
        while (moved < 6 && reserve.isNotEmpty()) {
            val m = reserve.removeAt(0)
            feed.add(m)
            markRecentlyShown(m.id)
            moved++
        }

        refillReserve(targetReserve = 12)
    }

    fun ensureReserveMinimum(minReserve: Int = 12) {
        if (q.isNotEmpty()) return
        if (reserve.size >= minReserve) return
        refillReserve(targetReserve = minReserve)
    }

    fun revealNextChunk(chunkSize: Int = 6) {
        if (q.isNotEmpty()) return
        ensureReserveMinimum(12)

        var moved = 0
        while (moved < chunkSize && reserve.isNotEmpty()) {
            val m = reserve.removeAt(0)
            feed.add(m)
            markRecentlyShown(m.id)
            moved++
        }

        ensureReserveMinimum(12)
    }

    // Prime on data changes
    LaunchedEffect(publicVersion, blockedEitherUids, q) {
        if (q.isNotEmpty()) return@LaunchedEffect
        syncVisibleItemsFromPool()
        ensurePrimed()
        ensureReserveMinimum(12)
    }

    // refill future items after interaction changes but never reshuffle already shown feed items
    LaunchedEffect(interactionsVersion) {
        if (q.isNotEmpty()) return@LaunchedEffect
        if (!hasPublicSnapshot) return@LaunchedEffect
        if (visiblePool.isEmpty()) return@LaunchedEffect
        if (reserve.size < 12) refillReserve(targetReserve = 12)
    }

    val discoveryRows: List<ForYouRow> by remember {
        derivedStateOf<List<ForYouRow>> {
            val base: List<ForYouRow> = feed.toList()
                .distinctBy { it.id }
                .map<Memo, ForYouRow> { ForYouRow.MemoRow(it) }

            if (base.isNotEmpty()) interleaveAds(base, every = 3) else emptyList()
        }
    }

    val showEmptyMessage: Boolean by remember {
        derivedStateOf {
            q.isEmpty() && hasPublicSnapshot && visiblePool.isEmpty() && discoveryRows.isEmpty()
        }
    }

    val seenMemoCount: Int by remember {
        derivedStateOf {
            if (q.isNotEmpty()) return@derivedStateOf 0
            val rows = discoveryRows
            val first = listState.firstVisibleItemIndex
            if (first <= 0) return@derivedStateOf 0
            val end = max(0, minOf(first, rows.size))
            var count = 0
            for (i in 0 until end) if (rows[i] is ForYouRow.MemoRow) count++
            count
        }
    }

    LaunchedEffect(seenMemoCount, q) {
        if (q.isNotEmpty()) return@LaunchedEffect
        if (feed.isEmpty()) return@LaunchedEffect
        if (seenMemoCount >= nextRevealAtMemoIndex) {
            revealNextChunk(chunkSize = 6)
            nextRevealAtMemoIndex += 6
        }
        ensureReserveMinimum(12)
    }

    val contentRows: List<ForYouRow> by remember {
        derivedStateOf<List<ForYouRow>> {
            if (q.isNotEmpty()) {
                val filtered = visiblePool.filter {
                    it.title.contains(q, true) ||
                            it.displayName.contains(q, true) ||
                            it.handle.contains(qHandle, true) ||
                            ("@" + it.handle).contains(q, true)
                }
                interleaveAds(
                    filtered.distinctBy { it.id }.map<Memo, ForYouRow> { ForYouRow.MemoRow(it) },
                    every = 3
                )
            } else {
                when {
                    discoveryRows.isNotEmpty() -> discoveryRows
                    showEmptyMessage -> emptyList()
                    else -> List<ForYouRow>(6) { ForYouRow.SkeletonRow(it) }
                }
            }
        }
    }

    val showSkeletons =
        auth.isLoading || (effectiveUid != null && !hasPublicSnapshot && !timedOut)

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
    ) {
        when {
            auth.hasFailed -> item { Text("Couldn’t sign in. Check network and try again.") }

            timedOut && !hasPublicSnapshot -> {
                item {
                    Text(
                        buildString {
                            append("Feed failed to load (no snapshot). ")
                            append("uid=").append(effectiveUid ?: "null").append(". ")
                            lastLoadError?.let { append("Last error: $it") }
                        }
                    )
                }
            }

            showSkeletons -> {
                items(items = List(6) { it }, key = { "sk-$it" }) { MemoSkeletonCardLocal() }
            }

            showEmptyMessage -> {
                item {
                    Text(
                        buildString {
                            append("No memos found for this query/rules. ")
                            append("pool=").append(memos.size)
                            append(", visible=").append(visiblePool.size).append(". ")
                            lastLoadError?.let { append("(Last error: $it)") }
                        }
                    )
                }
            }

            contentRows.isEmpty() -> {
                item {
                    Text(
                        buildString {
                            append("No memos yet. ")
                            append("pool=").append(memos.size)
                            append(", visible=").append(visiblePool.size).append(". ")
                            lastLoadError?.let { append("(Last error: $it)") }
                        }
                    )
                }
            }

            else -> {
                items(
                    items = contentRows,
                    key = {
                        when (it) {
                            is ForYouRow.MemoRow -> it.memo.id
                            is ForYouRow.AdRow -> "ad-${it.slot}"
                            is ForYouRow.SkeletonRow -> "sk-${it.slot}"
                        }
                    }
                ) { row ->
                    when (row) {
                        is ForYouRow.SkeletonRow -> MemoSkeletonCardLocal()

                        is ForYouRow.MemoRow -> {
                            val memo = row.memo
                            val isActive = isActiveId(memo.id)
                            val isPlaying = isPlayingActive()
                            val likeNow = liked[memo.id] == true
                            val likeCount = optimisticLikeCounts[memo.id] ?: memo.likes

                            val authorUid = memo.ownerUid
                            val viewerUid = effectiveUid

                            val isEitherBlocked = authorUid != null && blockedEitherUids.contains(authorUid)
                            val showFollow = viewerUid != null && authorUid != null && authorUid != viewerUid && !isEitherBlocked
                            val isFollowingAuthor = authorUid != null && following.contains(authorUid)

                            val canBlock = viewerUid != null && authorUid != null && authorUid != viewerUid
                            val isBlocked = authorUid != null && blockedByMeUids.contains(authorUid)

                            val onToggleBlockFn: ((Boolean) -> Unit)? = if (canBlock) {
                                { wantBlock ->
                                    scope.launch {
                                        runCatching {
                                            if (wantBlock) {
                                                pushInteraction(ForYouAlgo.InteractionType.BLOCK, memo.id, authorUid)
                                                VoiceRepo.block(viewerUid!!, authorUid!!)
                                            } else {
                                                pushInteraction(ForYouAlgo.InteractionType.UNBLOCK, memo.id, authorUid)
                                                VoiceRepo.unblock(viewerUid!!, authorUid!!)
                                            }
                                        }
                                    }
                                }
                            } else null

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
                                    optimisticLikeCounts[memo.id] =
                                        if (want) currentCount + 1 else (currentCount - 1).coerceAtLeast(0)

                                    if (want) {
                                        liked[memo.id] = true
                                        pushInteraction(ForYouAlgo.InteractionType.LIKE, memo.id, authorUid)
                                    } else {
                                        liked.remove(memo.id)
                                        pushInteraction(ForYouAlgo.InteractionType.UNLIKE, memo.id, authorUid)
                                    }

                                    onToggleLike(memo.id, want)
                                },
                                onPlayPause = {
                                    pushInteraction(ForYouAlgo.InteractionType.PLAY, memo.id, authorUid)
                                    onPlayPause(memo)
                                },
                                onSeek = { ms ->
                                    if (abs(ms) > 0) pushInteraction(ForYouAlgo.InteractionType.SEEK, memo.id, authorUid)
                                    onSeek(memo, ms)
                                },
                                playbackSpeed = activePlaybackSpeed(),
                                onSetPlaybackSpeed = onSetPlaybackSpeed,
                                isFollowing = isFollowingAuthor,
                                showFollow = showFollow,
                                onToggleFollow = if (showFollow) {
                                    { want ->
                                        val a = authorUid ?: return@MemoCard
                                        if (blockedEitherUids.contains(a)) return@MemoCard

                                        if (want) {
                                            if (!following.contains(a)) following.add(a)
                                            pushInteraction(ForYouAlgo.InteractionType.FOLLOW, memo.id, a)
                                        } else {
                                            following.remove(a)
                                            pushInteraction(ForYouAlgo.InteractionType.UNFOLLOW, memo.id, a)
                                        }

                                        onToggleFollow(a, want)
                                    }
                                } else null,
                                onAvatarClick = {
                                    memo.ownerUid?.let { u ->
                                        pushInteraction(ForYouAlgo.InteractionType.AVATAR, memo.id, u)
                                        onAvatarClick(u)
                                    }
                                },
                                onOpenComments = {
                                    val a = authorUid
                                    if (a != null && blockedEitherUids.contains(a)) return@MemoCard
                                    pushInteraction(ForYouAlgo.InteractionType.OPEN_COMMENTS, memo.id, authorUid)
                                    onOpenComments(memo.id)
                                },
                                onReport = { reason, message ->
                                    val a = authorUid
                                    if (a != null && blockedEitherUids.contains(a)) return@MemoCard
                                    pushInteraction(ForYouAlgo.InteractionType.REPORT, memo.id, authorUid)
                                    onReport(memo.id, a, reason, message)
                                },
                                canReport = viewerUid != null && authorUid != viewerUid,
                                canBlock = canBlock,
                                blocked = isBlocked,
                                onToggleBlock = onToggleBlockFn
                            )
                        }

                        is ForYouRow.AdRow -> {
                            NativeAdCard(
                                slotKey = "forYou-${row.slot}",
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// tiny helper (Kotlin doesn’t include lastOrNull() for ArrayDeque in older setups)
private fun <T> ArrayDeque<T>.lastOrNull(): T? = if (isEmpty()) null else last