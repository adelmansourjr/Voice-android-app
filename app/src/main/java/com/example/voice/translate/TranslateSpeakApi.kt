package com.example.voice.translate

// retrofit service interface for the translate speak backend endpoint
// this service is narrowly focused on a single rpc style endpoint that accepts
// an audio url and returns a transcript translation and tts payload
// the api expects an authorization header containing a bearer token
// the caller is responsible for building the correct bearer header value
// network errors and http errors are propagated as exceptions for callers to handle

import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST

interface TranslateSpeakApi {
    // translateSpeak performs speech to text then translates and returns a tts audio blob
    // request body includes a public or signed audio url target language and voice gender
    // response contains a base64 encoded tts audio string and its mime type
    @POST("translateSpeak")
    suspend fun translateSpeak(
        @Header("Authorization") bearerToken: String,
        @Body body: TranslateSpeakRequest
    ): TranslateSpeakResponse
}
