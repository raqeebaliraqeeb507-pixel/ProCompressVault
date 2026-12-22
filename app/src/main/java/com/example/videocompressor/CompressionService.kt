package com.example.videocompressor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONArray
import java.io.File
import java.util.concurrent.CountDownLatch

class CompressionService : Service() {
    companion object {
        const val ADD = "add"
        const val CANCEL = "cancel"
        const val URIS = "uris"
        private const val CHANNEL = "compression"
        private const val ID = 1
        fun prefs(c: Context) = c.getSharedPreferences("queue", Context.MODE_PRIVATE)
        fun queue(c: Context): List<String> {
            val a = JSONArray(prefs(c).getString("items", "[]"))
            return List(a.length()) { a.getString(it) }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var working = false
    @Volatile private var generation = 0
    private lateinit var wakeLock: PowerManager.WakeLock

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Compression", NotificationManager.IMPORTANCE_LOW))
        }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "videocompressor:compress")
        wakeLock.setReferenceCounted(false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, ID, notification("Compressing video", 0), type)
        when (intent?.action) {
            ADD -> save(queue(this) + intent.getStringArrayListExtra(URIS).orEmpty())
            CANCEL -> {
                generation++
                queue(this).forEach { release(it) }
                save(emptyList())
                FFmpegKit.cancel()
                status("Cancelled", 0)
            }
        }
        next()
        return START_STICKY
    }

    private fun next() {
        if (working) return
        val item = queue(this).firstOrNull()
        if (item == null) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        working = true
        wakeLock.acquire(6 * 60 * 60 * 1000L)
        val gen = generation
        Thread {
            compress(item, gen)
            main.post {
                working = false
                if (gen == generation) {
                    release(item)
                    save(queue(this).drop(1))
                }
                next()
            }
        }.start()
    }

    private fun compress(item: String, gen: Int) {
        val input = File(cacheDir, "temp_input.mp4")
        val output = File(cacheDir, "temp_output.mp4")
        try {
            status("Preparing video... (${queue(this).size} in queue)", 0)
            contentResolver.openInputStream(Uri.parse(item))!!.use { i ->
                output.delete()
                input.outputStream().use { i.copyTo(it) }
            }
            if (gen != generation) return
            val retriever = MediaMetadataRetriever()
            val duration = try {
                retriever.setDataSource(input.path)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
            } finally { retriever.release() }
            val cmd = "-y -i \"${input.path}\" -vf \"scale='min(1080,iw)':-2\" -c:v libx264 " +
                "-preset superfast -tune film -crf 27 -pix_fmt yuv420p -c:a aac -b:a 128k \"${output.path}\""
            val done = CountDownLatch(1)
            var ok = false
            var last = -1
            val session = FFmpegKit.executeAsync(cmd, { s ->
                ok = ReturnCode.isSuccess(s.returnCode)
                done.countDown()
            }, null, { stats ->
                if (duration > 0 && gen == generation) {
                    val p = (stats.time.toDouble() * 100 / duration).toInt().coerceIn(0, 99)
                    if (p != last) {
                        last = p
                        status("Compressing... $p% (${queue(this).size} in queue)", p)
                    }
                }
            })
            if (gen != generation) FFmpegKit.cancel(session.sessionId)
            done.await()
            if (gen != generation) return
            check(ok) { "Compression failed!" }
            val before = input.length() / 1048576.0
            val after = output.length() / 1048576.0
            publish(output)
            status("Saved to Gallery!\nBefore: %.2f MB -> Now: %.2f MB".format(before, after), 100)
            prefs(this).edit().putInt("saved", prefs(this).getInt("saved", 0) + 1).apply()
        } catch (e: Exception) {
            if (gen == generation) status("Error: ${e.message}", 0)
        } finally {
            input.delete()
            output.delete()
        }
    }

    private fun publish(file: File) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "Compressed_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoCompressor")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= 29)
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val uri = contentResolver.insert(collection, values) ?: error("Could not save video")
        try {
            contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        if (Build.VERSION.SDK_INT >= 29) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        }
    }

    private fun save(items: List<String>) {
        prefs(this).edit().putString("items", JSONArray(items).toString()).apply()
    }

    private fun release(item: String) {
        if (item in queue(this).drop(1)) return
        runCatching {
            contentResolver.releasePersistableUriPermission(Uri.parse(item), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun status(text: String, progress: Int) {
        prefs(this).edit().putString("status", text).putInt("progress", progress).apply()
        if (queue(this).isNotEmpty()) {
            getSystemService(NotificationManager::class.java).notify(ID, notification(text, progress))
        }
    }

    private fun notification(text: String, progress: Int): Notification {
        val cancel = PendingIntent.getService(this, 0,
            Intent(this, CompressionService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Video Compressor")
            .setContentText(text)
            .setProgress(100, progress, false)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "Cancel", cancel)
            .build()
    }

    override fun onDestroy() {
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }
}
