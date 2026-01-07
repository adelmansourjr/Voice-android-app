package com.example.voice.profile

import androidx.compose.ui.graphics.Color
import com.google.firebase.Timestamp
import kotlin.math.max

// mapping and helper functions for profile data transformation
// parse hex color, convert timestamps and map dto to ui models
internal fun parseHexColor(hex: String): Color {
    val clean = hex.removePrefix("#")
    val argb = when (clean.length) {
        6 -> 0xFF000000.toInt() or clean.toInt(16)
        8 -> clean.toLong(16).toInt()
        else -> 0xFFEA4335.toInt()
    }
    val a = (argb ushr 24 and 0xFF) / 255f
    val r = (argb ushr 16 and 0xFF) / 255f
    val g = (argb ushr 8 and 0xFF) / 255f
    val b = (argb and 0xFF) / 255f
    return Color(r, g, b, a)
}

// compute whole minutes elapsed since timestamp or zero when null
internal fun minutesSince(ts: Timestamp?): Int {
    if (ts == null) return 0
    val nowMs = System.currentTimeMillis()
    val then = ts.toDate().time
    return max(0, ((nowMs - then) / 60000L).toInt())
}

// convert a memodto to a profilememo ui model applying safe defaults
internal fun MemoDto.toUi(id: String): ProfileMemo {
    val sec = ((durationSec ?: 0L).toInt()).coerceAtLeast(1)
    return ProfileMemo(
        id = id,
        title = title ?: "(untitled)",
        description = description,
        durationSec = sec,
        accent = parseHexColor(accentHex ?: "#EA4335"),
        audioUrl = audioUrl,
        storagePath = storagePath,
        createdAt = createdAt,
        likes = (likes ?: 0L).toInt(),
        userUid = userUid ?: ""
    )
}
