package com.procompress.vault

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential

data class Profile(val name: String, val email: String, val avatar: String?)

object Auth {
    private fun prefs(c: Context) = c.getSharedPreferences("auth", Context.MODE_PRIVATE)

    fun profile(c: Context): Profile? {
        val p = prefs(c)
        val e = p.getString("email", null) ?: return null
        return Profile(p.getString("name", e) ?: e, e, p.getString("avatar", null))
    }

    fun online(c: Context): Boolean {
        val cm = c.getSystemService(ConnectivityManager::class.java) ?: return false
        val n = cm.activeNetwork ?: return false
        return cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    suspend fun signIn(act: Activity): Result<Profile> {
        if (!online(act)) return Result.failure(Exception("You're offline. Connect to the internet to sign in."))
        return try {
            val opt = GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(false)
                .setServerClientId(act.getString(R.string.default_web_client_id))
                .build()
            val res = CredentialManager.create(act)
                .getCredential(act, GetCredentialRequest.Builder().addCredentialOption(opt).build())
            val cred = res.credential
            if (cred is CustomCredential && cred.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                val g = GoogleIdTokenCredential.createFrom(cred.data)
                val p = Profile(g.displayName ?: g.id.substringBefore('@'), g.id, g.profilePictureUri?.toString())
                prefs(act).edit().putString("name", p.name).putString("email", p.email).putString("avatar", p.avatar).apply()
                try { Cloud.firebaseSignIn(act, g.idToken) } catch (_: Exception) {}
                Result.success(p)
            } else Result.failure(Exception("Unsupported credential type"))
        } catch (e: Exception) {
            Result.failure(Exception(e.message ?: "Sign-in cancelled"))
        }
    }

    suspend fun signOut(act: Activity) {
        try { CredentialManager.create(act).clearCredentialState(ClearCredentialStateRequest()) } catch (_: Exception) {}
        Cloud.signOut(act)
        prefs(act).edit().clear().apply()
    }
}
