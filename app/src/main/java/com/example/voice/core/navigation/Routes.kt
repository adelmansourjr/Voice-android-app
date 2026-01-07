package com.example.voice.core.navigation

import com.example.voice.profile.RelationMode

// centralized route definitions and helpers for navigation
// this object keeps route strings in one place so navigation is consistent across the app
// design goals
// - avoid hardcoding route fragments in multiple screens
// - provide convenience builders for routes that include optional query parameters
// - keep route paths stable to allow deep linking and testing
object Routes {
    // core top level tabs
    const val HOME = "home"
    const val UPLOAD = "upload"
    const val PROFILE = "profile"

    // other top level destinations
    const val SETTINGS = "settings"
    const val BLOCKED_USERS = "blockedUsers"

    // user profile route with path parameter for the user id
    // this is used by the nav graph to bind a user profile screen for a given id
    const val USER_PROFILE = "userProfile/{userId}"

    // variant of the user profile route that optionally highlights a memo
    // the highlight memo id is passed as a query parameter to avoid changing the path
    const val USER_PROFILE_WITH_HIGHLIGHT = "userProfile/{userId}?highlightMemoId={highlightMemoId}"

    const val NOTIFICATIONS = "notifications"

    // comments route with path argument memo id and optional comment and reply ids
    // the helper below builds this route when launching the comments screen
    const val COMMENTS = "comments/{memoId}?commentId={commentId}&replyId={replyId}"

    // current users profile route supporting optional highlight query param
    const val PROFILE_WITH_HIGHLIGHT = "profile?highlightMemoId={highlightMemoId}"

    // follow list route with owner uid and relation type in the path
    // using a path segment for the relation type keeps the nav route simple to match
    const val FOLLOW_LIST = "followList/{ownerUid}/{type}"

    // build a comments route for a concrete memo id with optional comment and reply ids
    // behavior
    // - always include the memo id in the path
    // - only include query params that are not blank to keep urls minimal
    fun commentsRoute(memoId: String, commentId: String? = null, replyId: String? = null): String {
        val base = "comments/$memoId"
        val params = buildList {
            if (!commentId.isNullOrBlank()) add("commentId=$commentId")
            if (!replyId.isNullOrBlank()) add("replyId=$replyId")
        }
        return if (params.isEmpty()) base else base + "?" + params.joinToString("&")
    }

    // build a follow list route for an owner and a relation mode
    // using `type.name.lowercase()` keeps the route stable and predictable
    fun followListRoute(ownerUid: String, type: RelationMode): String =
        "followList/$ownerUid/${type.name.lowercase()}"
}
