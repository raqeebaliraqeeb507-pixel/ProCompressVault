package com.procompress.vault

import androidx.compose.ui.Modifier

import android.app.Activity
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.unit.dp
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.documentfile.provider.DocumentFile
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.procompress.vault.vault.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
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

/** A backup destination: flat files named by SHA-256, plus manifest.json. */
private interface Target {
    fun sizes(): Map<String, Long>
    fun read(name: String): InputStream
    fun put(name: String, length: Long, source: () -> InputStream)
}

private class FolderTarget(val c: Context, tree: Uri, hash: String) : Target {
    private fun DocumentFile.child(n: String) = findFile(n) ?: createDirectory(n) ?: error("فولڈر نہیں بن سکا")
    private val dir = DocumentFile.fromTreeUri(c, tree)!!.child("ProCompressVault_Backup").child(hash).child("vault")
    override fun sizes() = dir.listFiles().associate { (it.name ?: "") to it.length() }
    override fun read(name: String) = c.contentResolver.openInputStream(dir.findFile(name)!!.uri)!!
    override fun put(name: String, length: Long, source: () -> InputStream) {
        val f = dir.findFile(name) ?: dir.createFile("application/octet-stream", name)!!
        source().use { i -> c.contentResolver.openOutputStream(f.uri, "wt")!!.use { i.copyTo(it, 64 * 1024) } }
    }
}

/** Google Drive hidden app folder (drive.appdata). */
private class DriveTarget(val token: String, email: String) : Target {
    private val api = "https://www.googleapis.com/drive/v3"
    private val ids = HashMap<String, String>()
    private fun open(url: String, method: String = "GET") = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method; setRequestProperty("Authorization", "Bearer $token")
    }
    private fun HttpURLConnection.ok() = apply { check(responseCode in 200..299) { "Drive error $responseCode" } }
    private fun json(url: String) = JSONObject(open(url).ok().inputStream.bufferedReader().use { it.readText() })

    init {
        val owner = json("$api/about?fields=user(emailAddress)").getJSONObject("user").getString("emailAddress")
        check(owner.equals(email, true)) { "Drive کا اکاؤنٹ ($owner) سائن اِن Gmail سے مختلف ہے" }
    }
    override fun sizes(): Map<String, Long> {
        val out = HashMap<String, Long>()
        var page = ""
        do {
            val r = json("$api/files?spaces=appDataFolder&pageSize=1000&fields=nextPageToken,files(id,name,size)$page")
            val a = r.getJSONArray("files")
            for (i in 0 until a.length()) a.getJSONObject(i).let { ids[it.getString("name")] = it.getString("id"); out[it.getString("name")] = it.optLong("size") }
            page = r.optString("nextPageToken").let { if (it.isEmpty()) "" else "&pageToken=$it" }
        } while (page.isNotEmpty())
        return out
    }
    override fun read(name: String): InputStream = open("$api/files/${ids[name]}?alt=media").ok().inputStream
    override fun put(name: String, length: Long, source: () -> InputStream) {
        val start = open("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable", "POST")
        start.doOutput = true
        start.setRequestProperty("Content-Type", "application/json")
        start.outputStream.use { it.write("""{"name":"$name","parents":["appDataFolder"]}""".toByteArray()) }
        val up = open(start.ok().getHeaderField("Location"), "PUT")
        up.doOutput = true
        up.setFixedLengthStreamingMode(length)
        source().use { i -> up.outputStream.use { i.copyTo(it, 64 * 1024) } }
        up.ok()
        ids[name]?.let { open("$api/files/$it", "DELETE").ok().responseCode } // old version, only after the new one is up
    }
}

object Backup {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    var status by mutableStateOf("")
    fun hash(email: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(email.trim().lowercase().toByteArray()).joinToString("") { "%02x".format(it) }
    fun prefs(c: Context) = c.getSharedPreferences("backup", Context.MODE_PRIVATE)
    fun request() = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.appdata"))).build()

    private fun manifest(t: Target, have: Map<String, Long>) =
        if ("manifest.json" in have) JSONObject(t.read("manifest.json").bufferedReader().use { it.readText() }) else JSONObject()

    /** Adds missing videos; entries already in the manifest are kept (a fresh install never wipes them). */
    private fun push(c: Context, t: Target) {
        val store = localVaultStore(c)
        val have = t.sizes()
        val index = manifest(t, have)
        for (v in store.videos.filter { it.mime.startsWith("video/") }) {
            val f = store.plain(v)
            if (!f.exists()) continue
            val key = v.sha.ifEmpty { v.id }
            if (have[key] != f.length()) t.put(key, f.length()) { f.inputStream() }
            index.put(key, JSONObject().put("name", v.name).put("size", f.length()).put("sha", v.sha)
                .put("folder", store.folders.firstOrNull { it.id == v.folderId }?.name ?: ""))
        }
        val bytes = index.toString().toByteArray()
        t.put("manifest.json", bytes.size.toLong()) { bytes.inputStream() }
    }

    private fun targets(c: Context, email: String, token: String?): List<Pair<String, () -> Target>> = listOfNotNull(
        token?.let { t -> "Google Drive" to { DriveTarget(t, email) as Target } },
        prefs(c).getString("tree", null)?.let { u -> "فون بیک اپ" to { FolderTarget(c, Uri.parse(u), hash(email)) as Target } })

    private suspend fun silentToken(c: Context) = runCatching {
        Identity.getAuthorizationClient(c).authorize(request()).await().takeIf { !it.hasResolution() }?.accessToken
    }.getOrNull()

    fun sync(c: Context, email: String) {
        val app = c.applicationContext
        scope.launch {
            lock.withLock {
                val all = targets(app, email, silentToken(app))
                status = if (all.isEmpty()) "بیک اپ بند ہے: Cloud اسکرین پر Drive یا فولڈر منسلک کریں۔" else "بیک اپ جاری…"
                if (all.isNotEmpty()) status = all.joinToString("\n") { (label, make) ->
                    runCatching { push(app, make()); "$label: مکمل" }.getOrElse { "$label: ناکام (${it.message})" }
                }
            }
        }
    }

    class Item(val key: String, val name: String, val folder: String, val size: Long, val sha: String, val open: () -> InputStream)

    /** Drive first, then the phone folder; each video is listed once. */
    suspend fun list(c: Context, email: String): List<Item> = all(c, email).distinctBy { it.key }

    var restoring by mutableStateOf(false)
    private val restoreLock = Mutex()

    /** Restores everything missing from the vault. A failed Drive copy falls back to the phone copy. */
    suspend fun restoreAll(c: Context, email: String): String = restoreLock.withLock {
        restoring = true
        try {
            var done = 0; var failed = ""
            for (item in all(c, email)) {
                if (localVaultStore(c).videos.any { (item.sha.isNotEmpty() && it.sha == item.sha) || it.id == item.key }) continue
                status = "بحال ہو رہی ہے: ${item.name}"
                val r = restore(c, item)
                if (r.startsWith("والٹ میں بحال")) done++ else if (r.startsWith("بحالی ناکام")) failed = "\n$r"
            }
            "$done ویڈیوز بحال ہوئیں۔$failed"
        } finally { restoring = false }
    }

    private suspend fun all(c: Context, email: String): List<Item> = withContext(Dispatchers.IO) {
        targets(c, email, silentToken(c)).flatMap { (label, make) ->
            runCatching {
                val t = make(); val have = t.sizes(); val index = manifest(t, have)
                index.keys().asSequence().filter { it in have }.map { k ->
                    val o = index.getJSONObject(k)
                    Item(k, o.getString("name"), o.optString("folder"), o.getLong("size"), o.optString("sha")) { t.read(k) }
                }.toList()
            }.getOrElse { status = "$label: ${it.message}"; emptyList() }
        }
    }

    suspend fun restore(c: Context, item: Item): String = withContext(Dispatchers.IO) {
        val tmp = java.io.File(c.cacheDir, java.io.File(item.name).name)
        try {
            item.open().use { i -> tmp.outputStream().use { i.copyTo(it, 64 * 1024) } }
            check(tmp.length() == item.size) { "فائل ادھوری ہے" }
            val store = localVaultStore(c)
            if (item.folder.isNotEmpty() && store.folders.none { it.name == item.folder }) store.createFolder(item.folder)
            val folder = store.folders.firstOrNull { it.name == item.folder }?.id ?: VAULT_ROOT_ITEMS
            val v = VaultCryptoStorage(c, store).import(Uri.fromFile(tmp), folder)
            if (item.sha.isNotEmpty() && v.sha != item.sha) { store.remove(v); error("ہیش میل نہیں کھاتا") }
            "والٹ میں بحال ہو گئی: ${item.name}"
        } catch (e: DuplicateVideoException) { "یہ ویڈیو پہلے سے والٹ میں ہے۔" }
        catch (e: Exception) { "بحالی ناکام: ${e.message}" }
        finally { tmp.delete() }
    }
}

@Composable
fun BackupPanel(email: String, autoRestore: Boolean = false) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf(listOf<Backup.Item>()) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun load() { scope.launch {
        busy = true
        if (autoRestore) note = Backup.restoreAll(c, email)
        items = Backup.list(c, email); busy = false; Backup.sync(c, email)
    } }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) load() else { note = "Drive کی اجازت نہیں ملی۔"; load() }
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) {
            c.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            Backup.prefs(c).edit().putString("tree", u.toString()).apply()
            load()
        }
    }
    fun connectDrive() {
        scope.launch {
            try {
                val r = Identity.getAuthorizationClient(c).authorize(Backup.request()).await()
                val p = r.pendingIntent
                if (r.hasResolution() && p != null) consent.launch(IntentSenderRequest.Builder(p.intentSender).build()) else load()
            } catch (e: Exception) { note = "Drive سیٹ اپ نہیں: ${e.message}"; load() }
        }
    }
    LaunchedEffect(email) { if (autoRestore) connectDrive() else load() }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button(onClick = { connectDrive() }) { Text("Google Drive بیک اپ") }
        OutlinedButton(onClick = { folder.launch(null) }) { Text("فون بیک اپ فولڈر (Documents)") }
        Text("فون فولڈر کی ویڈیوز Locked Vault سے باہر، دوسری ایپس کو نظر آ سکتی ہیں۔", style = MaterialTheme.typography.bodySmall)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(listOf(Backup.status, note).filter { it.isNotEmpty() }.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
        items.forEach { item ->
            Row(Modifier.fillMaxWidth()) {
                Text(item.name, Modifier.weight(1f), maxLines = 1)
                Button(enabled = !busy, onClick = { scope.launch { busy = true; note = Backup.restore(c, item); busy = false } }) { Text("Restore") }
            }
        }
    }
}

/** One-time step after sign-in: connect the backups and bring old videos back into the Locked Vault. */
@Composable
fun RestoreGate(email: String, onDone: () -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("پرانی ویڈیوز کی بحالی", style = MaterialTheme.typography.titleLarge)
        Text("Drive کی اجازت دیں۔ فون بیک اپ کے لیے Documents فولڈر منتخب کریں۔")
        BackupPanel(email, autoRestore = true)
        Button(onClick = onDone, enabled = !Backup.restoring, modifier = Modifier.fillMaxWidth()) { Text("ایپ میں جائیں") }
    }
}

@Composable
fun CloudHub(profile: Profile) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var legacy by remember { mutableStateOf(false) }
    var showList by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<java.io.File>()) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    if (legacy) {
        Column { TextButton(onClick = { legacy = false }) { Text("← واپس") }; CloudScreen(profile) }
        return
    }
    // Backups are made from the vault, so chosen videos are saved there first; the originals stay.
    fun save(uris: List<Uri>) {
        scope.launch {
            busy = true
            var ok = 0; var error = ""
            withContext(Dispatchers.IO) {
                val crypto = VaultCryptoStorage(c, localVaultStore(c))
                for (u in uris) try { crypto.import(u, VAULT_ROOT_ITEMS); ok++ }
                catch (e: DuplicateVideoException) { ok++ }
                catch (e: Exception) { error = "\nناکام: ${e.message}" }
            }
            note = "$ok ویڈیو Locked Vault میں محفوظ۔ بیک اپ کی حالت نیچے دیکھیں۔$error"
            Backup.sync(c, profile.email)
            picked = emptySet(); busy = false
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) save(it) }
    val big = Modifier.fillMaxWidth().height(80.dp)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { picker.launch(arrayOf("video/*")) }, modifier = big, enabled = !busy) { Text("📱 موبائل کی میموری") }
        Button(onClick = { showList = !showList }, modifier = big, enabled = !busy) { Text("🎬 کمپریس ویڈیو") }
        if (showList) {
            val files = Vault.compressedDir(c).listFiles().orEmpty().filter { it.isFile }
            if (files.isEmpty()) Text("کوئی کمپریس ویڈیو موجود نہیں۔")
            files.forEach { f ->
                Row {
                    Checkbox(f in picked, { on -> picked = if (on) picked + f else picked - f })
                    Text(f.name, Modifier.weight(1f), maxLines = 2)
                }
            }
            Button(onClick = { save(picked.map { Uri.fromFile(it) }) }, enabled = !busy && picked.isNotEmpty()) { Text("منتخب ویڈیوز محفوظ کریں") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Text(note)
        BackupPanel(profile.email)
        TextButton(onClick = { legacy = true }) { Text("Firebase Cloud library") }
    }
}
