package com.example.voice.home.search

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.searchRecentsDataStore: DataStore<Preferences> by preferencesDataStore(name = "search_recents_store")

object SearchRecentsStore {
    // simple data store for recent user searches
    // store a small json blob keyed by recents_json
    // design notes
    // - json keeps the store compact and avoids migrating preference keys
    // - entries are deduplicated and capped to a small max to reduce storage
    private val K_RECENTS_JSON = stringPreferencesKey("recents_json")

    fun recentsFlow(context: Context): Flow<List<SearchUserSummary>> {
        // flow that emits the persisted recents list
        // decode is defensive and returns empty list on corrupt data
        return context.searchRecentsDataStore.data.map { prefs ->
            decodeList(prefs[K_RECENTS_JSON])
        }
    }

    suspend fun addRecent(context: Context, user: SearchUserSummary, maxItems: Int = 15) {
        // add or move a user to the front of recents
        // remove existing entry for the same uid to avoid duplicates
        // trim to maxItems before persisting
        context.searchRecentsDataStore.edit { prefs ->
            val list = decodeList(prefs[K_RECENTS_JSON]).toMutableList()
            list.removeAll { it.uid == user.uid }
            list.add(0, user)
            prefs[K_RECENTS_JSON] = encodeList(list.take(maxItems))
        }
    }

    suspend fun clear(context: Context) {
        // clear recents from the datastore
        context.searchRecentsDataStore.edit { prefs ->
            prefs.remove(K_RECENTS_JSON)
        }
    }

    private fun encodeList(list: List<SearchUserSummary>): String {
        // encode a small list into a json array string
        val arr = JSONArray()
        list.forEach { u ->
            val o = JSONObject()
            o.put("uid", u.uid)
            o.put("handle", u.handle)
            o.put("displayName", u.displayName)
            o.put("avatarUrl", u.avatarUrl)
            arr.put(o)
        }
        return arr.toString()
    }

    private fun decodeList(raw: String?): List<SearchUserSummary> {
        // decode the stored json string defensively
        // if parsing fails or data is missing return an empty list
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val uid = o.optString("uid").takeIf { it.isNotBlank() } ?: continue
                    add(
                        SearchUserSummary(
                            uid = uid,
                            handle = o.optString("handle").takeIf { it.isNotBlank() },
                            displayName = o.optString("displayName").takeIf { it.isNotBlank() },
                            avatarUrl = o.optString("avatarUrl").takeIf { it.isNotBlank() }
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
