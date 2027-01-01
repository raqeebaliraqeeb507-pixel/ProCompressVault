package com.procompress.vault.vault

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.*
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val SIZE = 1 shl 20
private const val HEADER = 80L // magic 4 + keyId 16 + iv 12 + wrapped key 48
private val MAGIC = "PCV1".toByteArray()

@Synchronized internal fun keystoreMaster(): SecretKey {
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (ks.getKey("procompress_vault_master", null) as SecretKey?)?.let { return it }
    return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder("procompress_vault_master", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
    }.generateKey()
}

private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
private fun ByteArray.hx() = joinToString("") { "%02x".format(it) }
private fun gcm(mode: Int, key: ByteArray, iv: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding")
    .apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
private fun chunk(mode: Int, key: ByteArray, i: Long, last: Boolean) =
    gcm(mode, key, ByteBuffer.allocate(12).putInt(0).putLong(i).array()).apply { updateAAD(byteArrayOf(if (last) 1 else 0)) }

/** Account data keys, stored on the phone wrapped by the Keystore key. */
object VaultKeys {
    private fun p(c: Context) = c.getSharedPreferences("vault_keys", Context.MODE_PRIVATE)
    private fun account(c: Context) = com.procompress.vault.Auth.profile(c)?.email?.lowercase() ?: ""

    @Synchronized fun active(c: Context): Pair<String, ByteArray> {
        p(c).getString("active_${account(c)}", null)?.let { id -> get(c, id)?.let { return id to it } }
        val id = UUID.randomUUID().toString().replace("-", "")
        val key = random(32)
        save(c, id, key); setActive(c, id)
        return id to key
    }
    fun setActive(c: Context, id: String) { p(c).edit().putString("active_${account(c)}", id).commit() }
    fun get(c: Context, id: String): ByteArray? {
        val b = Base64.decode(p(c).getString("k_$id", null) ?: return null, Base64.NO_WRAP)
        return Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, keystoreMaster(), GCMParameterSpec(128, b, 0, 12)) }
            .doFinal(b, 12, b.size - 12)
    }
    @Synchronized fun save(c: Context, id: String, key: ByteArray) {
        val w = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, keystoreMaster()) }
        val data = Base64.encodeToString(w.iv + w.doFinal(key), Base64.NO_WRAP)
        check(p(c).edit().putString("k_$id", data).commit()) { "Key save failed" }
    }
}

object Pcv {
    private fun readId(input: DataInput): String {
        check(ByteArray(4).also { input.readFully(it) }.contentEquals(MAGIC)) { "Not a .pcv file" }
        return ByteArray(16).also { input.readFully(it) }.hx()
    }
    fun keyId(f: File): String = DataInputStream(f.inputStream()).use { readId(it) }

    private fun fileKey(c: Context, input: DataInput): ByteArray {
        val accountKey = VaultKeys.get(c, readId(input)) ?: error("انکرپشن key موجود نہیں، Restore Vault دبائیں")
        val iv = ByteArray(12).also { input.readFully(it) }
        val wrapped = ByteArray(48).also { input.readFully(it) }
        return gcm(Cipher.DECRYPT_MODE, accountKey, iv).doFinal(wrapped)
    }

    private fun fill(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) { val r = input.read(buf, n, buf.size - n); if (r < 0) break; n += r }
        return n
    }

    /** Writes, verifies, then renames. Returns plaintext SHA-256 and size. */
    fun encrypt(c: Context, input: InputStream, target: File): Pair<String, Long> {
        target.parentFile!!.mkdirs()
        val temp = File(target.path + ".tmp")
        try {
            val (id, accountKey) = VaultKeys.active(c)
            val key = random(32)
            val iv = random(12)
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileOutputStream(temp).use { fos ->
                val out = DataOutputStream(fos.buffered())
                out.write(MAGIC)
                out.write(id.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
                out.write(iv)
                out.write(gcm(Cipher.ENCRYPT_MODE, accountKey, iv).doFinal(key))
                var buf = ByteArray(SIZE); var next = ByteArray(SIZE)
                var n = fill(input, buf); var i = 0L
                do {
                    val m = fill(input, next)
                    val last = m == 0
                    val enc = chunk(Cipher.ENCRYPT_MODE, key, i++, last).doFinal(buf, 0, n)
                    out.writeBoolean(last); out.writeInt(enc.size); out.write(enc)
                    md.update(buf, 0, n); total += n
                    val swap = buf; buf = next; next = swap; n = m
                } while (!last)
                out.flush(); fos.fd.sync()
            }
            val hash = md.digest().hx()
            check(total > 0 && sha(c, temp) == (hash to total)) { "Verification failed" }
            check(temp.renameTo(target)) { "Save failed" }
            return hash to total
        } finally { temp.delete() }
    }

    fun decrypt(c: Context, f: File, out: OutputStream) {
        DataInputStream(f.inputStream().buffered()).use { input ->
            val key = fileKey(c, input)
            var i = 0L
            do {
                val last = input.readBoolean()
                val enc = ByteArray(input.readInt()).also { input.readFully(it) }
                out.write(chunk(Cipher.DECRYPT_MODE, key, i++, last).doFinal(enc))
            } while (!last)
        }
        out.flush()
    }

    fun sha(c: Context, f: File): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        decrypt(c, f, object : OutputStream() {
            override fun write(b: Int) { md.update(b.toByte()); total++ }
            override fun write(b: ByteArray, off: Int, len: Int) { md.update(b, off, len); total += len }
        })
        return md.digest().hx() to total
    }

    /** Random access for thumbnails; decrypts one chunk at a time in memory. */
    fun retrieverSource(c: Context, f: File): MediaDataSource {
        val file = RandomAccessFile(f, "r")
        val key = try { fileKey(c, file) } catch (e: Exception) { file.close(); throw e }
        val body = f.length() - HEADER
        val chunks = (body + SIZE + 20) / (SIZE + 21L)
        val total = body - chunks * 21
        return object : MediaDataSource() {
            private var cached = -1L
            private var plain = ByteArray(0)

            @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position >= total) return -1
                val i = position / SIZE
                if (i != cached) {
                    file.seek(HEADER + i * (SIZE + 21L))
                    file.readBoolean()
                    val enc = ByteArray(file.readInt()).also { file.readFully(it) }
                    plain = chunk(Cipher.DECRYPT_MODE, key, i, i == chunks - 1).doFinal(enc)
                    cached = i
                }
                val from = (position % SIZE).toInt()
                val n = minOf(size, plain.size - from)
                System.arraycopy(plain, from, buffer, offset, n)
                return n
            }

            override fun getSize() = total
            override fun close() = file.close()
        }
    }

    /** Decrypts in memory, one chunk at a time; nothing plain is written to disk. */
    fun source(c: Context): DataSource.Factory = DataSource.Factory { Source(c.applicationContext) }

    private class Source(val c: Context) : BaseDataSource(false) {
        private var file: RandomAccessFile? = null
        private var uri: Uri? = null
        private lateinit var key: ByteArray
        private var chunks = 0L
        private var pos = 0L
        private var left = 0L
        private var cached = -1L
        private var plain = ByteArray(0)

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            transferInitializing(dataSpec)
            val f = RandomAccessFile(dataSpec.uri.path!!, "r").also { file = it }
            key = fileKey(c, f)
            val body = f.length() - HEADER
            chunks = (body + SIZE + 20) / (SIZE + 21L)
            val total = body - chunks * 21
            pos = dataSpec.position
            if (pos > total) throw IOException("Position out of range")
            left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) total - pos else dataSpec.length
            transferStarted(dataSpec)
            return left
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            val i = pos / SIZE
            if (i != cached) {
                val f = file!!
                f.seek(HEADER + i * (SIZE + 21L))
                val last = f.readBoolean()
                val enc = ByteArray(f.readInt()).also { f.readFully(it) }
                if (last != (i == chunks - 1)) throw IOException("Damaged vault file")
                plain = chunk(Cipher.DECRYPT_MODE, key, i, last).doFinal(enc)
                cached = i
            }
            val from = (pos % SIZE).toInt()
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
}
