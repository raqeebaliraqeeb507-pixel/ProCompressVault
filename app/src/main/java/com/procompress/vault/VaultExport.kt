package com.procompress.vault

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.procompress.vault.vault.*
import java.io.File
import java.io.OutputStream

/** Own subclass so it cannot clash with a FileProvider declared by a library. */
class ShareProvider : FileProvider()

/** The only two ways a vault video leaves the app; both run on the user's request. */
object VaultExport {
    private fun shareRoot(c: Context) = File(c.cacheDir, "share")

    /** Removes temporary share copies. Recent ones stay, as the receiving app may still be reading. */
    fun cleanShares(c: Context) {
        shareRoot(c).listFiles().orEmpty()
            .filter { System.currentTimeMillis() - it.lastModified() > 3_600_000L }
            .forEach { it.deleteRecursively() }
    }

    private fun fileName(v: VaultVideo): String {
        val clean = v.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "video.mp4" }
        return if ('.' in clean) clean else "$clean.mp4"
    }

    private fun decrypt(c: Context, v: VaultVideo, out: OutputStream) {
        val file = VaultCryptoStorage(c, localVaultStore(c)).toPcv(v)
        Pcv.decrypt(c, file, out)
    }

    fun shareIntent(c: Context, v: VaultVideo): Intent {
        cleanShares(c)
        val file = File(File(shareRoot(c), v.id).apply { mkdirs() }, fileName(v))
        try { file.outputStream().use { decrypt(c, v, it) } }
        catch (e: Exception) { file.delete(); throw e }
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.share", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = v.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "Share")
    }

    fun saveToGallery(c: Context, v: VaultVideo) {
        val resolver = c.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.MIME_TYPE, v.mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName(v))
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$GALLERY_FOLDER")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), GALLERY_FOLDER).apply { mkdirs() }
                var target = File(dir, fileName(v))
                var n = 1
                while (target.exists()) target = File(dir, "${n++}_${fileName(v)}")
                put(MediaStore.Video.Media.DISPLAY_NAME, target.name)
                put(MediaStore.Video.Media.DATA, target.absolutePath)
            }
        }
        val item = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("گیلری فائل نہیں بن سکی")
        try {
            resolver.openOutputStream(item)!!.use { decrypt(c, v, it) }
            if (Build.VERSION.SDK_INT >= 29)
                resolver.update(item, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { runCatching { resolver.delete(item, null, null) }; throw e }
    }
}
