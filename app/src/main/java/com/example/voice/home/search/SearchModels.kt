
package com.example.voice.home.search

import com.example.voice.home.model.Memo

// small models for the home search ui
// these are plain data carriers and intentionally minimal
// they are used by HomeSearchViewModel and the overlay ui

enum class SearchMode { USERS, POSTS }

data class SearchUserSummary(
    val uid: String,
    val handle: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null
)

data class HomeSearchUiState(
    val active: Boolean = false,
    val query: String = "",
    val mode: SearchMode = SearchMode.USERS,
    val recents: List<SearchUserSummary> = emptyList(),
    val userResults: List<SearchUserSummary> = emptyList(),
    val postResults: List<Memo> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null
)
