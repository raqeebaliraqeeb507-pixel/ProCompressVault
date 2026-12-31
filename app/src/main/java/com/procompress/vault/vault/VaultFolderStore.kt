package com.procompress.vault.vault

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Connect to your existing cloud sync; receives the account-scoped folder metadata after every change. */
fun interface VaultSyncHook { fun onIndexChanged(accountId: String, json: String) }

data class VaultFolder(val id: String, val name: String, val parentFolderId: String? = null)
data class VaultVideo(val id: String, val folderId: String, val name: String, val mime: String, val size: Long,
    val origSha: String = "", val sha: String = "")

private var shared: VaultFolderStore? = null
/** One shared instance, so the Compress and Vault screens never overwrite each other's index. */
@Synchronized fun localVaultStore(context: Context): VaultFolderStore =
    shared ?: context.applicationContext.let { app ->
        // Every saved vault change is backed up, whichever screen made it.
        VaultFolderStore(app, "local") { _, _ -> com.procompress.vault.Auth.profile(app)?.let { com.procompress.vault.Backup.sync(app, it.email) } }
    }.also { shared = it }

/** folderId used for items that sit directly in the vault root. */
const val VAULT_ROOT_ITEMS = "imports"

class VaultFolderStore(context: Context, private val accountId: String, private val sync: VaultSyncHook) {
    val root = File(context.filesDir, "vault").apply { mkdirs() }.also { File(it, ".nomedia").createNewFile() }
    private val index = AtomicFile(File(root, "index_" + UUID.nameUUIDFromBytes(accountId.toByteArray()) + ".json"))
    var folders = listOf<VaultFolder>(); private set
    var videos = listOf<VaultVideo>(); private set

    init {
        if (index.baseFile.exists()) {
            val o = JSONObject(String(index.readFully()))
            val f = o.getJSONArray("folders")
            folders = List(f.length()) { f.getJSONObject(it).run { VaultFolder(getString("id"), getString("name"), optString("parentFolderId").ifEmpty { null }) } }
            val v = o.getJSONArray("videos")
            videos = List(v.length()) {
                v.getJSONObject(it).run { VaultVideo(getString("id"), getString("folderId"), getString("name"), getString("mime"), getLong("size"), optString("origSha"), optString("sha")) }
            }
        }
    }

    fun plain(v: VaultVideo) = File(root, "${v.folderId}/${v.id}.video")
    fun pcv(v: VaultVideo) = File(root, "${v.folderId}/${v.id}.pcv")
    fun file(v: VaultVideo) = pcv(v).takeIf { it.exists() } ?: plain(v).takeIf { it.exists() }
        ?: File(root, "${v.folderId}/${v.id}.bin")

    private fun cleanName(name: String, parent: String?, self: String?): String {
        val n = name.trim()
        require(n.isNotEmpty() && n.length <= 60) { "فولڈر کا نام 1 سے 60 حروف کا رکھیں" }
        require(folders.none { it.id != self && it.parentFolderId == parent && it.name.equals(n, true) }) { "اس نام کا فولڈر پہلے سے موجود ہے" }
        return n
    }
    @Synchronized fun createFolder(name: String, parentFolderId: String? = null) {
        val parent = parentFolderId?.takeIf { p -> folders.any { it.id == p } }
        folders = folders + VaultFolder(UUID.randomUUID().toString(), cleanName(name, parent, null), parent); save()
    }
    @Synchronized fun putFolder(f: VaultFolder) { if (folders.none { it.id == f.id }) { folders = folders + f; save() } }

    /** Folders from the root down to [id]; empty for the root. */
    fun path(id: String?): List<VaultFolder> {
        val out = mutableListOf<VaultFolder>()
        var f = folders.find { it.id == id }
        while (f != null && f !in out) { val cur = f; out.add(0, cur); f = folders.find { it.id == cur.parentFolderId } }
        return out
    }
    @Synchronized fun renameFolder(id: String, name: String) {
        val old = folders.find { it.id == id } ?: return
        val n = cleanName(name, old.parentFolderId, id)
        folders = folders.map { if (it.id == id) it.copy(name = n) else it }; save()
    }
    /** Child folders and items move up one level. Nothing inside is deleted. */
    @Synchronized fun deleteFolder(id: String) {
        val folder = folders.find { it.id == id } ?: return
        val parent = folder.parentFolderId
        videos.filter { it.folderId == id }.forEach { move(it, parent ?: VAULT_ROOT_ITEMS) } // throws before the folder is removed
        folders = folders.filter { it.id != id }.map { if (it.parentFolderId == id) it.copy(parentFolderId = parent) else it }
        save()
        File(root, id).delete() // only succeeds if the directory is empty
    }
    @Synchronized fun add(v: VaultVideo) { videos = videos + v; save() }
    @Synchronized fun update(v: VaultVideo) { videos = videos.map { if (it.id == v.id) v else it }; save() }
    @Synchronized fun remove(v: VaultVideo) { videos = videos.filter { it.id != v.id }; save(); file(v).delete() }
    @Synchronized fun move(v: VaultVideo, folderId: String) {
        val moved = v.copy(folderId = folderId)
        val source = file(v)
        val target = File(root, "$folderId/${source.name}").apply { parentFile!!.mkdirs() }
        check(source.renameTo(target)) { "Move failed" }
        videos = videos.map { if (it.id == v.id) moved else it }
        save()
    }

    private fun save() {
        val json = JSONObject()
            .put("folders", JSONArray(folders.map { JSONObject().put("id", it.id).put("name", it.name).putOpt("parentFolderId", it.parentFolderId) }))
            .put("videos", JSONArray(videos.map {
                JSONObject().put("id", it.id).put("folderId", it.folderId).put("name", it.name).put("mime", it.mime).put("size", it.size)
                    .put("origSha", it.origSha).put("sha", it.sha)
            })).toString()
        val out = index.startWrite()
        try { out.write(json.toByteArray()); index.finishWrite(out) } catch (e: Exception) { index.failWrite(out); throw e }
        runCatching { sync.onIndexChanged(accountId, json) }
    }
}
