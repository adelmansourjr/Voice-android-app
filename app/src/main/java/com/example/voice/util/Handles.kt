package com.example.voice.util

/*
 helpers for normalizing and formatting user handles

 conventions and rationale
 - handles are stored in firestore without the leading at sign to keep storage simple
 - ui displays always include the leading at sign for familiarity
 - normalization lowercases and trims whitespace to provide a canonical form
 - removePrefix handles inputs that already include the leading at sign from external sources
 - returning null for blank values lets callers decide how to show unknown users
*/
fun normalizeHandle(raw: String?): String? {
    // run a series of safe transforms and return null for empty results
    val cleaned = raw
        // trim leading and trailing whitespace from user input
        ?.trim()
        // accept inputs with or without leading at sign and remove it for storage
        ?.removePrefix("@")
        // trim again in case whitespace followed the at sign
        ?.trim()
        // convert to lowercase to create a canonical handle representation
        ?.lowercase()

    // if the result is blank return null this signals no valid handle
    return cleaned?.takeIf { it.isNotBlank() }
}

// format a handle for display in the ui always include the leading at sign
// when the normalized handle is missing return a safe placeholder
fun displayHandle(raw: String?): String {
    val h = normalizeHandle(raw)
    return if (h.isNullOrBlank()) "@user" else "@$h"
}
