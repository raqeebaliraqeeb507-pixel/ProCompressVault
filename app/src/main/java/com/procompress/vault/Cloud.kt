package com.procompress.vault

import android.content.Context
import android.net.Uri
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class CloudFile(val name: String, val size: Long)

/** Firebase Storage backend, initialised from strings.xml (no google-services.json needed).
 *  Swap this object for a Google Drive implementation if preferred; the UI only uses these 5 functions. */
object Cloud {
    fun configured(c: Context) = listOf(R.string.firebase_app_id, R.string.firebase_api_key,
        R.string.firebase_project_id, R.string.firebase_storage_bucket)
        .all { c.getString(it).let { v -> v.isNotBlank() && !v.startsWith("REPLACE_ME") } }

    @Synchronized
    private fun app(c: Context): FirebaseApp? {
        if (!configured(c)) return null
        FirebaseApp.getApps(c).firstOrNull { it.name == "vault" }?.let { return it }
        val o = FirebaseOptions.Builder()
            .setApplicationId(c.getString(R.string.firebase_app_id))
            .setApiKey(c.getString(R.string.firebase_api_key))
            .setProjectId(c.getString(R.string.firebase_project_id))
            .setStorageBucket(c.getString(R.string.firebase_storage_bucket))
            .build()
        return FirebaseApp.initializeApp(c.applicationContext, o, "vault")
    }

    /** Firebase UID, only if Firebase's restored session belongs to this email. Null when keys are missing. */
    fun userId(c: Context, email: String): String? = runCatching {
        app(c)?.let { FirebaseAuth.getInstance(it).currentUser }?.takeIf { it.email.equals(email, ignoreCase = true) }?.uid
    }.getOrNull()

    suspend fun firebaseSignIn(c: Context, idToken: String) {
        val a = app(c) ?: return
        FirebaseAuth.getInstance(a).signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await()
    }

    suspend fun emailAuth(c: Context, email: String, password: String, create: Boolean) {
        val auth = FirebaseAuth.getInstance(app(c) ?: throw IllegalStateException("Firebase is not configured"))
        if (create) auth.createUserWithEmailAndPassword(email, password).await()
        else auth.signInWithEmailAndPassword(email, password).await()
    }

    fun signOut(c: Context) { app(c)?.let { FirebaseAuth.getInstance(it).signOut() } }

    private fun uid(c: Context) = app(c)?.let { FirebaseAuth.getInstance(it).currentUser?.uid }

    suspend fun list(c: Context): List<CloudFile> {
        val u = uid(c) ?: throw Exception("کلاؤڈ کے لیے Email sign in (آن لائن اکاؤنٹ) یا مکمل Google sign-in کریں۔")
        val r = FirebaseStorage.getInstance(app(c)!!).reference.child("users/$u").listAll().await()
        return r.items.map { CloudFile(it.name, runCatching { it.metadata.await().sizeBytes }.getOrDefault(0L)) }
    }

    suspend fun upload(c: Context, f: File, onProgress: (Int) -> Unit) {
        val u = uid(c) ?: throw Exception("کلاؤڈ میں لاگ اِن نہیں۔ دوبارہ سائن اِن کریں۔")
        val ref = FirebaseStorage.getInstance(app(c)!!).reference.child("users/$u/${f.name}")
        suspendCancellableCoroutine<Unit> { cont ->
            val task = ref.putFile(Uri.fromFile(f))
            task.addOnProgressListener { onProgress((100L * it.bytesTransferred / it.totalByteCount.coerceAtLeast(1)).toInt()) }
                .addOnSuccessListener { cont.resume(Unit) }
                .addOnFailureListener { cont.resumeWithException(it) }
            cont.invokeOnCancellation { task.cancel() }
        }
    }
}

/** On-phone library used while online cloud isn't available. It is not a backup: uninstalling removes it. */
object LocalLibrary {
    private fun dir(c: Context, uid: String) = File(c.filesDir, "cloud_library/$uid").apply { mkdirs() }

    fun files(c: Context, uid: String): List<File> =
        dir(c, uid).listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".part") }

    fun add(c: Context, uid: String, source: File) {
        val part = File(dir(c, uid), source.name + ".part")
        try {
            source.copyTo(part, overwrite = true, bufferSize = 64 * 1024)
            check(part.length() == source.length() && part.renameTo(File(dir(c, uid), source.name))) { "Copy incomplete" }
        } finally { part.delete() }
    }
}
