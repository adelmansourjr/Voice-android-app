package com.example.voice.translate

// data models used by the translate speak feature
// request and response mirror the backend contract so the api layer is thin
// ui and repository layers map between these models and internal representations

data class TranslateSpeakRequest(
    val audioUrl: String,
    val targetLang: String,
    val voiceGender: String
)

data class TranslateSpeakResponse(
    val transcript: String,
    val detectedLang: String? = null,
    val translation: String,
    val ttsAudioBase64: String,
    val ttsMime: String
)

// enums provide a user friendly label and a code used by the backend
// labels are for display and codes are stable API values
enum class TranslateTargetLanguage(val label: String, val code: String) {
    English("English", "en"),
    Mandarin("Mandarin", "zh"),
    EgyptianArabic("Arabic", "ar-EG"),
    Hindi("Hindi", "hi"),
    French("French", "fr"),
    Spanish("Spanish", "es")
}

enum class TranslateVoiceGender(val label: String, val code: String) {
    Auto("Auto", "auto"),
    Female("Female", "female"),
    Male("Male", "male")
}

// internal result model after decoding base64 tts to bytes
// ttsmp3bytes is kept as bytes so callers can write it to a file or play it via a media source
data class TranslateSpeakResult(
    val transcript: String,
    val detectedLang: String?,
    val translation: String,
    val ttsMp3Bytes: ByteArray
)
