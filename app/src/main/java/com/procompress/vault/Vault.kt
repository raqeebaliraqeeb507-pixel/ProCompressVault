package com.procompress.vault

import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom

fun fmt(b: Long): String =
    if (b >= (1L shl 30)) "%.2f GB".format(b / 1073741824.0) else "%.0f MB".format(b / 1048576.0)

object Vault {
    private fun prefs(c: Context) = c.getSharedPreferences("vault", Context.MODE_PRIVATE)
    fun dir(c: Context) = File(c.filesDir, "vault").apply { mkdirs() }
    fun compressedDir(c: Context) = File(c.filesDir, "compressed").apply { mkdirs() }
    /** Unencrypted videos moved in from Compress; skips the encrypted-vault index files. */
    fun plainFiles(c: Context) = dir(c).listFiles().orEmpty().filter { it.isFile && !it.name.startsWith("index_") && !it.name.startsWith(".") }
    fun hasPin(c: Context) = prefs(c).contains("hash")

    private fun hash(salt: String, pin: String) =
        MessageDigest.getInstance("SHA-256").digest((salt + pin).toByteArray()).joinToString("") { "%02x".format(it) }

    fun setPin(c: Context, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        prefs(c).edit().putString("salt", salt).putString("hash", hash(salt, pin)).apply()
    }

    fun check(c: Context, pin: String): Boolean {
        val p = prefs(c)
        return hash(p.getString("salt", "") ?: "", pin) == p.getString("hash", null)
    }

    fun moveIn(c: Context, f: File): Boolean {
        val d = File(dir(c), f.name)
        if (f.renameTo(d)) return true
        return try { f.copyTo(d, true); f.delete(); true } catch (e: Exception) { false }
    }

    fun saveToGallery(c: Context, f: File, origBytes: Long = 0): Uri? {
        val cr = c.contentResolver
        var u: Uri? = null
        return try {
            val v = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, f.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$GALLERY_FOLDER")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                } else {
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), GALLERY_FOLDER).apply { mkdirs() }
                    put(MediaStore.Video.Media.DATA, File(dir.apply { mkdirs() }, f.name).absolutePath)
                }
            }
            val item = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return null
            u = item
            cr.openOutputStream(item)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
            if (Build.VERSION.SDK_INT >= 29)
                cr.update(item, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0); put(MediaStore.Video.Media.SIZE, f.length()) }, null, null)
            Tracker.add(c, f.name, item.toString(), f.absolutePath, origBytes, f.length())
            item
        } catch (e: Exception) { u?.let { runCatching { cr.delete(it, null, null) } }; null }
    }

    fun deleteOriginal(c: Context, uri: Uri, launch: (IntentSender) -> Unit, done: (Boolean) -> Unit) {
        try { if (DocumentsContract.deleteDocument(c.contentResolver, uri)) { done(true); return } } catch (_: Exception) {}
        try { if (c.contentResolver.delete(uri, null, null) > 0) { done(true); return } } catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                val m = MediaStore.getMediaUri(c, uri)
                if (m != null) { launch(MediaStore.createDeleteRequest(c.contentResolver, listOf(m)).intentSender); return }
            } catch (_: Exception) {}
        }
        done(false)
    }

    fun canBio(c: Context) =
        BiometricManager.from(c).canAuthenticate(BIOMETRIC_STRONG or BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS

    fun promptBio(a: FragmentActivity, onOk: () -> Unit) {
        val p = BiometricPrompt(a, ContextCompat.getMainExecutor(a), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onOk()
        })
        p.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock")
                .setNegativeButtonText("Cancel")
                .setAllowedAuthenticators(BIOMETRIC_STRONG or BIOMETRIC_WEAK)
                .build()
        )
    }
}

/** Local record of videos this app compressed and saved (name, gallery URI, file path, sizes, time). */
object Tracker {
    private fun p(c: Context) = c.getSharedPreferences("tracked", Context.MODE_PRIVATE)
    fun add(c: Context, name: String, uri: String, path: String, orig: Long, comp: Long) {
        val a = JSONArray(p(c).getString("items", "[]"))
        a.put(JSONObject().put("name", name).put("uri", uri).put("path", path)
            .put("orig", orig).put("comp", comp).put("time", System.currentTimeMillis()))
        p(c).edit().putString("items", a.toString()).apply()
    }
    fun all(c: Context): List<JSONObject> {
        val a = JSONArray(p(c).getString("items", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }
    }
}
