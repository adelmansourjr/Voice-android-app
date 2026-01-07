// file: app/src/main/java/com/example/voice/home/feed/ForYouAlgo.kt
package com.example.voice.home.feed

import com.example.voice.home.model.Memo
import kotlin.math.max

object ForYouAlgo {

    /* -------------------- public interaction model -------------------- */

    enum class InteractionType {
        LIKE,
        UNLIKE,
        FOLLOW,
        UNFOLLOW,
        PLAY,
        OPEN_COMMENTS,
        AVATAR,
        REPORT,
        BLOCK,
        UNBLOCK,
        SEEK
    }

    data class InteractionEvent(
        val type: InteractionType,
        val memoId: String?,
        val authorUid: String?,
        val atMs: Long
    )

    /* -------------------- tokenization helpers -------------------- */

    private val STOP = setOf(
        "the", "and", "for", "with", "this", "that", "you", "your", "are", "was", "were", "from",
        "have", "has", "had", "its", "it", "not", "but", "can", "just", "like", "what", "when",
        "how", "why", "out", "all", "too", "into", "over", "under", "more", "less", "than",
        "hey", "hi", "hello", "memo", "memos", "audio", "voice", "new"
    )

    fun extractTokens(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        val s = raw.lowercase()
        val out = HashSet<String>(32)
        var cur = StringBuilder()

        fun flush() {
            if (cur.isEmpty()) return
            val t = cur.toString()
            cur = StringBuilder()
            if (t.length < 3) return
            if (t in STOP) return
            out.add(t)
        }

        for (ch in s) {
            if (ch.isLetterOrDigit()) cur.append(ch) else flush()
        }
        flush()
        return out
    }

    /**
     * Default tokenization for a Memo. The feed can wrap/cache this (recommended).
     */
    fun tokensForMemo(m: Memo): Set<String> {
        return extractTokens(
            buildString {
                append(m.title).append(' ')
                m.description?.let { append(it).append(' ') }
                append(m.displayName).append(' ')
                append(m.handle)
            }
        )
    }

    /* -------------------- deterministic noise -------------------- */

    fun stableNoise01(seed: Long, key: String): Float {
        // deterministic “random” in [0,1)
        var x = seed xor key.hashCode().toLong()
        x = x xor (x ushr 33)
        x *= -0xae502812aa7333L
        x = x xor (x ushr 33)
        x *= -0x3b314601e57a13adL
        x = x xor (x ushr 33)

        // 53-bit mantissa slice -> [0,1)
        val u = (x ushr 11) and ((1L shl 53) - 1)
        return (u.toDouble() / (1L shl 53).toDouble()).toFloat()
    }

    /* -------------------- profile model -------------------- */

    data class SessionProfile(
        val following: Set<String>,
        val preferredAuthors: Map<String, Int>,
        val interestTokens: Map<String, Int>,
        val negativeAuthors: Set<String>
    )

    private fun buildProfile(
        memosById: Map<String, Memo>,
        following: Set<String>,
        likedMemoIds: Set<String>,
        interactions: List<InteractionEvent>,
        nowMs: Long,
        tokenProvider: (Memo) -> Set<String>,
    ): SessionProfile {
        val preferredAuthors = HashMap<String, Int>(64)
        val tokenWeights = HashMap<String, Int>(128)
        val negativeAuthors = HashSet<String>(16)

        fun bumpAuthor(uid: String?, delta: Int) {
            if (uid.isNullOrBlank()) return
            preferredAuthors[uid] = (preferredAuthors[uid] ?: 0) + delta
        }

        fun bumpTokens(m: Memo?, mult: Int) {
            if (m == null) return
            for (t in tokenProvider(m)) {
                tokenWeights[t] = (tokenWeights[t] ?: 0) + mult
            }
        }

        // 1) Strong signals: follows
        for (u in following) bumpAuthor(u, 6)

        // 2) Strong signals: likes (from current visible pool)
        if (likedMemoIds.isNotEmpty()) {
            for (id in likedMemoIds) {
                val m = memosById[id] ?: continue
                bumpAuthor(m.ownerUid, 5)
                bumpTokens(m, 5)
            }
        }

        // 3) In-session interactions (plays/comments/avatar/etc), decayed by recency
        val recent = if (interactions.size > 40) interactions.takeLast(40) else interactions
        for (e in recent) {
            val ageMin = ((nowMs - e.atMs).coerceAtLeast(0L) / 60000L).toInt()
            val decay = when {
                ageMin <= 5 -> 3
                ageMin <= 30 -> 2
                ageMin <= 180 -> 1
                else -> 0
            }
            if (decay == 0) continue

            val m = e.memoId?.let { memosById[it] }

            when (e.type) {
                InteractionType.LIKE -> {
                    bumpAuthor(e.authorUid, 5 * decay)
                    bumpTokens(m, 5 * decay)
                }
                InteractionType.UNLIKE -> bumpAuthor(e.authorUid, -2 * decay)
                InteractionType.FOLLOW -> bumpAuthor(e.authorUid, 8 * decay)
                InteractionType.UNFOLLOW -> bumpAuthor(e.authorUid, -6 * decay)
                InteractionType.PLAY -> {
                    bumpAuthor(e.authorUid, 3 * decay)
                    bumpTokens(m, 2 * decay)
                }
                InteractionType.OPEN_COMMENTS -> {
                    bumpAuthor(e.authorUid, 3 * decay)
                    bumpTokens(m, 2 * decay)
                }
                InteractionType.AVATAR -> bumpAuthor(e.authorUid, 2 * decay)
                InteractionType.SEEK -> bumpAuthor(e.authorUid, 1 * decay)

                InteractionType.REPORT -> {
                    bumpAuthor(e.authorUid, -10 * decay)
                    e.authorUid?.let { negativeAuthors.add(it) }
                }
                InteractionType.BLOCK -> {
                    bumpAuthor(e.authorUid, -20 * decay)
                    e.authorUid?.let { negativeAuthors.add(it) }
                }
                InteractionType.UNBLOCK -> Unit
            }
        }

        // Trim to keep maps small + stable
        val trimmedTokens = tokenWeights.entries
            .sortedByDescending { it.value }
            .take(40)
            .associate { it.key to it.value }

        val trimmedAuthors = preferredAuthors.entries
            .sortedByDescending { it.value }
            .take(40)
            .associate { it.key to it.value }

        return SessionProfile(
            following = following,
            preferredAuthors = trimmedAuthors,
            interestTokens = trimmedTokens,
            negativeAuthors = negativeAuthors
        )
    }

    /* -------------------- scoring -------------------- */

    private fun recencyBoost(m: Memo): Float {
        // Prefer minutesAgo (already computed), else fallback to createdAt
        val a = m.minutesAgo
        if (a <= 0) return 1.15f
        if (a == Int.MAX_VALUE) return 0f
        if (a >= 24 * 60) return 0f

        val t = 1f - (a.toFloat() / (24f * 60f))
        return t.coerceIn(0f, 1f) * 1.0f
    }

    private fun tokenOverlapScore(
        m: Memo,
        interest: Map<String, Int>,
        tokenProvider: (Memo) -> Set<String>
    ): Float {
        if (interest.isEmpty()) return 0f
        val tokens = tokenProvider(m)
        if (tokens.isEmpty()) return 0f

        var s = 0
        for (t in tokens) {
            val w = interest[t] ?: continue
            s += w
        }

        // normalize + cap
        return (s.coerceAtMost(80) / 80f) * 2.0f
    }

    data class RankArgs(
        val memos: List<Memo>,
        val myUid: String?,
        val followingUids: Set<String>,
        val likedMemoIds: Set<String>,
        val interactions: List<InteractionEvent>,
        val nowMs: Long,
        val seed: Long,
        val cooldownMemoIds: Set<String>,
        val recentAuthorCounts: Map<String, Int> = emptyMap(),
        val tokenProvider: (Memo) -> Set<String>,
    )

    /**
     * Main ranking entrypoint.
     * - Deterministic for a given (seed + signals) so order doesn’t “wiggle” during scrolling.
     * - Change the seed (e.g. pull-to-refresh) to reshuffle “like real apps”.
     * - Change signals (likes/follows/interactions) to affect FUTURE reserve picks.
     *
     * ✅ Soft filter behavior:
     * - Already-liked memos are NOT removed, but they get a strong down-rank (s -= 2.6f),
     *   so they can still appear occasionally (esp. if very recent/trending), but won’t dominate.
     */
    fun rankForYou(args: RankArgs): List<Memo> {
        if (args.memos.isEmpty()) return emptyList()

        val byId = HashMap<String, Memo>(args.memos.size * 2)
        args.memos.forEach { byId[it.id] = it }

        val profile = buildProfile(
            memosById = byId,
            following = args.followingUids,
            likedMemoIds = args.likedMemoIds,
            interactions = args.interactions,
            nowMs = args.nowMs,
            tokenProvider = args.tokenProvider
        )

        data class Scored(val memo: Memo, val score: Float, val createdAtMs: Long)

        val scored = ArrayList<Scored>(args.memos.size)
        for (m in args.memos) {
            val author = m.ownerUid

            // hard drop negative authors
            if (author != null && profile.negativeAuthors.contains(author)) continue

            var s = 0f

            // curated author signals
            if (author != null && profile.following.contains(author)) s += 2.6f
            if (author != null) s += (profile.preferredAuthors[author] ?: 0) * 0.12f

            // token interest from likes/plays/comments
            s += tokenOverlapScore(m, profile.interestTokens, args.tokenProvider)

            // ✅ SOFT FILTER: already-liked items get pushed down (but still possible to appear)
            if (args.likedMemoIds.contains(m.id)) s -= 2.6f

            // cooldown downweight
            if (args.cooldownMemoIds.contains(m.id)) s -= 1.25f

            // avoid “same author over and over” at the top
            if (author != null) {
                val n = args.recentAuthorCounts[author] ?: 0
                if (n >= 2) s -= 0.6f
                if (n >= 3) s -= 1.0f
            }

            // self content slightly down
            if (!args.myUid.isNullOrBlank() && author != null && author == args.myUid) s -= 0.7f

            // recency curve
            s += recencyBoost(m)

            // tiny deterministic exploration noise
            s += (stableNoise01(args.seed, m.id) - 0.5f) * 0.85f

            val ts = m.createdAt?.toDate()?.time ?: 0L
            scored.add(Scored(m, s, ts))
        }

        // sort by score desc, then createdAt desc
        scored.sortWith(
            compareByDescending<Scored> { it.score }
                .thenByDescending { it.createdAtMs }
        )

        // mimic real feeds:
        // - keep top chunk stable-ish
        // - mid chunk mixed deterministically
        // - rest appended
        val top = scored.take(24).map { it.memo }
        val mid = scored.drop(24).take(40).map { it.memo }
        val rest = scored.drop(64).map { it.memo }

        val out = ArrayList<Memo>(scored.size)
        out.addAll(top)

        if (mid.isNotEmpty()) {
            // deterministic shuffle of mid based on seed
            val mid2 = mid.sortedBy { stableNoise01(args.seed + 9999L, it.id) }
            out.addAll(mid2)
        }

        out.addAll(rest)
        return out
    }
}