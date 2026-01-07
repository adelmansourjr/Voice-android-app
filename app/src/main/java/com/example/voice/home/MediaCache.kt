package com.example.voice.home

import android.content.Context
import androidx.core.net.toUri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.database.StandaloneDatabaseProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

// media cache helper
// small helper around media3 simplecache
// responsibilities
// - build a cache aware data source factory for exoplayer
// - provide a prefetch helper that warms the cache for faster first play
object MediaCache {

    private const val DIR_NAME = "media_cache"
    private const val MAX_BYTES: Long = 200L * 1024 * 1024 // 200 MB

    @Volatile private var cache: SimpleCache? = null

    // background scope for cache prefetch work
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // lazy singleton cache instance
    private fun cacheInstance(context: Context): SimpleCache {
        val app = context.applicationContext
        return cache ?: synchronized(this) {
            cache ?: run {
                val dir = File(app.cacheDir, DIR_NAME).apply { mkdirs() }
                val evictor = LeastRecentlyUsedCacheEvictor(MAX_BYTES)
                val db = StandaloneDatabaseProvider(app)
                SimpleCache(dir, evictor, db).also { cache = it }
            }
        }
    }

    // build a cache data source factory for exoplayer
    // the upstream factory is scheme aware so local file urls and http urls both work
    // example usage is to set this factory on the exoplayer builder
    fun buildCacheDataSourceFactory(
        context: Context,
        listener: TransferListener? = null
    ): CacheDataSource.Factory {
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("Voice/1.0")
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(30_000)
        listener?.let { httpFactory.setTransferListener(it) }

        // note about upstream factory
        // defaulthttpdatasource only supports http and https schemes
        // the upstream factory must be scheme aware so local file uris can be played from cache
        val upstreamFactory = DefaultDataSource.Factory(context, httpFactory)

        return CacheDataSource.Factory()
            .setCache(cacheInstance(context))
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    // prefetch helper
    // opportunistically download a small prefix of the resource into the cache
    // this runs on a background scope and is fire and forget
    fun prefetch(
        context: Context,
        url: String,
        bytesToPrefetch: Long = 512 * 1024 // 0.5 MB
    ) {
        val dataSpec = DataSpec.Builder()
            .setUri(url.toUri())
            .setLength(bytesToPrefetch)
            .build()

        val cacheDataSource = buildCacheDataSourceFactory(context).createDataSource()

        scope.launch {
            try {
                val cacheWriter = CacheWriter(
                    cacheDataSource,
                    dataSpec,
                    null,  // interruption checker
                    null // progress listener
                )
                cacheWriter.cache()
            } catch (_: Exception) {
                // handle caching errors for example log them
            }
        }
    }

    // remove any cached data for a given url key
    fun remove(context: Context, url: String) {
        cacheInstance(context).removeResource(url)
    }

    // release the cache and cancel background work
    // call when the app is shutting down to free disk handles
    fun release() {
        cache?.release()
        cache = null
        scope.cancel()
    }
}