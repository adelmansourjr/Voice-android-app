package com.example.voice.notifications

// room dao for notifications local store
// this dao exposes flows and suspend helpers used by ui and sync layers
// design notes
// provide a streaming source for timeline reads and compact helpers for maintenance
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface NotificationsDao {

  // notifications queries and helpers
  // these queries are optimized for per user reads and pruning
  @Query("""
    SELECT * FROM notifications
    WHERE userUid = :uid
    ORDER BY createdAtMs DESC
  """)
  fun notificationsFlow(uid: String): Flow<List<NotificationEntity>>

  @Query("""
    SELECT * FROM notifications
    WHERE userUid = :uid
    ORDER BY createdAtMs DESC
    LIMIT :limit
  """)
  suspend fun getLatest(uid: String, limit: Int): List<NotificationEntity>

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertIgnore(list: List<NotificationEntity>): List<Long>

  // mark a list of ids as already posted to system notifications

  @Query("""
    UPDATE notifications
    SET pushed = 1
    WHERE userUid = :uid AND id IN (:ids)
  """)
  suspend fun markPushed(uid: String, ids: List<String>)

  @Query("""
    UPDATE notifications
    SET seen = 1
    WHERE userUid = :uid AND id = :id
  """)
  suspend fun markSeen(uid: String, id: String)

  @Query("""
    UPDATE notifications
    SET seen = 1
    WHERE userUid = :uid
  """)
  suspend fun markAllSeen(uid: String)

  @Query("""
    DELETE FROM notifications
    WHERE userUid = :uid AND id NOT IN (
      SELECT id FROM notifications
      WHERE userUid = :uid
      ORDER BY createdAtMs DESC
      LIMIT :maxItems
    )
  """)
  suspend fun trimToMax(uid: String, maxItems: Int)

  @Query("""
    DELETE FROM notifications
    WHERE userUid = :uid AND createdAtMs < :olderThanMs
  """)
  suspend fun deleteOlderThan(uid: String, olderThanMs: Long)

  @Query("""
    DELETE FROM notifications
    WHERE userUid = :uid
  """)
  suspend fun deleteAll(uid: String)

  // small key value state used for watermark tracking and syncing
  @Query("SELECT valueMs FROM notif_state WHERE `key` = :key LIMIT 1")
  suspend fun getState(key: String): Long?

  @Query("DELETE FROM notif_state")
  suspend fun clearAllState()

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun putState(state: NotifStateEntity)
}