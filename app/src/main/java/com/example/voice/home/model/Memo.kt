package com.example.voice.home.model

import androidx.compose.ui.graphics.Color
import com.google.firebase.Timestamp

// ui model used by composables and viewmodels
// this model is derived from firestore dto objects by repository converters
data class Memo(
    val id: String,
    val ownerUid: String?,          // author uid used for follow and author checks
    val handle: String,
    val displayName: String,
    val title: String,
    val description: String?,
    val minutesAgo: Int,
    val durationSec: Int,
    val accent: Color,
    val likes: Int,
    val createdAt: Timestamp?,
    val audioUrl: String?,
    val storagePath: String?
)