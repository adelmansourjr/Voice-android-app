package com.example.voice.settings

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import java.io.File
import java.io.InputStream
import kotlin.math.min

// utilities for settings screen related file operations and image handling
// keep helpers small and easy to test

internal fun clearAppCache(ctx: android.content.Context): Boolean {
    // delete children of the standard cache directories
    // return true only if all deletions succeeded
    fun deleteChildren(dir: File?): Boolean {
        if (dir == null || !dir.exists()) return true
        var ok = true
        dir.listFiles()?.forEach { child ->
            ok = child.deleteRecursively() && ok
        }
        return ok
    }

    val a = deleteChildren(ctx.cacheDir)
    val b = deleteChildren(ctx.codeCacheDir)
    val c = deleteChildren(ctx.externalCacheDir)
    return a && b && c
}

@Suppress("DEPRECATION")

internal fun decodeSquareThumb(ins: InputStream, maxSize: Int): Bitmap {
    // decode an input stream into a centered square thumbnail
    // scale down only when needed to avoid extra work
    val bmp = BitmapFactory.decodeStream(ins)
    val w = bmp.width
    val h = bmp.height
    val size = min(w, h)
    val x = (w - size) / 2
    val y = (h - size) / 2
    val square = Bitmap.createBitmap(bmp, x.coerceAtLeast(0), y.coerceAtLeast(0), size, size)
    return if (size > maxSize) square.scale(maxSize, maxSize) else square
}
