package com.example.voice.notifications

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.voice.home.data.VoiceRepo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.notifDataStore by preferencesDataStore(name = "notif_prefs")

object NotificationsStore {

    // --------------------------
    // room local notifications list
    // --------------------------

    fun notificationsFlow(context: Context, uid: String?): Flow<List<NotificationEntity>> {
        require(!uid.isNullOrBlank()) { "uid required" }
        val daoFlow = NotificationsDb.get(context).dao().notificationsFlow(uid)
        return combine(daoFlow, VoiceRepo.blockedEitherFlow) { list, blocked ->
            if (blocked.isEmpty()) list
            else list.filterNot { n ->
                val actor = n.actorUid
                !actor.isNullOrBlank() && blocked.contains(actor)
            }
        }
    }

    fun hasUnseenFlow(context: Context, uid: String?): Flow<Boolean> {
        if (uid.isNullOrBlank()) return kotlinx.coroutines.flow.flowOf(false)
        return notificationsFlow(context, uid)
            .map { list -> list.any { !it.seen } }
    }

    suspend fun markSeen(context: Context, uid: String?, id: String) {
        if (uid.isNullOrBlank()) return
        NotificationsDb.get(context).dao().markSeen(uid, id)
    }

    suspend fun clearAllNotifications(context: Context, uid: String?) {
        if (uid.isNullOrBlank()) return
        val dao = NotificationsDb.get(context).dao()
        dao.deleteAll(uid)
        // important keep sync watermarks so previously seen activity is not re fetched
    }

    suspend fun markAllSeen(context: Context, uid: String?) {
        if (uid.isNullOrBlank()) return
        NotificationsDb.get(context).dao().markAllSeen(uid)
    }

    suspend fun trimToMax(context: Context, uid: String?, maxItems: Int) {
        if (uid.isNullOrBlank()) return
        NotificationsDb.get(context).dao().trimToMax(uid, maxItems)
    }

    suspend fun applyRetention(context: Context, uid: String?, days: Int) {
        if (uid.isNullOrBlank()) return
        val cutoff = System.currentTimeMillis() - days.toLong() * 24L * 60L * 60L * 1000L
        NotificationsDb.get(context).dao().deleteOlderThan(uid, cutoff)
    }

    // --------------------------
    // datastore push preferences
    // --------------------------
    // push enabled means allow os level notifications
    // in app notifications list will still sync and store regardless

    private val KEY_PUSH_ENABLED = booleanPreferencesKey("push.enabled")
    private val KEY_PUSH_LIKES = booleanPreferencesKey("push.likes")
    private val KEY_PUSH_FOLLOWS = booleanPreferencesKey("push.follows")

    // optional not yet exposed in settings screen but used by engine defaults
    private val KEY_PUSH_COMMENTS = booleanPreferencesKey("push.comments")
    private val KEY_PUSH_REPLIES = booleanPreferencesKey("push.replies")

    // smart when user enables push set a since watermark to avoid spamming old backlog
    private val KEY_PUSH_ENABLED_SINCE_MS = longPreferencesKey("push.enabledSinceMs")

    // android 13 runtime permission prompt remember if we already asked once
    private val KEY_POST_NOTIF_ASKED = booleanPreferencesKey("push.postNotificationsAsked")

    fun pushEnabledFlow(ctx: Context): Flow<Boolean> =
        ctx.notifDataStore.data.map { it[KEY_PUSH_ENABLED] ?: true }

    fun pushLikesFlow(ctx: Context): Flow<Boolean> =
        ctx.notifDataStore.data.map { it[KEY_PUSH_LIKES] ?: true }

    fun pushFollowsFlow(ctx: Context): Flow<Boolean> =
        ctx.notifDataStore.data.map { it[KEY_PUSH_FOLLOWS] ?: true }

    // Optional flows (engine uses these, SettingsScreen doesn’t yet)
    fun pushCommentsFlow(ctx: Context): Flow<Boolean> =
        ctx.notifDataStore.data.map { it[KEY_PUSH_COMMENTS] ?: true }

    fun pushRepliesFlow(ctx: Context): Flow<Boolean> =
        ctx.notifDataStore.data.map { it[KEY_PUSH_REPLIES] ?: true }

    fun postNotificationsAskedFlow(ctx: Context): Flow<Boolean> =
        ctx.notifDataStore.data.map { it[KEY_POST_NOTIF_ASKED] ?: false }

    suspend fun pushEnabledSinceMs(ctx: Context): Long {
        return ctx.notifDataStore.data.map { it[KEY_PUSH_ENABLED_SINCE_MS] ?: 0L }
            .let { flow -> flow.firstValueBlocking(ctx) }
    }

    suspend fun setPushEnabled(ctx: Context, enabled: Boolean) {
        ctx.notifDataStore.edit { prefs ->
            prefs[KEY_PUSH_ENABLED] = enabled
            if (enabled) {
                // set watermark so enabling push does not send a large backlog
                val now = System.currentTimeMillis()
                prefs[KEY_PUSH_ENABLED_SINCE_MS] = now
            }
        }
    }

    suspend fun setPushLikes(ctx: Context, enabled: Boolean) {
        ctx.notifDataStore.edit { it[KEY_PUSH_LIKES] = enabled }
    }

    suspend fun setPushFollows(ctx: Context, enabled: Boolean) {
        ctx.notifDataStore.edit { it[KEY_PUSH_FOLLOWS] = enabled }
    }

    // Optional setters
    suspend fun setPushComments(ctx: Context, enabled: Boolean) {
        ctx.notifDataStore.edit { it[KEY_PUSH_COMMENTS] = enabled }
    }

    suspend fun setPushReplies(ctx: Context, enabled: Boolean) {
        ctx.notifDataStore.edit { it[KEY_PUSH_REPLIES] = enabled }
    }

    suspend fun setPostNotificationsAsked(ctx: Context, asked: Boolean) {
        ctx.notifDataStore.edit { it[KEY_POST_NOTIF_ASKED] = asked }
    }
}

// tiny helper to read one value from datastore in a suspend friendly way
// this prevents plumbing repetition across callers
private suspend fun <T> Flow<T>.firstValueBlocking(ctx: Context): T {
    // avoid importing kotlinx coroutines flow first in every file
    return first()
}