package com.example.voice.home.search

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.model.Memo
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

// viewmodel that powers the home search overlay and logic
// responsibilities
//  - expose a ui state flow for the overlay composable
//  - manage debounced searches for users and posts
//  - keep results filtered by blocked users
//  - maintain a small in memory cache for post search

class HomeSearchViewModel(
    private val app: Application,
    private val repo: HomeSearchRepository
) : ViewModel() {

    // ui state observed by the overlay
    private val _ui = MutableStateFlow(HomeSearchUiState())
    val ui: StateFlow<HomeSearchUiState> = _ui.asStateFlow()

    // recents are stored in a small datastore and exposed as a state flow
    // stateIn shares the flow with the viewmodel lifecycle and avoids extra collectors
    val recents: StateFlow<List<SearchUserSummary>> =
        SearchRecentsStore.recentsFlow(app.applicationContext)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // internal job handles and caches
    private var searchJob: Job? = null
    private var memosCache: List<Memo>? = null
    private var memosLoadJob: Job? = null

    init {
        // keep recents in the ui state
        viewModelScope.launch {
            recents.collect { list ->
                _ui.update { it.copy(recents = list) }
            }
        }

        // observe blocked set and apply filters to any cached or visible results
        viewModelScope.launch {
            VoiceRepo.blockedEitherFlow.collect { blocked ->
                memosCache = memosCache?.filterNot { it.ownerUid != null && it.ownerUid in blocked }
                _ui.update { cur ->
                    if (cur.postResults.isEmpty()) cur
                    else cur.copy(postResults = cur.postResults.filterNot { it.ownerUid != null && it.ownerUid in blocked })
                }
            }
        }
    }

    // ui helpers invoked by the composable to control active state
    fun setActive(focused: Boolean) {
        _ui.update { cur ->
            val shouldBeActive = focused || cur.query.isNotBlank()
            cur.copy(active = shouldBeActive)
        }
    }

    // update query and schedule a debounced search
    fun setQuery(value: String) {
        _ui.update { it.copy(query = value, error = null) }
        if (value.isBlank()) {
            _ui.update { it.copy(userResults = emptyList(), postResults = emptyList(), loading = false) }
            // if not focused, HomeScreen will call setActive(false) via focus change
            return
        }
        scheduleSearch()
    }

    // change search mode and re run search if needed
    fun setMode(mode: SearchMode) {
        _ui.update { it.copy(mode = mode, error = null) }
        if (_ui.value.query.isNotBlank()) scheduleSearch()
    }

    // user opened a profile from the search results
    // record the recent for quick access later
    fun onUserOpened(user: SearchUserSummary) {
        viewModelScope.launch {
            SearchRecentsStore.addRecent(app.applicationContext, user)
        }
    }

    // close the overlay and optionally clear the query state
    fun close(clearQuery: Boolean = true) {
        searchJob?.cancel()
        _ui.update { cur ->
            if (clearQuery) {
                cur.copy(
                    active = false,
                    query = "",
                    userResults = emptyList(),
                    postResults = emptyList(),
                    loading = false,
                    error = null,
                    mode = SearchMode.USERS
                )
            } else {
                cur.copy(active = false)
            }
        }
    }

    // debounce and schedule the actual search work
    private fun scheduleSearch() {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            val snapshot = _ui.value
            val q = snapshot.query
            if (q.isBlank()) return@launch

            // small debounce to avoid spamming datastore on every keystroke
            delay(250)

            when (_ui.value.mode) {
                SearchMode.USERS -> runUsersSearch(_ui.value.query)
                SearchMode.POSTS -> runPostsSearch(_ui.value.query)
            }
        }
    }

    // run a users prefix search and filter out blocked uids
    private suspend fun runUsersSearch(query: String) {
        _ui.update { it.copy(loading = true, error = null, postResults = emptyList()) }
        try {
            val blocked = VoiceRepo.blockedEitherFlow.value
            val users = repo.searchUsersByHandlePrefix(query)
                .filterNot { it.uid.isNotBlank() && it.uid in blocked }
            _ui.update { it.copy(userResults = users, loading = false) }
        } catch (e: Exception) {
            _ui.update { it.copy(userResults = emptyList(), loading = false, error = e.message) }
        }
    }

    // ensure a cache of public memos exists for post searching
    // cache is small and loaded on demand to avoid a network call per keystroke
    private suspend fun ensureMemosLoaded() {
        if (memosCache != null) return
        if (memosLoadJob?.isActive == true) {
            memosLoadJob?.join()
            return
        }
        memosLoadJob = viewModelScope.launch {
            try {
                memosCache = repo.fetchPublicMemos(limit = 200)
            } catch (_: Exception) {
                memosCache = emptyList()
            }
        }
        memosLoadJob?.join()
    }

    // run a simple in memory full text search across title display name and handle
    // note that this is a best effort search optimized for small result sets
    private suspend fun runPostsSearch(query: String) {
        _ui.update { it.copy(loading = true, error = null, userResults = emptyList()) }
        try {
            ensureMemosLoaded()
            val q = query.trim().lowercase()
            val blocked = VoiceRepo.blockedEitherFlow.value
            val list = (memosCache ?: emptyList())
                .asSequence()
                .filterNot { it.ownerUid != null && it.ownerUid in blocked }
                .filter { memo ->
                val hay = buildString {
                    append(memo.title.lowercase())
                    append(' ')
                    append(memo.displayName.lowercase())
                    append(' ')
                    append(memo.handle.lowercase())
                }
                hay.contains(q)
                }
                .toList()

            // best effort discover whether any owners have blocked me
            VoiceRepo.trackBlockStatusesWith(list.mapNotNull { it.ownerUid })
            _ui.update { it.copy(postResults = list, loading = false) }
        } catch (e: Exception) {
            _ui.update { it.copy(postResults = emptyList(), loading = false, error = e.message) }
        }
    }

    class Factory(
        private val app: Application,
        private val repo: HomeSearchRepository = HomeSearchRepository()
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(HomeSearchViewModel::class.java)) {
                @Suppress("UNCHECKED_CAST")
                return HomeSearchViewModel(app, repo) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}
