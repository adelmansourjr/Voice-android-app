package com.example.voice.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.voice.data.FirebaseRepo
import com.example.voice.data.MemoDoc
import com.example.voice.home.data.VoiceRepo
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MemoItem(
    val id: String,
    val doc: MemoDoc
)

class HomeViewModel : ViewModel() {
    // viewmodel for the home feed
    // this viewmodel exposes a shared state flow of memos for the ui to collect

    // feed of memos that is filtered by local block lists and exposed as memo items
    val feed: StateFlow<List<MemoItem>> = FirebaseRepo.memosFlow(limit = 50)
        .combine(VoiceRepo.blockedEitherFlow) { list, blocked ->
            if (blocked.isEmpty()) list
            else list.filterNot { (_, doc) -> doc.userUid != null && doc.userUid in blocked }
        }
        .map { list -> list.map { (id, doc) -> MemoItem(id, doc) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // header data exposing the viewers total likes
    // this is kept as a state flow so the header can react to live changes
    val myLikesCount: StateFlow<Int> = FirebaseRepo.myLikesCountFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    fun likedFlow(memoId: String) = FirebaseRepo.likedFlow(memoId)
    fun likeCountFlow(memoId: String) = FirebaseRepo.likeCountFlow(memoId)

    fun toggleLike(memoId: String) = viewModelScope.launch {
        // perform like toggle on a background coroutine via the repo
        FirebaseRepo.toggleLike(memoId)
    }
}