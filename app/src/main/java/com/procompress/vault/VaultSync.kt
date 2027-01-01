package com.procompress.vault

import android.content.Context
import androidx.compose.runtime.*
import androidx.work.*
import com.google.android.gms.auth.api.identity.Identity
import com.procompress.vault.vault.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

enum class SyncState { Synced, Syncing, Pending }

private class Drive(private val token: String) {
    private val api = "https://www.googleapis.com/drive/v3"
    private fun open(url: String, method: String = "GET") = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method; connectTimeout = 30_000; readTimeout = 60_000
        setRequestProperty("Authorization", "Bearer $token")
    }
    private fun HttpURLConnection.ok() = apply { check(responseCode in 200..299) { "Drive error $responseCode" } }
    private fun json(url: String) = JSONObject(open(url).ok().inputStream.bufferedReader().use { it.readText() })

    fun email(): String = json("$api/about?fields=user(emailAddress)").getJSONObject("user").getString("emailAddress")

    /** name -> (id, size); the newest wins when a name repeats. */
    fun list(): MutableMap<String, Pair<String, Long>> {
        val out = HashMap<String, Pair<String, Long>>()
        var page = ""
        do {
            val r = json("$api/files?spaces=appDataFolder&orderBy=modifiedTime&pageSize=1000&fields=nextPageToken,files(id,name,size)$page")
            val a = r.getJSONArray("files")
            for (i in 0 until a.length()) a.getJSONObject(i).let { out[it.getString("name")] = it.getString("id") to it.optLong("size") }
            page = r.optString("nextPageToken").let { if (it.isEmpty()) "" else "&pageToken=" + URLEncoder.encode(it, "UTF-8") }
        } while (page.isNotEmpty())
        return out
    }
    fun bytes(id: String) = open("$api/files/$id?alt=media").ok().inputStream.use { it.readBytes() }
    fun download(id: String, target: File) {
        target.parentFile!!.mkdirs()
        open("$api/files/$id?alt=media").ok().inputStream.use { i -> target.outputStream().use { i.copyTo(it, 64 * 1024) } }
    }
    fun delete(id: String) { check(open("$api/files/$id", "DELETE").responseCode in listOf(200, 204, 404)) { "Drive delete failed" } }

    private fun received(con: HttpURLConnection, total: Long): Long? = when (val code = con.responseCode) {
        200, 201 -> total
        308 -> con.getHeaderField("Range")?.substringAfter('-')?.toLong()?.plus(1) ?: 0L
        404, 410 -> null
        else -> error("Drive error $code")
    }
    private fun put(url: String, range: String, length: Int) = open(url, "PUT").apply {
        instanceFollowRedirects = false; doOutput = true
        setRequestProperty("Content-Range", range); setFixedLengthStreamingMode(length)
    }

    /** Resumable upload; the session URL survives app and phone restarts. */
    suspend fun upload(c: Context, name: String, file: File) {
        val prefs = c.getSharedPreferences("vault_uploads", Context.MODE_PRIVATE)
        val total = file.length()
        val pctPrefs = c.getSharedPreferences("vault_upload_pct", Context.MODE_PRIVATE)
        val pctKey = name.removeSuffix(".pcv")
        val saved = "${Auth.profile(c)?.email}_${name}_${total}_${file.lastModified()}"
        var url = prefs.getString(saved, null)
        var offset = url?.let { u ->
            val con = put(u, "bytes */$total", 0); con.outputStream.close(); received(con, total)
        }
        if (offset == null) {
            val start = open("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable", "POST")
            start.doOutput = true
            start.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            start.setRequestProperty("X-Upload-Content-Length", "$total")
            val meta = JSONObject().put("name", name).put("parents", org.json.JSONArray().put("appDataFolder"))
            start.outputStream.use { it.write(meta.toString().toByteArray()) }
            url = start.ok().getHeaderField("Location")
            prefs.edit().putString(saved, url).commit()
            offset = 0L
        }
        var at: Long = offset
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(8 shl 20)
            while (at < total) {
                currentCoroutineContext().ensureActive()
                val n = minOf(buf.size.toLong(), total - at).toInt()
                raf.seek(at); raf.readFully(buf, 0, n)
                val con = put(url!!, "bytes $at-${at + n - 1}/$total", n)
                con.outputStream.use { it.write(buf, 0, n) }
                at = received(con, total) ?: error("Upload session expired")
                val pct = if (total > 0L) ((at * 100L) / total).toInt().coerceIn(0, 100) else 100
                pctPrefs.edit().putInt(pctKey, pct).apply()
            }
        }
        prefs.edit().remove(saved).apply()
    }

    suspend fun uploadBytes(c: Context, name: String, data: ByteArray) {
        val tmp = File.createTempFile("up", null, c.cacheDir)
        try { tmp.writeBytes(data); upload(c, name, tmp) } finally { tmp.delete() }
    }
}

object VaultSync {
    private const val WORK = "vault_backup"
    private val lock = Mutex()
    var syncingKey by mutableStateOf<String?>(null); private set
    var revision by mutableIntStateOf(0); private set

    fun key(v: VaultVideo) = v.sha.ifEmpty { v.id }
    private fun prefs(c: Context) = c.getSharedPreferences("vault_sync", Context.MODE_PRIVATE)
    private fun name(c: Context, n: String) = "${n}_${Auth.profile(c)?.email?.lowercase()}"
    private fun set(c: Context, n: String): Set<String> = prefs(c).getStringSet(name(c, n), emptySet())!!.toSet()
    @Synchronized private fun save(c: Context, n: String, value: Set<String>) {
        prefs(c).edit().putStringSet(name(c, n), value).commit(); revision++
    }

    fun wifiOnly(c: Context) = prefs(c).getBoolean("wifi_only", true)
    fun setWifiOnly(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("wifi_only", on).commit()
        enqueue(c, ExistingWorkPolicy.REPLACE) // cancels work that has the old constraint
    }
    fun enqueue(c: Context, policy: ExistingWorkPolicy =
                    if (lock.isLocked) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP) {
        val network = if (wifiOnly(c)) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(c).enqueueUniqueWork(WORK, policy, request)
    }

    fun state(c: Context, v: VaultVideo) = when {
        syncingKey == key(v) -> SyncState.Syncing
        key(v) in set(c, "synced") -> SyncState.Synced
        else -> SyncState.Syncing
    }
    fun markDeleted(c: Context, v: VaultVideo) {
        save(c, "deleted", set(c, "deleted") + v.id)
        save(c, "synced", set(c, "synced") - key(v))
    }
    fun markFolderDeleted(c: Context, id: String) = save(c, "deleted_folders", set(c, "deleted_folders") + id)

    private suspend fun connect(c: Context, email: String): Drive? {
        val r = Identity.getAuthorizationClient(c).authorize(Backup.request(email)).await()
        val token = r.accessToken?.takeIf { !r.hasResolution() } ?: return null
        return Drive(token).also { check(it.email().equals(email, true)) { "Drive کا اکاؤنٹ مختلف ہے" } }
    }
    private fun index(d: Drive, files: Map<String, Pair<String, Long>>) =
        (files["index.json"]?.let { JSONObject(d.bytes(it.first).decodeToString()) } ?: JSONObject()).apply {
            if (!has("folders")) put("folders", JSONObject())
            if (!has("videos")) put("videos", JSONObject())
        }

    suspend fun upload(c: Context): Boolean = lock.withLock {
        val email = Auth.profile(c)?.email ?: return@withLock true
        val d = connect(c, email) ?: return@withLock false
        val store = localVaultStore(c)
        val crypto = VaultCryptoStorage(c, store)
        val files = d.list()
        val index = index(d, files)
        val folders = index.getJSONObject("folders")
        val videos = index.getJSONObject("videos")
        val gone = set(c, "deleted")
        for (k in videos.keys().asSequence().toList()) {
            if (videos.getJSONObject(k).getString("id") !in gone || store.videos.any { key(it) == k }) continue
            files["$k.pcv"]?.let { d.delete(it.first) }
            files[k]?.let { d.delete(it.first) }
            videos.remove(k)
        }
        set(c, "deleted_folders").forEach { folders.remove(it) }
        val synced = HashSet<String>()
        val sentKeys = HashSet<String>()
        var failed = 0
        Backup.status = "بیک اپ جاری…"
        try {
            for (old in store.videos.filter { it.mime.startsWith("video/") }) {
                currentCoroutineContext().ensureActive()
                try {
                    val file = crypto.toPcv(old)
                    val v = store.videos.find { it.id == old.id } ?: continue
                    val k = key(v)
                    val keyId = Pcv.keyId(file)
                    if ("key_$keyId" !in files && keyId !in sentKeys) {
                        d.uploadBytes(c, "key_$keyId", VaultKeys.get(c, keyId) ?: error("Key missing"))
                        sentKeys.add(keyId)
                    }
                    if (files["$k.pcv"]?.second != file.length()) { syncingKey = k; d.upload(c, "$k.pcv", file) }
                    videos.put(k, JSONObject().put("id", v.id).put("name", v.name).put("mime", v.mime)
                        .put("origSha", v.origSha).put("folder", v.folderId))
                    files[k]?.let { d.delete(it.first) } // old unencrypted backup of the same video
                    synced.add(k); save(c, "synced", set(c, "synced") + k)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failed++ }
            }
            store.folders.forEach { folders.put(it.id, JSONObject().put("name", it.name).putOpt("parent", it.parentFolderId)) }
            d.uploadBytes(c, "index.json", index.toString().toByteArray())
            files["index.json"]?.let { d.delete(it.first) }
            save(c, "synced", synced)
            Backup.status = if (failed == 0) "بیک اپ مکمل" else "$failed ویڈیوز باقی ہیں، دوبارہ کوشش ہو گی"
        } finally { syncingKey = null }
        failed == 0
    }

    suspend fun restore(c: Context, email: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            Backup.restoring = true
            try {
                val d = connect(c, email) ?: run { Backup.status = "Drive کی اجازت دستیاب نہیں"; return@withLock false }
                val store = localVaultStore(c)
                val files = d.list()
                // Keys first; the newest becomes the active key.
                val keys = files.keys.filter { it.startsWith("key_") }
                for (n in keys) {
                    val id = n.removePrefix("key_")
                    if (VaultKeys.get(c, id) == null) { VaultKeys.save(c, id, d.bytes(files.getValue(n).first)); VaultKeys.setActive(c, id) }
                }
                val index = index(d, files)
                val remote = index.getJSONObject("folders")
                val deletedFolders = set(c, "deleted_folders")
                val mapped = HashMap<String, String>()
                fun folder(id: String, seen: MutableSet<String>): String? {
                    mapped[id]?.let { return it }
                    if (id in deletedFolders || !seen.add(id)) return null
                    if (store.folders.any { it.id == id }) return id
                    val o = remote.optJSONObject(id) ?: return null
                    val parent = o.optString("parent").ifEmpty { null }?.let { folder(it, seen) }
                    val title = o.getString("name")
                    val local = store.folders.find { it.parentFolderId == parent && it.name.equals(title, true) }?.id
                        ?: id.also { store.putFolder(VaultFolder(id, title, parent)) }
                    mapped[id] = local
                    return local
                }
                remote.keys().forEach { folder(it, HashSet()) }

                var done = 0; var failed = 0
                val gone = set(c, "deleted")
                val videos = index.getJSONObject("videos")
                for (k in videos.keys()) {
                    val o = videos.getJSONObject(k)
                    val id = o.getString("id")
                    val remoteFile = files["$k.pcv"] ?: continue
                    if (id in gone || store.videos.any { (it.id == id || it.sha == k) && store.file(it).exists() }) continue
                    try {
                        Backup.status = "بحال ہو رہی ہے: ${o.getString("name")}"
                        val v = VaultVideo(id, folder(o.getString("folder"), HashSet()) ?: VAULT_ROOT_ITEMS,
                            o.getString("name"), o.getString("mime"), 0, o.optString("origSha"), k)
                        val target = store.pcv(v)
                        val part = File(target.path + ".part")
                        try {
                            d.download(remoteFile.first, part)
                            val (sha, size) = Pcv.sha(c, part)
                            check(sha == k && part.renameTo(target)) { "Damaged download" }
                            store.add(v.copy(size = size))
                        } finally { part.delete() }
                        save(c, "synced", set(c, "synced") + k); done++
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { failed++ }
                }

                // Backups made by the previous app version (manifest.json, unencrypted).
                files["manifest.json"]?.let { m ->
                    val old = JSONObject(d.bytes(m.first).decodeToString())
                    for (k in old.keys()) {
                        val o = old.getJSONObject(k)
                        val remoteFile = files[k] ?: continue
                        if (videos.has(k) || store.videos.any { it.sha == k || it.origSha == k || it.id == k }) continue
                        val tmp = File(c.cacheDir, "old_$k")
                        try {
                            d.download(remoteFile.first, tmp)
                            val title = o.optString("folder")
                            if (title.isNotEmpty() && store.folders.none { it.name == title }) store.createFolder(title)
                            val v = VaultVideo(java.util.UUID.randomUUID().toString(),
                                store.folders.find { it.name == title }?.id ?: VAULT_ROOT_ITEMS, o.getString("name"), "video/mp4", 0)
                            val (sha, size) = tmp.inputStream().use { Pcv.encrypt(c, it, store.pcv(v)) }
                            store.add(v.copy(size = size, sha = sha, origSha = sha)); done++
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { failed++ }
                        finally { tmp.delete() }
                    }
                }
                Backup.status = "$done ویڈیوز بحال ہوئیں، $failed ناکام"
                failed == 0
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Backup.status = "بحالی ناکام: ${e.message}"; false }
            finally { Backup.restoring = false }
        }
    }
}
