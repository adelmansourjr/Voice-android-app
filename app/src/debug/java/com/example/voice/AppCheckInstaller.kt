package com.example.voice

import android.content.Context
import android.util.Log
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory

internal object AppCheckInstaller {
    fun install(@Suppress("UNUSED_PARAMETER") context: Context) {
        FirebaseAppCheck.getInstance().apply {
            installAppCheckProviderFactory(DebugAppCheckProviderFactory.getInstance())
            setTokenAutoRefreshEnabled(true)
        }
        Log.i("AppCheckInstaller", "Installed DEBUG App Check provider")
    }
}