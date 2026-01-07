package com.example.voice.home.feed

import com.example.voice.home.model.Memo
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

// feed algorithm helpers and scoring utilities
// this file contains small pure functions that compute ranking scores and diversify lists
// comments explain the intent and the tradeoffs behind each helper

data class ForYouContext(
    val nowMs: Long = System.currentTimeMillis(),
    val followedAuthors: Set<String> = emptySet(),
    val likedAuthors: Set<String> = emptySet()
)

// smooth half life decay for recency scoring
// half life is expressed in hours and defaults to a friendly value for fresh content
private fun recencyScore(ageMinutes: Int, halfLifeHours: Double = 8.0): Double {
    val halfLifeMin = halfLifeHours * 60.0
    return exp(-ln(2.0) * (ageMinutes / halfLifeMin))
}

// like velocity measures how quickly a memo is accumulating likes
// result uses diminishing returns to avoid runaway boosts for single viral spikes
private fun likeVelocity(likes: Int, ageMinutes: Int): Double {
    val hrs = max(1.0, ageMinutes / 60.0)
    val vel = likes / hrs
    return min(1.5, ln(1.0 + vel))
}

// prefer clips around the 10 to 15 second sweet spot
// penalize very short or very long clips to favor snackable audio
private fun durationScore(sec: Int): Double {
    val s = sec.coerceAtLeast(1)
    return when {
        s < 5  -> 0.6
        s <= 15 -> 1.0
        s <= 30 -> 0.85
        s <= 60 -> 0.65
        else    -> 0.45
    }
}

// small affinity boost for followed and previously liked authors
// affinity is multiplicative so it scales the base score
private fun affinityBoost(authorUid: String?, ctx: ForYouContext): Double {
    if (authorUid == null) return 1.0
    var b = 1.0
    if (authorUid in ctx.followedAuthors) b += 0.25
    if (authorUid in ctx.likedAuthors)    b += 0.15
    return b
}

// main for you score
// combines recency trend and duration heuristics with affinity boosts
fun computeForYouScore(m: Memo, ctx: ForYouContext): Double {
    val r = recencyScore(m.minutesAgo)
    val v = likeVelocity(m.likes, max(1, m.minutesAgo))
    val d = durationScore(m.durationSec)
    val a = affinityBoost(m.ownerUid, ctx)
    // tuned weights for a fast feed feel with some trend and affinity
    val base = 0.50 * r + 0.25 * v + 0.15 * d
    return base * a
}

// rank a list of memos for the for you feed
fun rankForYou(memos: List<Memo>, ctx: ForYouContext): List<Memo> =
    memos.sortedByDescending { computeForYouScore(it, ctx) }

// diversify a following feed by limiting consecutive items from the same author
// this keeps the feed interesting when a single author posts many memos
fun diversifyFollowing(memos: List<Memo>, perAuthorBurst: Int = 2): List<Memo> {
    val byAuthor = memos.groupBy { it.ownerUid }
        .mapValues { (_, list) -> list.sortedByDescending { it.createdAt?.toDate()?.time ?: 0L } }
    val queues = byAuthor.toMutableMap()
    val out = mutableListOf<Memo>()
    while (queues.isNotEmpty()) {
        val it = queues.iterator()
        while (it.hasNext()) {
            val (author, q) = it.next()
            val take = q.take(perAuthorBurst)
            out += take
            val remain = q.drop(perAuthorBurst)
            if (remain.isEmpty()) it.remove() else queues[author] = remain
        }
        if (out.size >= 300) break
    }
    return out
}