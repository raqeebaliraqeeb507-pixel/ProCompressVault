package com.procompress.vault.vault

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.*
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.nio.ByteBuffer

private const val CHUNK = 1 shl 20
private const val ALIAS = "procompress_vault_master"

/** Per-file AES key (wrapped by a Keystore key), 1 MiB AES-GCM chunks so large videos never sit in memory. */
class VaultCryptoStorage(private val context: Context, private val store: VaultFolderStore) {

    private fun master(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as SecretKey?)?.let { return it }
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    private fun chunkCipher(mode: Int, key: ByteArray, index: Long, last: Boolean) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(index).array()))
            updateAAD(byteArrayOf(if (last) 1 else 0))
        }

    private fun fill(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
        return n
    }

    /** Returns only after the encrypted copy decrypts to the same byte count and SHA-256 as the source. */
    fun import(uri: Uri, folderId: String): VaultVideo {
        var name = "file"
        var expected = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) { name = it.getString(0) ?: name; if (!it.isNull(1)) expected = it.getLong(1) }
        }
        var mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        if (uri.scheme == "file") File(uri.path!!).let { name = it.name; expected = it.length(); if (it.extension == "mp4") mime = "video/mp4" }
        var video = VaultVideo(UUID.randomUUID().toString(), folderId, name, mime, 0)
        if (mime.startsWith("video/")) {
            val plain = store.plain(video)
            writeAtomic(plain, expected) { out -> context.contentResolver.openInputStream(uri)!!.buffered().use { it.copyTo(out, CHUNK) } }
            video = video.copy(size = plain.length())
            try { store.add(video) } catch (e: Exception) { plain.delete(); throw e }
            return video
        }
        val target = store.file(video).apply { parentFile!!.mkdirs() }
        val temp = File(target.path + ".tmp")
        try {
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().encoded
            val wrap = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, master()) }
            val wrapped = wrap.doFinal(key)
            val sha = MessageDigest.getInstance("SHA-256")
            var total = 0L
            context.contentResolver.openInputStream(uri)!!.use { input ->
                FileOutputStream(temp).use { file ->
                    val out = DataOutputStream(file)
                    out.write(wrap.iv); out.writeInt(wrapped.size); out.write(wrapped)
                    var buf = ByteArray(CHUNK); var next = ByteArray(CHUNK)
                    var n = fill(input, buf); var i = 0L
                    do {
                        val m = fill(input, next)
                        val last = m == 0
                        val enc = chunkCipher(Cipher.ENCRYPT_MODE, key, i++, last).doFinal(buf, 0, n)
                        out.writeBoolean(last); out.writeInt(enc.size); out.write(enc)
                        sha.update(buf, 0, n); total += n
                        val swap = buf; buf = next; next = swap; n = m
                    } while (!last)
                    out.flush(); file.fd.sync()
                }
            }
            check(total > 0 && (expected < 0 || total == expected)) { "Incomplete copy" }
            val digest = MessageDigest.getInstance("SHA-256")
            var verified = 0L
            decrypt(temp, object : OutputStream() {
                override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
                override fun write(b: ByteArray, off: Int, len: Int) { digest.update(b, off, len); verified += len }
            })
            check(verified == total && digest.digest().contentEquals(sha.digest())) { "Verification failed" }
            check(temp.renameTo(target)) { "Save failed" }
            video = video.copy(size = total)
            store.add(video)
            return video
        } catch (e: Exception) {
            temp.delete(); target.delete()
            throw e
        }
    }

    private fun writeAtomic(target: File, expected: Long, write: (OutputStream) -> Unit) {
        target.parentFile!!.mkdirs()
        val temp = File(target.path + ".tmp")
        try {
            FileOutputStream(temp).use { file ->
                val out = file.buffered(CHUNK); write(out); out.flush(); file.fd.sync()
            }
            check(temp.length() > 0 && (expected < 0 || temp.length() == expected)) { "Incomplete copy" }
            check(temp.renameTo(target)) { "Save failed" }
        } finally { temp.delete() }
    }

    /** Private plain file for playback; a legacy encrypted video is migrated once. */
    fun playable(v: VaultVideo): File {
        val plain = store.plain(v)
        if (!plain.exists()) {
            val old = store.file(v)
            writeAtomic(plain, v.size) { decrypt(old, it) }
            old.delete()
        }
        return plain
    }

    private fun writeTo(v: VaultVideo, out: OutputStream) {
        val f = store.file(v)
        if (f == store.plain(v)) f.inputStream().use { it.copyTo(out, CHUNK) } else decrypt(f, out)
    }

    fun decrypt(source: File, out: OutputStream) {
        DataInputStream(source.inputStream().buffered()).use { input ->
            val iv = ByteArray(12).also { input.readFully(it) }
            val wrapped = ByteArray(input.readInt()).also { input.readFully(it) }
            val key = Cipher.getInstance("AES/GCM/NoPadding")
                .apply { init(Cipher.DECRYPT_MODE, master(), GCMParameterSpec(128, iv)) }.doFinal(wrapped)
            var i = 0L
            do {
                val last = input.readBoolean()
                val enc = ByteArray(input.readInt()).also { input.readFully(it) }
                out.write(chunkCipher(Cipher.DECRYPT_MODE, key, i++, last).doFinal(enc))
            } while (!last)
        }
    }

    fun restore(v: VaultVideo) {
        val resolver = context.contentResolver
        val kind = v.mime.substringBefore('/')
        val dirName = when (kind) {
            "image" -> Environment.DIRECTORY_PICTURES
            "video" -> Environment.DIRECTORY_MOVIES
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, v.name)
                put(MediaStore.MediaColumns.MIME_TYPE, v.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$dirName/ProCompressVault")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
            val collection = when (kind) {
                "image" -> MediaStore.Images.Media.getContentUri(volume)
                "video" -> MediaStore.Video.Media.getContentUri(volume)
                else -> MediaStore.Downloads.getContentUri(volume)
            }
            val uri = resolver.insert(collection, values)!!
            try {
                resolver.openOutputStream(uri)!!.use { writeTo(v, it) }
            } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(dirName), "ProCompressVault").apply { mkdirs() }
            val file = File(dir, "${System.currentTimeMillis()}_${v.name}")
            try { file.outputStream().use { writeTo(v, it) } } catch (e: Exception) { file.delete(); throw e }
            MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf(v.mime), null)
        }
    }
}
