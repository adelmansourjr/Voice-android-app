package com.example.voice.auth

import android.util.Log
import android.util.Patterns
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.ktx.auth
import com.google.firebase.auth.userProfileChangeRequest
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestoreException.Code
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.ktx.firestore
import com.google.firebase.ktx.Firebase
import com.example.voice.util.PasswordPolicy
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import java.util.Locale
import kotlin.math.max

// authentication related helpers and repository functions
// this object centralizes firebase auth and firestore interactions used by the ui
// design goals
// - keep firestore writes deterministic and idempotent where possible
// - keep optimistic and defensive retry behavior for permission issues
// - provide simple flows for ui observation without introducing extra layers
// comments below explain why each helper exists and why the implementation is shaped like it is
object AuthRepo {
    // logging tag used for debug messages
    private const val TAG = "AuthRepo"

    private val auth: FirebaseAuth by lazy { Firebase.auth }
    private val db by lazy { Firebase.firestore }

    // regex used to validate username handles
    // this enforces lowercase letters digits and underscore and a reasonable length
    private val handleRegex = Regex("^[a-z0-9_]{3,20}$")

    // observable flow of the current firebase user
    // using callbackFlow lets the ui collect auth state without a dedicated view model
    // this keeps the auth observation simple and localized to the repository layer
    val userFlow: Flow<FirebaseUser?> = callbackFlow {
        val l = FirebaseAuth.AuthStateListener { trySend(it.currentUser) }
        auth.addAuthStateListener(l)
        awaitClose { auth.removeAuthStateListener(l) }
    }

    fun currentUser() = auth.currentUser
    fun signOut() = auth.signOut()

    // ------------------------
    // auth entry points
    // ------------------------

    suspend fun signIn(email: String, password: String) {
        require(email.isNotBlank() && Patterns.EMAIL_ADDRESS.matcher(email).matches()) { "Invalid email" }
        require(password.isNotBlank()) { "Password is required" }

        auth.signInWithEmailAndPassword(email.trim(), password).await()
        bootstrapUserDocs()
    }

    // ------------------------
    // handle helpers
    // helpers below normalize and produce stable handles for users
    // design choice
    // - when a desired handle is not available we generate a deterministic fallback
    // - using the uid suffix avoids runtime conflicts while keeping handles readable
    // ------------------------

    private fun normalizeDesiredHandle(input: String?): String? {
        val raw = input?.trim()?.removePrefix("@")?.trim()?.lowercase(Locale.US)
        return raw?.ifBlank { null }
    }

    private fun slugifyForHandle(input: String): String {
        val base = input.trim().lowercase(Locale.US)
        val cleaned = base.replace(Regex("[^a-z0-9_]+"), "_")
        return cleaned.replace(Regex("_+"), "_").trim('_')
    }

    private fun makeUidSuffixedHandle(base: String, uid: String): String {
        val suf = uid.takeLast(6).lowercase(Locale.US)
        val cleanBase = slugifyForHandle(base).ifBlank { "user" }

        val maxBaseLen = max(3, 20 - (1 + suf.length))
        val head = cleanBase.take(maxBaseLen)

        val candidate = "${head}_$suf".take(20)
        return if (handleRegex.matches(candidate)) candidate else "user_$suf"
    }

    // convert firestore errors into readable messages for logs
    // this keeps logging consistent and keeps error handling sites simple
    private fun firestoreMsg(e: Throwable): String {
        return when (e) {
            is FirebaseFirestoreException -> "${e.code.name}: ${e.message ?: "Firestore error"}"
            else -> e.message ?: e.toString()
        }
    }

    private fun isPermDenied(e: Throwable): Boolean {
        return (e as? FirebaseFirestoreException)?.code == Code.PERMISSION_DENIED
    }

    private suspend fun awaitFreshIdToken() {
        val u = auth.currentUser ?: return
        runCatching { u.getIdToken(true).await() }
            .onFailure { Log.w(TAG, "Token refresh failed (non-fatal): ${it.message}") }
    }

    private suspend fun <T> retryOnceOnPermDenied(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: Throwable) {
            if (isPermDenied(e)) {
                Log.w(TAG, "PERMISSION_DENIED -> refreshing token and retrying once...")
                awaitFreshIdToken()
                block()
            } else throw e
        }
    }

    // ------------------------
    // bootstrap and user document creation
    // ------------------------

    suspend fun bootstrapUserDocs(
        displayName: String? = null,
        avatarUrl: String? = null,
        dob: Timestamp? = null
    ) {
        val u = auth.currentUser ?: return
        Log.d(TAG, "bootstrapUserDocs uid=${u.uid}")

        awaitFreshIdToken()

        runCatching {
            ensureUserDocsExist(
                displayName = displayName,
                avatarUrl = avatarUrl,
                dob = dob
            )
        }.onFailure {
            Log.e(TAG, "bootstrapUserDocs failed: ${firestoreMsg(it)}", it)
        }
    }

    // ------------------------
    // single source of truth for user documents
    // this function ensures both public and private documents exist
    // design reasoning
    // - creating both documents in a single batch reduces race conditions
    // - reading from server ensures we do not overwrite existing immutable fields
    // - retry on permission denied covers short lived token expiry cases
    // ------------------------

    private suspend fun ensureUserDocsExist(
        displayName: String? = null,
        avatarUrl: String? = null,
        dob: Timestamp? = null
    ) {
        val user = auth.currentUser ?: return
        val uid = user.uid

        val dn = (displayName ?: user.displayName ?: "").trim().ifBlank { "User" }
        val desired = normalizeDesiredHandle(null) // not used here; signUp passes desired
        val handle = makeUidSuffixedHandle(desired ?: dn, uid)

        val usersRef = db.collection("users").document(uid)
        val privRef = db.collection("usersPrivate").document(uid)

        // guard firestore access with a retry wrapper that refreshes the id token
        retryOnceOnPermDenied {
            awaitFreshIdToken()

            val usersSnap = usersRef.get(Source.SERVER).await()
            val privSnap = privRef.get(Source.SERVER).await()

            // if both documents exist we avoid making updates to immutable fields
            // this protects fields like handle that should not be changed silently
            if (usersSnap.exists() && privSnap.exists()) return@retryOnceOnPermDenied

            val batch = db.batch()

            if (!usersSnap.exists()) {
                // users document payload contains only the allowed public keys
                val usersDoc: Map<String, Any?> = mapOf(
                    "displayName" to dn,
                    "handle" to handle,
                    "bio" to "",
                    "avatarUrl" to (avatarUrl?.takeIf { it.isNotBlank() }),
                    "accentHex" to null,
                    "createdAt" to FieldValue.serverTimestamp()
                )

                Log.d(TAG, "Batch creating users/$uid")
                batch.set(usersRef, usersDoc)
            }

            if (!privSnap.exists()) {
                // private document payload contains private or sensitive fields only
                val privDoc: Map<String, Any?> = mapOf(
                    "dob" to dob,
                    "createdAt" to FieldValue.serverTimestamp()
                )

                Log.d(TAG, "Batch creating usersPrivate/$uid")
                batch.set(privRef, privDoc)
            }

            batch.commit().await()
        }
    }

    // ------------------------
    // sign up deterministic handle
    // ------------------------

    suspend fun signUp(
        email: String,
        password: String,
        displayName: String,
        desiredHandle: String? = null,
        dob: Timestamp? = null
    ) {
        val dn = displayName.trim()
        require(dn.isNotBlank()) { "Display name is required" }
        require(email.isNotBlank() && Patterns.EMAIL_ADDRESS.matcher(email).matches()) { "Invalid email" }
        require(PasswordPolicy.isValid(password)) { PasswordPolicy.requirementText() }

        Log.d(TAG, "signUp requested displayName='$dn' desiredHandle='${desiredHandle ?: ""}'")

        val cred = auth.createUserWithEmailAndPassword(email.trim(), password).await()
        val user = cred.user ?: error("No user")
        val uid = user.uid

        try {
            user.updateProfile(userProfileChangeRequest { this.displayName = dn }).await()

            val normalizedDesired = normalizeDesiredHandle(desiredHandle)
            val base = if (normalizedDesired != null) {
                require(handleRegex.matches(normalizedDesired)) {
                    "Username must be 3–20 chars (lowercase letters, digits, underscore)."
                }
                normalizedDesired
            } else dn

            // if the user provided an explicit desired handle, try to use it verbatim
            // if it is not already taken on server otherwise fall back to the deterministic
            // uid suffixed handle to avoid collisions and preserve existing behavior
            val handle = if (normalizedDesired != null) {
                val taken = try {
                    db.collection("users").whereEqualTo("handle", normalizedDesired).limit(1)
                        .get(Source.SERVER).await().isEmpty().not()
                } catch (e: Exception) {
                    // if we can't check conservatively fall back to uid suffixed handle
                    Log.w(TAG, "Could not verify desired handle availability; falling back: ${e.message}")
                    true
                }

                if (!taken) normalizedDesired else makeUidSuffixedHandle(base, uid)
            } else {
                makeUidSuffixedHandle(base, uid)
            }

            Log.d(TAG, "signUp resolved handle='$handle' uid=$uid")

            awaitFreshIdToken()

            // create both docs in one batch with the exact handle we computed
            val usersRef = db.collection("users").document(uid)
            val privRef = db.collection("usersPrivate").document(uid)

            retryOnceOnPermDenied {
                awaitFreshIdToken()

                val batch = db.batch()

                val usersDoc: Map<String, Any?> = mapOf(
                    "displayName" to dn,
                    "handle" to handle,
                    "bio" to "",
                    "avatarUrl" to null,
                    "accentHex" to null,
                    "createdAt" to FieldValue.serverTimestamp()
                )

                val privDoc: Map<String, Any?> = mapOf(
                    "dob" to dob,
                    "createdAt" to FieldValue.serverTimestamp()
                )

                Log.d(TAG, "Batch creating users/$uid + usersPrivate/$uid")
                batch.set(usersRef, usersDoc)
                batch.set(privRef, privDoc)

                batch.commit().await()
            }

            Log.d(TAG, "signUp wrote users/$uid and usersPrivate/$uid")
        } catch (e: Exception) {
            Log.e(TAG, "signUp failed after auth create; uid=$uid -> ${firestoreMsg(e)}", e)
            throw e
        }
    }

    // ------------------------
    // avatar setter safe
    // ------------------------

    suspend fun setAvatarUrl(url: String) {
        val uid = auth.currentUser?.uid ?: error("Not signed in")

        // ensure docs exist first
        bootstrapUserDocs(avatarUrl = url)

        retryOnceOnPermDenied {
            awaitFreshIdToken()
            db.collection("users").document(uid).update("avatarUrl", url).await()
        }
    }

    // ------------------------
    // password reset
    // ------------------------

    suspend fun sendReset(email: String) {
        require(Patterns.EMAIL_ADDRESS.matcher(email).matches()) { "Invalid email" }
        auth.sendPasswordResetEmail(email.trim()).await()
    }

    // ------------------------
    // guest
    // ------------------------

    suspend fun signInGuest() {
        if (auth.currentUser == null) auth.signInAnonymously().await()
        bootstrapUserDocs(displayName = "Guest")
    }
}