package com.example.voice.home.search

import com.example.voice.home.data.VoiceRepo
import com.example.voice.home.model.Memo
import com.example.voice.util.normalizeHandle
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.tasks.await

// repository for searching users and fetching public memos
// this file contains small helpers that wrap firestore queries
// the comments explain why each query is shaped this way and how results are mapped to ui models

class HomeSearchRepository {
    // lazily initialize firestore reference to avoid work on construction
    // using firebase ktxt firestore ensures the standard firestore client is used
    private val db by lazy { Firebase.firestore }

    // search for users by handle prefix
    // the api expects the raw user input string which we normalize using normalizeHandle
    // normalization returns null for empty or invalid handles so we bail out early
    // the query uses a unicode end marker to perform prefix range queries in firestore
    // ordering by handle and using startAt endAt is an efficient pattern for simple prefix searches
    suspend fun searchUsersByHandlePrefix(rawQuery: String, limit: Long = 25): List<SearchUserSummary> {
        val prefix = normalizeHandle(rawQuery) ?: return emptyList()
        // append high unicode to create an inclusive range for all strings starting with prefix
        val end = prefix + "\uf8ff"

        // run the firestore query and await the result on caller's coroutine
        val snap = db.collection("users")
            .orderBy("handle")
            .startAt(prefix)
            .endAt(end)
            .limit(limit)
            .get()
            .await()

        // map documents to the simple ui summary model
        // note that some fields may be missing so nulls are allowed here
        return snap.documents.map { d ->
            SearchUserSummary(
                uid = d.id,
                handle = d.getString("handle"),
                displayName = d.getString("displayName"),
                avatarUrl = d.getString("avatarUrl")
            )
        }
    }

    // fetch a snapshot of public memos using the voice repo helper
    // this delegates to voice repo to keep search responsibilities small
    // fetchPublicMemosOnce returns the server side feed transformed to ui memos
    suspend fun fetchPublicMemos(limit: Long = 200): List<Memo> {
        return VoiceRepo.fetchPublicMemosOnce(limit = limit)
    }
}
