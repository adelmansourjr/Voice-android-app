package com.example.voice.auth

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.example.voice.util.PasswordPolicy
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase
import com.google.firebase.storage.StorageMetadata
import com.google.firebase.storage.ktx.storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

// path used for avatar uploads
// this path matches the settings upload path users slash uid slash profile slash avatar.jpg
// keeping the path documented here makes maintenance easier when changing storage rules
internal suspend fun uploadCompressedAvatar(ctx: Context, uri: Uri): String =
    withContext(Dispatchers.IO) {
        val uid = Firebase.auth.currentUser?.uid ?: error("Not signed in")
        val bmp = ctx.contentResolver.openInputStream(uri)?.use { ins ->
            BitmapFactory.decodeStream(ins)
        } ?: error("Could not decode image")

        val size = min(bmp.width, bmp.height)
        val x = (bmp.width - size) / 2
        val y = (bmp.height - size) / 2
        val square = Bitmap.createBitmap(bmp, max(0, x), max(0, y), size, size)
        val scaled = Bitmap.createScaledBitmap(square, 512, 512, true)

        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
        val bytes = out.toByteArray()

        val ref = Firebase.storage.reference.child("users/$uid/profile/avatar.jpg")
        val meta = StorageMetadata.Builder()
            .setContentType("image/jpeg")
            .build()

        ref.putBytes(bytes, meta).await()
        ref.downloadUrl.await().toString()
    }

internal fun sanitizeBio(input: String, maxLen: Int): String {
    val cleaned = input
        .replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
        .trim()

    return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen).trimEnd()
}

internal fun friendly(raw: String?): String {
    // convert raw error messages coming from firebase into user friendly strings
    // this function is best effort and intentionally conservative so we do not leak internals
    val r = raw?.lowercase() ?: return "Something went wrong."
    return when {
        "password" in r && "short" in r -> PasswordPolicy.requirementText()
        "already in use" in r -> "This email is already in use."
        "no user record" in r || "user may have been deleted" in r -> "No account found for this email."
        "badly formatted" in r || "invalid email" in r -> "Please enter a valid email address."
        "network" in r -> "Network error—check your connection."
        else -> raw ?: "Error"
    }
}
