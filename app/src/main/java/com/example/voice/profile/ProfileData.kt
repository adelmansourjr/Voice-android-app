package com.example.voice.profile

import androidx.compose.ui.graphics.Color
import com.google.firebase.Timestamp


// data models and dto shapes used across profile related code
// userdto and memodto mirror firestore shapes and are used for mapping to ui types
// profileuser and profilememo are ui facing models with safe nullable handling

data class UserDto(
    var displayName: String = "",
    var handle: String = "",
    var email: String? = null,
    var bio: String? = null,
    var avatarUrl: String? = null,
    var accentHex: String? = null,
    var createdAt: Timestamp? = null,
)

data class MemoDto(
    val userUid: String? = null,
    val title: String? = null,
    val description: String? = null,
    val durationSec: Long? = null,
    val accentHex: String? = null,
    val visibility: String? = null,
    val audioUrl: String? = null,
    val storagePath: String? = null,
    val createdAt: Timestamp? = null,
    val likes: Long? = null
)

// ui facing profile user model used by viewmodels and compose components
data class ProfileUser(
    val uid: String,
    val displayName: String,
    val handle: String,
    val bio: String?,
    val avatarUrl: String?,
    val email: String?
)

// ui memo model used by profile screens and likes tab
data class ProfileMemo(
    val id: String,
    val title: String,
    val description: String?,
    val durationSec: Int,
    val accent: Color,
    val audioUrl: String? = null,
    val storagePath: String? = null,
    val createdAt: Timestamp? = null,
    val likes: Int = 0,
    val userUid: String = ""
)
