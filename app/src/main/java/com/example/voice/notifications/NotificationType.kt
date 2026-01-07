package com.example.voice.notifications

// notification types used by backend and local store
// keep types small and stable so migration remains simple
enum class NotificationType {
  FOLLOW,
  LIKE,          // liked your memo or post
  COMMENT,       // commented on your memo
  REPLY,         // replied to your comment
  REPLY_TO_REPLY,// replied to your reply
  LIKE_COMMENT,  // liked your comment
  LIKE_REPLY     // liked your reply
}