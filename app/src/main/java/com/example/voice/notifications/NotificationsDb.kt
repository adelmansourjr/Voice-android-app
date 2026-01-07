package com.example.voice.notifications

// local database for notifications
// stores notification rows and small state entries used by sync and ui
// design note
// keep db usage minimal and use a singleton to avoid multiple sqlite instances
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
  entities = [NotificationEntity::class, NotifStateEntity::class],
  version = 1,
  exportSchema = false
)
abstract class NotificationsDb : RoomDatabase() {
  abstract fun dao(): NotificationsDao

  companion object {
    @Volatile private var INSTANCE: NotificationsDb? = null

    fun get(context: Context): NotificationsDb {
      // thread safe lazy initialization
      return INSTANCE ?: synchronized(this) {
        INSTANCE ?: Room.databaseBuilder(
          context.applicationContext,
          NotificationsDb::class.java,
          "voice_notifications.db"
        ).build().also { INSTANCE = it }
      }
    }
  }
}