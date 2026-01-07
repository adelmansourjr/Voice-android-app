package com.example.voice.profile

import com.example.voice.home.model.Memo
import com.example.voice.util.normalizeHandle

// mapping helper to convert profile memo to shared home model memo
// this keeps a single shared ui model used by memo cards across app
internal fun ProfileMemo.toHomeMemo(
    ownerUid: String = this.userUid,
    ownerHandleRaw: String?,
    ownerDisplayName: String,
    handleFallback: String = ownerUid.takeLast(6),
): Memo {
    return Memo(
        id = id,
        ownerUid = ownerUid,
        handle = normalizeHandle(ownerHandleRaw) ?: handleFallback,
        displayName = ownerDisplayName,
        title = title,
        description = description,
        minutesAgo = createdAt?.let { minutesSince(it) } ?: 0,
        durationSec = durationSec,
        accent = accent,
        likes = likes,
        createdAt = createdAt,
        audioUrl = audioUrl,
        storagePath = storagePath
    )
}
