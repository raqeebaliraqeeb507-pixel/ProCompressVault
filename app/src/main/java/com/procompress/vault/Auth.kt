package com.procompress.vault

import android.app.Activity
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Patterns
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseAuthInvalidCredentialsException
import com.google.firebase.auth.FirebaseAuthInvalidUserException
import com.google.firebase.auth.FirebaseAuthUserCollisionException
import com.google.firebase.auth.FirebaseAuthWeakPasswordException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential

data class Profile(val name: String, val email: String, val avatar: String?, val idToken: String? = null)

object Auth {
    private fun prefs(c: Context) = c.getSharedPreferences("auth", Context.MODE_PRIVATE)

    fun profile(c: Context): Profile? {
        val p = prefs(c)
        val e = p.getString("email", null) ?: return null
        accountUid(c, e)
        return Profile(p.getString("name", e) ?: e, e, p.getString("avatar", null), p.getString("idToken", null))
    }

    /** Permanent id for this account: the Firebase UID when signed in there, else one derived from the email. */
    fun accountUid(c: Context, email: String): String {
        val p = prefs(c)
        val id = Cloud.userId(c, email)
            ?: p.getString("uid", null)?.takeIf { p.getString("uidEmail", null) == email }
            ?: ("local_" + java.security.MessageDigest.getInstance("SHA-256")
                .digest(email.lowercase().toByteArray()).take(16).joinToString("") { "%02x".format(it) })
        p.edit().putString("uid", id).putString("uidEmail", email).apply()
        return id
    }

    fun online(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        val n = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun hash(password: String, salt: String) =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt.toByteArray(), 120_000, 256))
            .encoded.joinToString("") { "%02x".format(it) }

    private fun localAuth(c: Context, email: String, password: String, create: Boolean) {
        val p = c.getSharedPreferences("accounts", Context.MODE_PRIVATE)
        val saved = p.getString(email, null)
        if (create) {
            require(saved == null) { "An account with this email already exists. Sign in instead." }
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            check(p.edit().putString(email, "$salt:${hash(password, salt)}").commit()) { "Could not save the account." }
        } else {
            requireNotNull(saved) { "No offline account for this email on this phone. Create one first." }
            val (salt, expected) = saved.split(":")
            require(hash(password, salt) == expected) { "Wrong password." }
        }
    }

    suspend fun emailAuth(c: Context, rawEmail: String, password: String, create: Boolean, local: Boolean): Result<Profile> {
        val email = rawEmail.trim().lowercase()
        fun fail(m: String) = Result.failure<Profile>(Exception(m))
        if (!Patterns.EMAIL_ADDRESS.matcher(email).matches()) return fail("Enter a valid email address.")
        if (password.length < 6) return fail("Weak password: use at least 6 characters.")
        if (!local && !online(c)) return fail("You're offline. Connect, or use an offline account.")
        return try {
            if (local) withContext(Dispatchers.Default) { localAuth(c, email, password, create) }
            else Cloud.emailAuth(c, email, password, create)
            val p = Profile(email.substringBefore('@'), email, null)
            prefs(c).edit().putString("name", p.name).putString("email", p.email).remove("avatar").remove("idToken").apply()
            Result.success(p)
        } catch (e: Exception) {
            fail(when (e) {
                is FirebaseAuthWeakPasswordException -> "Weak password: ${e.reason ?: "choose a stronger one."}"
                is FirebaseAuthUserCollisionException -> "An account with this email already exists. Sign in instead."
                is FirebaseAuthInvalidUserException -> "No active account found for this email."
                is FirebaseAuthInvalidCredentialsException -> "Wrong email or password."
                is FirebaseNetworkException -> "Network error. Check your connection and try again."
                is FirebaseAuthException ->
                    if (e.errorCode == "ERROR_OPERATION_NOT_ALLOWED") "Email/Password sign-in is disabled in the Firebase console."
                    else e.message ?: "Sign-in failed."
                else -> e.message ?: "Sign-in failed."
            })
        }
    }

    /** null = verified, otherwise the message to show. */
    private suspend fun verifyUser(act: FragmentActivity): String? {
        // Android 9/10 (API 28-29) don't support STRONG together with DEVICE_CREDENTIAL.
        val allowed = DEVICE_CREDENTIAL or
            if (Build.VERSION.SDK_INT in 28..29) BIOMETRIC_WEAK else BIOMETRIC_STRONG
        if (BiometricManager.from(act).canAuthenticate(allowed) != BiometricManager.BIOMETRIC_SUCCESS)
            return "Set up a screen lock (PIN or fingerprint) in Android Settings first."
        return suspendCancellableCoroutine { cont ->
            val prompt = BiometricPrompt(act, ContextCompat.getMainExecutor(act),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (cont.isActive) cont.resume(null)
                    }
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        if (cont.isActive) cont.resume("Verification failed: $errString")
                    }
                })
            cont.invokeOnCancellation { prompt.cancelAuthentication() }
            prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
                .setTitle("Verify it's you")
                .setSubtitle("Unlock to connect your Google account")
                .setAllowedAuthenticators(allowed)
                .build())
        }
    }

    fun googleConfigured(c: Context): Boolean {
        val id = c.getString(R.string.default_web_client_id).trim()
        return id.isNotEmpty() && !id.startsWith("REPLACE_ME")
    }

    /** Local session for an account picked in Android's chooser (email only, not verified by Google). */
    fun saveDeviceAccount(c: Context, email: String): Profile {
        val p = Profile(email.substringBefore('@'), email, null)
        prefs(c).edit().putString("name", p.name).putString("email", p.email).remove("avatar").remove("idToken").apply()
        return p
    }

    suspend fun signIn(act: FragmentActivity): Result<Profile> {
        if (!online(act)) return Result.failure(Exception("انٹرنیٹ دستیاب نہیں۔ کنکشن آن کر کے دوبارہ کوشش کریں۔"))
        val clientId = act.getString(R.string.default_web_client_id).trim()
        return try {
            val opt = GetSignInWithGoogleOption.Builder(clientId).build()
            val res = CredentialManager.create(act)
                .getCredential(act, GetCredentialRequest.Builder().addCredentialOption(opt).build())
            val cred = res.credential
            if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val g = GoogleIdTokenCredential.createFrom(cred.data)
                val p = Profile(g.displayName ?: g.id.substringBefore('@'), g.id, g.profilePictureUri?.toString(), g.idToken)
                prefs(act).edit().putString("name", p.name).putString("email", p.email).putString("avatar", p.avatar).putString("idToken", p.idToken).apply()
                try { Cloud.signOut(act) } catch (_: Exception) {} // drop the previous account
                try { Cloud.firebaseSignIn(act, g.idToken) } catch (_: Exception) {}
                Result.success(p)
            } else Result.failure(Exception("Unsupported credential type"))
        } catch (e: Exception) {
            Result.failure(Exception(when (e) {
                is NoCredentialException -> "کوئی گوگل اکاؤنٹ دستیاب نہیں۔ فون کی سیٹنگز میں اکاؤنٹ شامل کریں اور ایپ کا SHA-1 رجسٹر ہونا چیک کریں۔"
                is GetCredentialCancellationException -> "گوگل سائن ان منسوخ ہو گیا۔"
                else -> "گوگل سائن ان ناکام: ${e.message}"
            }))
        }
    }

    suspend fun signOut(act: Activity) {
        try { CredentialManager.create(act).clearCredentialState(ClearCredentialStateRequest()) } catch (_: Exception) {}
        Cloud.signOut(act)
        prefs(act).edit().clear().apply()
    }
}
