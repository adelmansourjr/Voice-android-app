package com.example.voice.translate

import android.content.Context
import android.util.Base64
import android.util.Log
import com.example.voice.BuildConfig
import com.google.firebase.auth.ktx.auth
import com.google.firebase.ktx.Firebase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

// repository handles network requests for translate speak and decodes the response
// design goals
// - keep api calls small and explicit
// - fail fast on misconfiguration such as missing base url
// - return decoded tts bytes so callers can write to file or play directly
object TranslateSpeakRepository {

    private const val TAG = "TranslateSpeakRepo"

    // moshi instance used by retrofit for json serialization
    private val moshi: Moshi by lazy {
        Moshi.Builder()
            .add(KotlinJsonAdapterFactory())
            .build()
    }

    // build a retrofit api client for the given base url
    // logging level is basic to avoid leaking sensitive headers while still capturing request lines
    private fun api(baseUrl: String): TranslateSpeakApi {
        val httpLogger = HttpLoggingInterceptor { msg ->
            // avoid logging authorization headers we only log basic request response lines
            Log.d(TAG, msg)
        }.apply {
            level = HttpLoggingInterceptor.Level.BASIC
        }

        val client = OkHttpClient.Builder()
            .addInterceptor(httpLogger)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(TranslateSpeakApi::class.java)
    }

    // main entry point to request a translation and tts audio from the remote service
    // context is accepted to match higher level call sites but network work does not use it directly
    suspend fun translateSpeak(
        context: Context,
        audioUrl: String,
        target: TranslateTargetLanguage,
        gender: TranslateVoiceGender
    ): TranslateSpeakResult {
        // the service base url is configured via build config
        // require checks provide fail fast behaviour during development
        val baseUrl = BuildConfig.TRANSLATE_SPEAK_BASE_URL.trim()
        require(baseUrl.isNotBlank()) {
            "Missing BuildConfig.TRANSLATE_SPEAK_BASE_URL. Set it to your Cloud Run service URL (must end with /)."
        }
        require(baseUrl.endsWith("/")) {
            "TRANSLATE_SPEAK_BASE_URL must end with '/'."
        }

        Log.d(TAG, "translateSpeak baseUrl=$baseUrl target=${target.code} gender=${gender.code} audioUrl=${audioUrl.take(160)}")

        // get an id token for the current user and pass it as bearer for server side auth
        val user = Firebase.auth.currentUser ?: error("You must be signed in")
        val token = user.getIdToken(false).await().token ?: error("Failed to get Firebase ID token")

        Log.d(TAG, "Firebase user uid=${user.uid} tokenLen=${token.length}")

        val request = TranslateSpeakRequest(
            audioUrl = audioUrl,
            targetLang = target.code,
            voiceGender = gender.code
        )

        // perform the network call and map common errors into readable exceptions
        val resp = try {
            api(baseUrl).translateSpeak(
                bearerToken = "Bearer $token",
                body = request
            )
        } catch (e: HttpException) {
            val code = e.code()
            val err = try {
                e.response()?.errorBody()?.string()?.take(2000)
            } catch (_: Throwable) {
                null
            }
            Log.e(TAG, "HTTP $code calling /translateSpeak. body=$err", e)
            throw IllegalStateException(
                buildString {
                    append("Translate failed (HTTP ")
                    append(code)
                    append(")")
                    if (!err.isNullOrBlank()) {
                        append(": ")
                        append(err)
                    }
                }
            )
        } catch (e: UnknownHostException) {
            Log.e(TAG, "DNS/UnknownHost calling translateSpeak (no internet or emulator DNS issue)", e)
            throw IllegalStateException(
                "Network/DNS error: cannot reach translate service. Check emulator internet/DNS.",
                e
            )
        } catch (e: IOException) {
            Log.e(TAG, "Network I/O error calling translateSpeak", e)
            throw IllegalStateException("Network error contacting translate service.", e)
        }

        // decode base64 tts audio on a default dispatcher to avoid blocking the io dispatcher
        val mp3Bytes = withContext(Dispatchers.Default) {
            Base64.decode(resp.ttsAudioBase64, Base64.DEFAULT)
        }

        // return an internal result model with decoded bytes for callers to persist or play
        return TranslateSpeakResult(
            transcript = resp.transcript,
            detectedLang = resp.detectedLang,
            translation = resp.translation,
            ttsMp3Bytes = mp3Bytes
        )
    }
}
