package com.example.voice.profile

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

// persisted cache for uid to avatarurl to reduce repeated firestore reads during cold start and fast scrolling
// ttl expiry removes stale entries so medium and large devices that render more avatars do not keep outdated urls
// lru style trimming bounds memory and disk usage so compact devices do not pay startup cost for unbounded growth
object AvatarUrlStore {

    // datastore name scoped to this cache
    private const val STORE_NAME = "avatar_url_store"
    // single json blob key so reads and writes remain atomic
    private val KEY_JSON = stringPreferencesKey("avatar_url_store_v1")

    // upper bound for stored entries so the cache remains predictable across installs and device sizes
    private const val MAX_ENTRIES: Int = 800
    // expiry window for avatar urls so profile image changes propagate without manual invalidation
    private const val TTL_MS: Long = 30L * 24L * 60L * 60L * 1000L // 30 days

    // write throttle to avoid frequent datastore writes during rapid list scrolling on medium screens
    private const val WRITE_THROTTLE_MS: Long = 30_000L

    // datastore instance tied to application context so it survives activity recreation
    private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = STORE_NAME)

    // mutex protects read modify write on the json blob so concurrent callers do not clobber changes
    private val mutex = Mutex()

    // last write timestamp used by throttling logic
    @Volatile
    private var lastWriteAtMs: Long = 0L

    suspend fun get(context: Context, uid: String): String? = withContext(Dispatchers.IO) {
        // fast exit avoids work when the caller passes an empty uid
        if (uid.isBlank()) return@withContext null
        val app = context.applicationContext

        mutex.withLock {
            val now = System.currentTimeMillis()
            // read json blob from datastore and parse into a root object
            val raw = app.dataStore.data.first()[KEY_JSON].orEmpty()
            if (raw.isBlank()) return@withLock null

            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@withLock null
            val items = root.optJSONObject("items") ?: return@withLock null
            val item = items.optJSONObject(uid) ?: return@withLock null

            // url field is required for a valid entry and missing values are treated as deleted
            val url = item.optString("url").takeIf { it.isNotBlank() } ?: run {
                items.remove(uid)
                maybePersist(app, root, now)
                return@withLock null
            }

            // ttl check removes expired entries so returning users see updated avatars without manual refresh
            val updatedAt = item.optLong("updatedAt", 0L)
            if (updatedAt > 0 && now - updatedAt > TTL_MS) {
                items.remove(uid)
                maybePersist(app, root, now)
                return@withLock null
            }

            // touch access time so recently used entries are preserved by the lru trimming step
            // on larger screens more unique uids can be seen per session so access time helps keep active set
            item.put("lastAccessAt", now)
            items.put(uid, item)
            maybePersist(app, root, now)

            url
        }
    }

    suspend fun put(context: Context, uid: String, avatarUrl: String?) = withContext(Dispatchers.IO) {
        // fast exit avoids writing invalid keys and keeps the json structure consistent
        if (uid.isBlank()) return@withContext
        val app = context.applicationContext

        mutex.withLock {
            val now = System.currentTimeMillis()
            // load root ensures required fields exist even if the store is empty or corrupted
            val root = loadRoot(app)
            val items = root.optJSONObject("items") ?: JSONObject().also { root.put("items", it) }

            // null or blank url means remove the entry and force persist so deletes apply immediately
            if (avatarUrl.isNullOrBlank()) {
                items.remove(uid)
                persist(app, root, now, force = true)
                return@withLock
            }

            // create or update the entry and set timestamps used by ttl and lru logic
            val item = items.optJSONObject(uid) ?: JSONObject()
            item.put("url", avatarUrl)
            item.put("updatedAt", now)
            item.put("lastAccessAt", now)
            items.put(uid, item)

            // trimming keeps the cache bounded which is important for lower storage devices
            trimLocked(items, now)
            persist(app, root, now)
        }
    }

    private suspend fun maybePersist(app: Context, root: JSONObject, now: Long) {
        // avoid writing on every read to reduce datastore churn during rapid list scroll
        // throttling matters more on medium devices where more avatars can be touched per second
        if (now - lastWriteAtMs < WRITE_THROTTLE_MS) return
        persist(app, root, now)
    }

    private suspend fun persist(app: Context, root: JSONObject, now: Long, force: Boolean = false) {
        // write throttle reduces disk writes while still allowing forced writes for deletes
        if (!force && now - lastWriteAtMs < WRITE_THROTTLE_MS) return
        lastWriteAtMs = now
        val out = root.toString()
        app.dataStore.edit { it[KEY_JSON] = out }
    }

    private suspend fun loadRoot(app: Context): JSONObject {
        // loads the json blob and initializes required fields so callers do not handle null trees
        val raw = app.dataStore.data.first()[KEY_JSON].orEmpty()
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
        if (!root.has("v")) root.put("v", 1)
        if (!root.has("items")) root.put("items", JSONObject())
        return root
    }

    private fun trimLocked(items: JSONObject, now: Long) {
        // trimming is done under mutex so the lru policy is stable across concurrent puts
        val keys = items.keys().asSequence().toList()

        // expired entries are removed first to prefer keeping fresh data over old data
        for (k in keys) {
            val item = items.optJSONObject(k) ?: continue
            val updatedAt = item.optLong("updatedAt", 0L)
            if (updatedAt > 0 && now - updatedAt > TTL_MS) {
                items.remove(k)
            }
        }

        val remainingKeys = items.keys().asSequence().toList()
        if (remainingKeys.size <= MAX_ENTRIES) return

        // score by last access time so least recently used entries are removed first
        val scored = remainingKeys.mapNotNull { k ->
            val item = items.optJSONObject(k) ?: return@mapNotNull null
            val last = item.optLong("lastAccessAt", item.optLong("updatedAt", 0L))
            k to last
        }.sortedBy { it.second }

        // remove oldest entries until the max size constraint is satisfied
        val toRemove = scored.take(scored.size - MAX_ENTRIES)
        toRemove.forEach { (k, _) -> items.remove(k) }
    }
}