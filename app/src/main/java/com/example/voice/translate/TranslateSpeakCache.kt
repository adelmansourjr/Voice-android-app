package com.example.voice.translate

import android.content.Context
import android.util.Log
import com.example.voice.home.model.Memo
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

// local file cache for translated tts and associated metadata
// goals
// - provide fast replay without hitting the network
// - limit disk use via lru eviction and ttl expiry
// - keep design simple and crash resistant with atomic writes
object TranslateSpeakCache {

    private const val TAG = "TranslateSpeakCache"

    private const val CACHE_DIR_NAME = "translate_speak_cache_v1"
    private const val META_FILE_NAME = "meta.json"
    private const val AUDIO_FILE_NAME = "tts.mp3"

    // smart bounds keep translated audio reasonably available but capped
    private const val MAX_BYTES: Long = 80L * 1024L * 1024L // 80 mb
    private const val MAX_ENTRIES: Int = 80
    private const val TTL_MS: Long = 30L * 24L * 60L * 60L * 1000L // 30 days

    // how often cleanup happens when entries are touched
    private const val CLEANUP_INTERVAL_MS: Long = 6L * 60L * 60L * 1000L // 6 hours

    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .add(KotlinJsonAdapterFactory())
            .build()
    }

    private val metaAdapter by lazy { moshi.adapter(TranslateSpeakCacheMeta::class.java) }

    // single mutex protects reads and writes to the cache directory
    private val mutex = Mutex()

    @Volatile
    private var lastCleanupAtMs: Long = 0L

    data class CachedTranslation(
        val transcript: String,
        val detectedLang: String?,
        val translation: String,
        val audioFile: File,
        val fromCache: Boolean
    )

    // read from cache if present and not expired
    // read is protected by the mutex to keep metadata writes consistent
    suspend fun get(
        context: Context,
        memo: Memo,
        target: TranslateTargetLanguage,
        gender: TranslateVoiceGender
    ): CachedTranslation? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val root = rootDir(context)
            val key = cacheKey(memo, target, gender)
            val dir = File(root, key)
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists()) return@withLock null

            val meta = readMetaOrNull(metaFile) ?: run {
                deleteQuietly(dir)
                return@withLock null
            }

            // ttl check to avoid serving very old results
            if (meta.createdAtMs > 0 && now - meta.createdAtMs > TTL_MS) {
                deleteQuietly(dir)
                return@withLock null
            }

            val audioFile = File(dir, meta.audioFileName.ifBlank { AUDIO_FILE_NAME })
            if (!audioFile.exists() || audioFile.length() <= 0L) {
                deleteQuietly(dir)
                return@withLock null
            }

            // touch lru by updating last access time atomically
            writeMetaAtomic(metaFile, meta.copy(lastAccessAtMs = now))

            // opportunistic cleanup to keep disk usage bounded
            maybeCleanupLocked(root, now)

            CachedTranslation(
                transcript = meta.transcript,
                detectedLang = meta.detectedLang,
                translation = meta.translation,
                audioFile = audioFile,
                fromCache = true
            )
        }
    }

    // write a result into the cache and run cleanup synchronously under the mutex
    suspend fun put(
        context: Context,
        memo: Memo,
        target: TranslateTargetLanguage,
        gender: TranslateVoiceGender,
        result: TranslateSpeakResult
    ): CachedTranslation = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val root = rootDir(context)
            val key = cacheKey(memo, target, gender)
            val dir = File(root, key)
            if (!dir.exists()) dir.mkdirs()

            val audioFile = File(dir, AUDIO_FILE_NAME)
            writeBytesAtomic(audioFile, result.ttsMp3Bytes)

            val metaFile = File(dir, META_FILE_NAME)
            val meta = TranslateSpeakCacheMeta(
                version = 1,
                key = key,
                memoId = memo.id,
                storagePath = memo.storagePath,
                audioUrl = memo.audioUrl,
                targetCode = target.code,
                genderCode = gender.code,
                createdAtMs = now,
                lastAccessAtMs = now,
                transcript = result.transcript,
                detectedLang = result.detectedLang,
                translation = result.translation,
                audioFileName = AUDIO_FILE_NAME
            )
            writeMetaAtomic(metaFile, meta)

            // cleanup after writing to enforce bounds
            cleanupLocked(root, now)

            CachedTranslation(
                transcript = result.transcript,
                detectedLang = result.detectedLang,
                translation = result.translation,
                audioFile = audioFile,
                fromCache = false
            )
        }
    }

    // root directory for cache files
    private fun rootDir(context: Context): File {
        val d = File(context.filesDir, CACHE_DIR_NAME)
        if (!d.exists()) d.mkdirs()
        return d
    }

    // cache key uses memo id and stable source path or audio url plus options
    // sha256 is used to avoid filesystem name length issues and to keep keys stable
    private fun cacheKey(memo: Memo, target: TranslateTargetLanguage, gender: TranslateVoiceGender): String {
        val stable = memo.storagePath?.trim().orEmpty().ifBlank { memo.audioUrl?.trim().orEmpty() }
        val raw = "v1|memoId=${memo.id}|src=$stable|target=${target.code}|gender=${gender.code}"
        return sha256Hex(raw)
    }

    private fun sha256Hex(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(((b.toInt() and 0xFF) + 0x100).toString(16).substring(1))
        return sb.toString()
    }

    private fun readMetaOrNull(metaFile: File): TranslateSpeakCacheMeta? {
        return try {
            val text = metaFile.readText()
            metaAdapter.fromJson(text)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to parse cache meta: ${metaFile.absolutePath}", t)
            null
        }
    }

    // write meta atomically using a tmp file then rename
    // this reduces the chance of partially written metadata causing corrupted state
    private fun writeMetaAtomic(metaFile: File, meta: TranslateSpeakCacheMeta) {
        val tmp = File(metaFile.parentFile, "${metaFile.name}.tmp")
        val json = metaAdapter.toJson(meta)
        tmp.writeText(json)
        if (!tmp.renameTo(metaFile)) {
            // fallback if rename fails rare copy then delete
            metaFile.writeText(json)
            tmp.delete()
        }
    }

    private fun writeBytesAtomic(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun deleteQuietly(file: File) {
        runCatching {
            if (file.isDirectory) file.deleteRecursively() else file.delete()
        }
    }

    private fun maybeCleanupLocked(root: File, now: Long) {
        if (now - lastCleanupAtMs < CLEANUP_INTERVAL_MS) return
        cleanupLocked(root, now)
    }

    // cleanup enforces ttl then lru based on entry count and total bytes
    // algorithm
    // 1 remove expired entries
    // 2 remove oldest entries if max entries exceeded
    // 3 remove oldest entries until total bytes below max bytes
    private fun cleanupLocked(root: File, now: Long) {
        lastCleanupAtMs = now

        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
        val entries = mutableListOf<Entry>()

        for (dir in dirs) {
            val metaFile = File(dir, META_FILE_NAME)
            if (!metaFile.exists()) {
                deleteQuietly(dir)
                continue
            }

            val meta = readMetaOrNull(metaFile)
            if (meta == null) {
                deleteQuietly(dir)
                continue
            }

            if (meta.createdAtMs > 0 && now - meta.createdAtMs > TTL_MS) {
                deleteQuietly(dir)
                continue
            }

            val audio = File(dir, meta.audioFileName.ifBlank { AUDIO_FILE_NAME })
            if (!audio.exists()) {
                deleteQuietly(dir)
                continue
            }

            val bytes = audio.length() + metaFile.length()
            entries += Entry(
                dir = dir,
                lastAccessAtMs = meta.lastAccessAtMs.takeIf { it > 0 } ?: meta.createdAtMs,
                bytes = bytes
            )
        }

        // enforce max entries first via lru
        if (entries.size > MAX_ENTRIES) {
            val sorted = entries.sortedBy { it.lastAccessAtMs }
            val toRemove = sorted.take(entries.size - MAX_ENTRIES)
            toRemove.forEach { deleteQuietly(it.dir) }
        }

        // enforce max bytes via lru
        val remaining = root.listFiles()?.filter { it.isDirectory } ?: return
        val remainingEntries = remaining.mapNotNull { dir ->
            val metaFile = File(dir, META_FILE_NAME)
            val meta = readMetaOrNull(metaFile) ?: return@mapNotNull null
            val audio = File(dir, meta.audioFileName.ifBlank { AUDIO_FILE_NAME })
            if (!audio.exists()) return@mapNotNull null
            Entry(
                dir = dir,
                lastAccessAtMs = meta.lastAccessAtMs.takeIf { it > 0 } ?: meta.createdAtMs,
                bytes = audio.length() + metaFile.length()
            )
        }.sortedBy { it.lastAccessAtMs }

        var totalBytes = remainingEntries.sumOf { it.bytes }
        if (totalBytes <= MAX_BYTES) return

        for (e in remainingEntries) {
            if (totalBytes <= MAX_BYTES) break
            totalBytes -= e.bytes
            deleteQuietly(e.dir)
        }
    }

    private data class Entry(
        val dir: File,
        val lastAccessAtMs: Long,
        val bytes: Long
    )

    internal data class TranslateSpeakCacheMeta(
        val version: Int,
        val key: String,
        val memoId: String,
        val storagePath: String?,
        val audioUrl: String?,
        val targetCode: String,
        val genderCode: String,
        val createdAtMs: Long,
        val lastAccessAtMs: Long,
        val transcript: String,
        val detectedLang: String?,
        val translation: String,
        val audioFileName: String
    )
}
