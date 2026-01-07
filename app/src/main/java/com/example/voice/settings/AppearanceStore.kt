package com.example.voice.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.appearanceDataStore: DataStore<Preferences> by preferencesDataStore(name = "appearance_store")

// small preferences wrapper for appearance related settings
// responsibilities
// - expose a flow for the app wide dark mode toggle
// - persist changes and provide a back compat fallback for older key names
object AppearanceStore {
    // primary key for dark mode preference
    private val K_DARK_MODE = booleanPreferencesKey("dark_mode")

    // flow that emits the effective dark mode value for the app
    // behavior
    // - prefer the modern key k_dark_mode when present
    // - fall back to legacy force_dark boolean when k_dark_mode is absent
    // - this allows seamless upgrades for users coming from older builds
    fun forceDarkFlow(context: Context): Flow<Boolean> {
        return context.appearanceDataStore.data.map { prefs ->
            // back compat older builds used a nullable force_dark key
            val legacyForceDark = prefs[booleanPreferencesKey("force_dark")]
            prefs[K_DARK_MODE] ?: (legacyForceDark == true)
        }
    }

    // update persisted dark mode value
    // throttling not required here as edits are infrequent and small
    suspend fun setForceDark(context: Context, enabled: Boolean) {
        context.appearanceDataStore.edit { prefs ->
            prefs[K_DARK_MODE] = enabled
        }
    }
}
