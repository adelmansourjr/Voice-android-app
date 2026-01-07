package com.example.voice

import android.app.Application
import android.util.Log
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.example.voice.notifications.ForegroundNotifications
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

class VoiceApp : Application() {

    // App-wide scope (won’t crash the app if one job fails)
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        /*
         app startup responsibilities
         - configure image loading caches so avatars and other images appear quickly
         - install an in app foreground notifications manager to keep behaviour consistent
         - initialize firebase if needed and install app check provider
         - ensure there is an authenticated user for firestore storage rules to work
         - log firebase ids to help diagnose configuration mismatches during development
        */

        // configure coil with bounded memory and disk caches
        // rationale
        // - avatar loading benefits from a small memory cache for snappy ui
        // - disk cache keeps images between app restarts without growing unbounded
        runCatching {
            val loader = ImageLoader.Builder(this)
                .memoryCache {
                    MemoryCache.Builder(this)
                        .maxSizePercent(0.20)
                        .build()
                }
                .diskCache {
                    DiskCache.Builder()
                        .directory(java.io.File(cacheDir, "coil_image_cache"))
                        .maxSizeBytes(80L * 1024L * 1024L) // 80 MB
                        .build()
                }
                .build()
            Coil.setImageLoader(loader)
        }.onFailure {
            Log.w("VoiceApp", "Coil ImageLoader setup failed: ${it.localizedMessage}", it)
        }

        // install foreground notifications helper
        // this keeps local notifications fresh while the app is in the foreground
        runCatching { ForegroundNotifications.install(this) }
            .onFailure { Log.w("VoiceApp", "ForegroundNotifications.install failed: ${it.localizedMessage}", it) }

        // initialize firebase app if the google services plugin did not auto init
        // safe to call even if already initialized
        runCatching { FirebaseApp.initializeApp(this) }
            .onFailure { Log.w("VoiceApp", "FirebaseApp.initializeApp failed: ${it.localizedMessage}", it) }

        // install app check provider to protect backend resources
        // installer picks debug provider in debug builds and play integrity in release
        runCatching {
            AppCheckInstaller.install(this)
            Log.i("VoiceApp", "AppCheck installed (debug/release provider selected)")
        }.onFailure {
            Log.w("VoiceApp", "AppCheckInstaller.install failed: ${it.localizedMessage}", it)
        }

        // ensure there is an authenticated user so storage and firestore rules that expect auth succeed
        val auth = Firebase.auth
        if (auth.currentUser == null) {
            // sign in asynchronously on the app scope to avoid blocking startup
            appScope.launch {
                try {
                    auth.signInAnonymously().await()
                    Log.i("VoiceApp", "Signed in anonymously: uid=${auth.currentUser?.uid}")
                } catch (e: Exception) {
                    Log.w("VoiceApp", "Anonymous sign-in failed: ${e.localizedMessage}", e)
                }
            }
        } else {
            Log.i("VoiceApp", "Existing auth user: uid=${auth.currentUser?.uid}")
        }

        // log firebase project and app ids to help detect configuration issues such as wrong google services
        runCatching {
            val opts = FirebaseApp.getInstance().options
            Log.i("VoiceApp", "Firebase projectId=${opts.projectId} appId=${opts.applicationId}")
        }.onFailure {
            Log.w("VoiceApp", "Failed reading Firebase options: ${it.localizedMessage}", it)
        }
    }
}