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
import java.security.DigestInputStream
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.nio.ByteBuffer

private const val CHUNK = 1 shl 20
private const val ALIAS = "procompress_vault_master"

private const val HASH_BUF = 64 * 1024

class DuplicateVideoException : Exception("یہ ویڈیو پہلے سے والٹ میں موجود ہے، اس لیے دوسری کاپی حذف کر دی گئی ہے۔")

private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

private fun sha256(input: InputStream): String {
    val d = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(HASH_BUF)
    while (true) { val n = input.read(buf); if (n < 0) break; d.update(buf, 0, n) }
    return d.hex()
}

/** SHA-256 of the pre-compression original, keyed by the compressed output's file name. */
object OriginalHashes {
    private fun p(c: Context) = c.getSharedPreferences("orig_hash", Context.MODE_PRIVATE)
    fun record(c: Context, outName: String, source: Uri) {
        runCatching { c.contentResolver.openInputStream(source)!!.use { p(c).edit().putString(outName, sha256(it)).apply() } }
    }
    fun get(c: Context, name: String): String? = p(c).getString(name, null)
    fun remove(c: Context, name: String) = p(c).edit().remove(name).apply()
}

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
    fun import(uri: Uri, folderId: String, encrypt: Boolean = false): VaultVideo {
        var name = "file"
        var expected = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) { name = it.getString(0) ?: name; if (!it.isNull(1)) expected = it.getLong(1) }
        }
        var mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        if (uri.scheme == "file") File(uri.path!!).let { name = it.name; expected = it.length(); if (it.extension == "mp4") mime = "video/mp4" }
        var video = VaultVideo(UUID.randomUUID().toString(), folderId, name, mime, 0)
        if (mime.startsWith("video/") && !encrypt) {
            val plain = store.plain(video)
            val digest = MessageDigest.getInstance("SHA-256")
            writeAtomic(plain, expected) { out ->
                DigestInputStream(context.contentResolver.openInputStream(uri)!!, digest).use { it.copyTo(out, HASH_BUF) }
            }
            val sha = digest.hex()
            val original = if (uri.scheme == "file") OriginalHashes.get(context, name) else null
            video = video.copy(size = plain.length(), origSha = original ?: sha, sha = sha)
            try {
                if (isDuplicate(sha, video.size)) throw DuplicateVideoException()
                store.add(video)
            } catch (e: Exception) { plain.delete(); throw e }
            if (original != null) OriginalHashes.remove(context, name)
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
            val expectedSha = sha.digest()
            check(verified == total && digest.digest().contentEquals(expectedSha)) { "Verification failed" }
            val hex = expectedSha.joinToString("") { "%02x".format(it) }
            var plainCopies = emptyList<VaultVideo>()
            var original: String? = null
            if (mime.startsWith("video/")) {
                val same = store.videos.filter { (it.sha == hex || it.origSha == hex) && store.file(it).exists() }
                if (same.any { !store.plain(it).exists() }) throw DuplicateVideoException() // already encrypted
                plainCopies = same
                original = OriginalHashes.get(context, name)
            }
            check(temp.renameTo(target)) { "Save failed" }
            video = video.copy(size = total, sha = hex, origSha = original ?: hex)
            store.add(video)
            plainCopies.forEach { store.remove(it) } // replace an earlier unencrypted copy
            if (original != null) OriginalHashes.remove(context, name)
            return video
        } catch (e: Exception) {
            temp.delete(); target.delete()
            throw e
        }
    }

    /** Matches by hash only; size just decides whether an old record without hashes needs hashing. */
    private fun isDuplicate(sha: String, size: Long): Boolean = store.videos.any { v ->
        if (!v.mime.startsWith("video/") || !store.file(v).exists()) return@any false
        if (v.sha.isNotEmpty()) return@any sha == v.sha || sha == v.origSha
        if (v.size != size) return@any false
        val old = runCatching { storedSha(v) }.getOrNull() ?: return@any false
        store.update(v.copy(origSha = old, sha = old))
        old == sha
    }

    private fun storedSha(v: VaultVideo): String {
        val f = store.file(v)
        if (f == store.plain(v)) return f.inputStream().use { sha256(it) }
        val d = MessageDigest.getInstance("SHA-256")
        decrypt(f, object : OutputStream() {
            override fun write(b: Int) = d.update(b.toByte())
            override fun write(b: ByteArray, off: Int, len: Int) = d.update(b, off, len)
        })
        return d.hex()
    }

    /** Plays a legacy encrypted file by decrypting only the 1 MiB chunk being read. */
    fun streamingSource(): DataSource.Factory = DataSource.Factory { ChunkedSource() }

    private inner class ChunkedSource : BaseDataSource(false) {
        private var file: RandomAccessFile? = null
        private var uri: Uri? = null
        private lateinit var key: ByteArray
        private var header = 0L
        private var chunks = 0L
        private var pos = 0L
        private var left = 0L
        private var cached = -1L
        private var plain = ByteArray(0)

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            transferInitializing(dataSpec)
            val f = RandomAccessFile(dataSpec.uri.path!!, "r").also { file = it }
            val iv = ByteArray(12).also { f.readFully(it) }
            val wrapped = ByteArray(f.readInt()).also { f.readFully(it) }
            key = Cipher.getInstance("AES/GCM/NoPadding")
                .apply { init(Cipher.DECRYPT_MODE, master(), GCMParameterSpec(128, iv)) }.doFinal(wrapped)
            header = f.filePointer
            val record = CHUNK + 21L // 1 flag + 4 length + data + 16 tag
            val body = f.length() - header
            chunks = (body + record - 1) / record
            val total = body - chunks * 21
            pos = dataSpec.position
            if (pos > total) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) total - pos else dataSpec.length
            transferStarted(dataSpec)
            return left
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            val i = pos / CHUNK
            if (i != cached) {
                val f = file!!
                f.seek(header + i * (CHUNK + 21L))
                val last = f.readBoolean()
                val enc = ByteArray(f.readInt()).also { f.readFully(it) }
                if (last != (i == chunks - 1)) throw IOException("Damaged vault file")
                plain = chunkCipher(Cipher.DECRYPT_MODE, key, i, last).doFinal(enc)
                cached = i
            }
            val from = (pos % CHUNK).toInt()
            val n = minOf(length.toLong(), left, (plain.size - from).toLong()).toInt()
            if (n <= 0) return C.RESULT_END_OF_INPUT
            System.arraycopy(plain, from, buffer, offset, n)
            pos += n; left -= n
            bytesTransferred(n)
            return n
        }

        override fun getUri() = uri

        override fun close() {
            cached = -1
            file?.close()
            if (file != null) { file = null; transferEnded() }
            uri = null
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
