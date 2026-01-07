package com.example.voice.notifications

// notifications database entities
// this file defines the persisted shapes used by the local notifications store
// design note
// keep a compact set of fields to support dedupe, ordering, read state and os push tracking

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
  tableName = "notifications",
  indices = [
    // index for fast queries by user and creation time for timeline reads
    Index(value = ["userUid", "createdAtMs"]),
    // index to efficiently filter unread items in ui lists
    Index(value = ["userUid", "seen"]),
    // index to find items not yet posted to system notifications
    Index(value = ["userUid", "pushed"])
  ]
)
data class NotificationEntity(
  @PrimaryKey val id: String,         // stable dedupe id used to avoid duplicate events
  val userUid: String,                // recipient user id for scoping notifications
  val type: NotificationType,

  // optional contextual ids depending on the notification type
  val actorUid: String?,              // actor who performed the action
  val memoId: String?,                // related memo id when applicable
  val commentId: String?,             // related comment id when applicable
  val replyId: String?,               // related reply id when applicable

  val createdAtMs: Long,              // event timestamp in milliseconds
  val seen: Boolean,                  // whether the user saw the notification in ui
  val pushed: Boolean                 // whether the event was shown as a system notification
)

@Entity(tableName = "notif_state")
data class NotifStateEntity(
  @PrimaryKey val key: String,        // e g followers uid or memo likes key formats for small state entries
  val valueMs: Long
)