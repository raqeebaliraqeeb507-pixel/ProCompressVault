package com.procompress.vault

import android.app.Application
import android.content.Context
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class VideoInfo(val uri: Uri, val name: String, val sizeBytes: Long, val durationMs: Long, val width: Int, val height: Int)
data class Plan(val targetBytes: Long, val videoBitrate: Int, val outHeight: Int?)

object Compressor {
    private const val RATIO = 0.20          // 1 GB -> ~200 MB
    private const val AUDIO_BPS = 160_000L  // estimate of the source audio track

    fun probe(ctx: Context, uri: Uri): VideoInfo? {
        return try {
            var name = "video.mp4"
            var size = 0L
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni) ?: name
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
            if (size <= 0) ctx.contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize }
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(ctx, uri)
                fun m(k: Int) = r.extractMetadata(k)?.toLongOrNull() ?: 0L
                val dur = m(MediaMetadataRetriever.METADATA_KEY_DURATION)
                var w = m(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
                var h = m(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
                val rot = m(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION).toInt()
                if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
                if (dur <= 0 || size <= 0) null else VideoInfo(uri, name, size, dur, w, h)
            } finally { r.release() }
        } catch (e: Exception) { null }
    }

    /** [scale] lowers the bitrate on retries; [maxShortSide] caps the resolution (1080 = 1080p). */
    fun plan(i: VideoInfo, scale: Double = 1.0, maxShortSide: Int = 1080): Plan {
        val secs = (i.durationMs / 1000.0).coerceAtLeast(1.0)
        val srcBps = ((i.sizeBytes * 8.0) / secs).toLong()
        val wanted = (srcBps * RATIO).toLong() - AUDIO_BPS
        // The quality floor must never come close to the source bitrate, or the file cannot shrink.
        val floor = minOf(250_000L, srcBps * 4 / 10).coerceAtLeast(100_000L)
        val vb = (wanted.coerceIn(floor, 8_000_000L) * scale).toLong().coerceAtLeast(100_000L).toInt()
        val target = (((vb + AUDIO_BPS) * secs) / 8).toLong().coerceAtMost(i.sizeBytes)
        // null = keep the original resolution (portrait and landscape alike).
        // Low bitrates look better at a smaller frame (long videos).
        val side = minOf(maxShortSide, if (vb < 500_000) 480 else if (vb < 1_200_000) 720 else 1080)
        val short = minOf(i.width, i.height)
        val outH = if (short > side)
            ((i.height.toLong() * side / short).toInt()) and 1.inv()
        else null
        return Plan(target, vb, outH)
    }

    fun hevcSupported(): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals("video/hevc", true) }
        }
    } catch (e: Exception) { false }

    fun start(ctx: Context, info: VideoInfo, plan: Plan, out: File, hevc: Boolean, onDone: (Exception?) -> Unit): Transformer {
        out.delete()
        val mode = android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        val enc = DefaultEncoderFactory.Builder(ctx)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder()
                    .setBitrate(plan.videoBitrate)
                    .setBitrateMode(mode)
                    .build()
            )
            .setEnableFallback(true)
            .build()
        val t = Transformer.Builder(ctx)
            .setVideoMimeType(if (hevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(enc)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) = onDone(null)
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) = onDone(exportException)
            })
            .build()
        val videoEffects = plan.outHeight?.let { listOf(Presentation.createForHeight(it)) } ?: emptyList()
        val effects = Effects(emptyList(), videoEffects)
        val item = EditedMediaItem.Builder(MediaItem.fromUri(info.uri))
            .setRemoveAudio(false)
            .setEffects(effects)
            .build()
        val composition = Composition.Builder(EditedMediaItemSequence(item))
            .setHdrMode(Composition.HDR_MODE_EXPERIMENTAL_FORCE_INTERPRET_HDR_AS_SDR)
            .build()
        t.start(composition, out.absolutePath)
        return t
    }
}

data class Done(val info: VideoInfo, val file: File, val gallery: Uri?)

class CompressVM(app: Application) : AndroidViewModel(app) {
    var queue by mutableStateOf<List<VideoInfo>>(emptyList())
    var done by mutableStateOf<List<Done>>(emptyList())
    var current by mutableIntStateOf(0)
    var progress by mutableIntStateOf(0)
    var running by mutableStateOf(false)
    var finished by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var codec by mutableStateOf("")
    var originalsGone by mutableStateOf(false)

    private var transformer: Transformer? = null
    private var currentOut: File? = null
    private val h = Handler(Looper.getMainLooper())
    private val poller = object : Runnable {
        override fun run() {
            val t = transformer ?: return
            val ph = ProgressHolder()
            if (t.getProgress(ph) == Transformer.PROGRESS_STATE_AVAILABLE) progress = ph.progress.coerceIn(0, 99)
            if (running) h.postDelayed(this, 300)
        }
    }

    fun pick(uris: List<Uri>) {
        reset()
        viewModelScope.launch {
            val l = withContext(Dispatchers.IO) { uris.mapNotNull { Compressor.probe(getApplication(), it) } }
            if (l.isEmpty()) error = "Could not read the selected video(s)."
            else { queue = l; if (l.size < uris.size) error = "${uris.size - l.size} file(s) skipped (unreadable)." }
        }
    }

    fun compress() {
        if (queue.isEmpty() || running) return
        running = true; finished = false; done = emptyList(); error = null
        next(0)
    }

    private fun next(i: Int) {
        if (!running) return
        if (i >= queue.size) { running = false; finished = true; current = i; progress = 100; return }
        current = i; progress = 0
        val info = queue[i]
        val out = File(Vault.compressedDir(getApplication()), "PC_${System.currentTimeMillis()}_$i.mp4")
        currentOut = out
        run(info, out, i, 0, 1.0)
    }

    // Attempt 0: HEVC (if available). 1 and 2: H.264, bitrate corrected by how far the last output overshot.
    private val lastAttempt = 2

    private fun run(info: VideoInfo, out: File, i: Int, attempt: Int, scale: Double) {
        if (!running) return
        val hevc = attempt == 0 && Compressor.hevcSupported()
        val plan = Compressor.plan(info, scale, if (attempt < lastAttempt) 1080 else 720)
        codec = if (hevc) "H.265 (HEVC)" else "H.264"
        progress = 0
        val fail = { reason: String, nextScale: Double ->
            if (attempt < lastAttempt) run(info, out, i, attempt + 1, nextScale)
            else { out.delete(); error = "Skipped ${info.name}: $reason"; next(i + 1) }
        }
        try {
            transformer = Compressor.start(getApplication(), info, plan, out, hevc) { e ->
                h.removeCallbacks(poller)
                if (e == null) finish(info, plan, out, i, attempt, scale, fail) else fail(e.message ?: "export failed", scale)
            }
            h.removeCallbacks(poller); h.post(poller)
        } catch (e: Exception) { fail(e.message ?: "export failed", scale) }
    }

    private fun finish(info: VideoInfo, plan: Plan, out: File, i: Int, attempt: Int, scale: Double, fail: (String, Double) -> Unit) {
        progress = 100
        viewModelScope.launch {
            val o = withContext(Dispatchers.IO) { Compressor.probe(getApplication(), Uri.fromFile(out)) }
            if (!running) return@launch
            // Compare with the planned resolution, not the source one: a planned downscale is not an error.
            val expH = plan.outHeight ?: info.height
            val expW = if (info.height > 0) (info.width.toLong() * expH / info.height).toInt() else info.width
            val intact = o != null &&
                maxOf(o.width, o.height) >= maxOf(expW, expH) - 16 &&
                minOf(o.width, o.height) >= minOf(expW, expH) - 16 &&
                kotlin.math.abs(o.durationMs - info.durationMs) <= 1500
            if (!intact) { fail("یہ فون اس ویڈیو کو درست طرح انکوڈ نہیں کر سکا۔", scale); return@launch }
            // Aim for the target (1 GB -> ~200 MB). If the encoder overshoots, ask for proportionally less.
            val target = Compressor.plan(info).targetBytes
            val limit = if (attempt < lastAttempt) (target * 1.2).toLong() else (info.sizeBytes * 0.95).toLong()
            if (out.length() > limit) {
                val next = scale * (target.toDouble() / out.length()).coerceIn(0.3, 0.9)
                fail("سائز مطلوبہ حد تک کم نہیں ہوا۔", next); return@launch
            }
            val u = withContext(Dispatchers.IO) {
                com.procompress.vault.vault.OriginalHashes.record(getApplication(), out.name, info.uri)
                Vault.saveToGallery(getApplication(), out, info.sizeBytes)
            }
            if (running) { done = done + Done(info, out, u); next(i + 1) }
        }
    }

    fun cancel() {
        h.removeCallbacks(poller)
        try { transformer?.cancel() } catch (_: Exception) {}
        running = false; progress = 0; finished = done.isNotEmpty()
        currentOut?.takeIf { f -> done.none { it.file == f } }?.delete()
    }

    var securing by mutableStateOf(false); private set
    var note by mutableStateOf<String?>(null); private set
    var deleteRequest by mutableStateOf<android.content.IntentSender?>(null)
    private val pending = mutableListOf<Uri>()
    private var deletingAll = false
    private var failedCount = 0
    private val deletedMsg = "اصل ویڈیو ختم کر دی گئی؛ کمپریس شدہ ویڈیو گیلری میں محفوظ ہے۔"
    private val keptMsg = "اصل ویڈیو برقرار ہے"

    /** Deletes originals only where the compressed gallery copy is complete. Nothing goes to the vault. */
    fun deleteOriginals() {
        if (securing || originalsGone || done.isEmpty()) return
        securing = true; note = null
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val items = done
            val safe = withContext(Dispatchers.IO) {
                items.filter { d ->
                    d.gallery != null && d.file.length() > 0 && runCatching {
                        ctx.contentResolver.openFileDescriptor(d.gallery, "r")?.use { it.statSize }
                    }.getOrNull() == d.file.length()
                }
            }
            // A new compressed output must never be a delete target.
            val outputNames = items.map { it.file.name }.toSet()
            val outputUris = items.mapNotNull { it.gallery }.toSet()
            val outputIds = outputUris.mapNotNull { runCatching { android.content.ContentUris.parseId(it) }.getOrNull() }.toSet()
            val targets = safe.filterNot { d ->
                val source = d.info.uri
                val id = runCatching {
                    val media = com.procompress.vault.vault.GalleryRemover.mediaUri(source)
                        ?: source.takeIf { it.authority == android.provider.MediaStore.AUTHORITY }
                    media?.let { android.content.ContentUris.parseId(it) }
                }.getOrNull()
                source in outputUris || d.info.name in outputNames || (id != null && id in outputIds)
            }
            deletingAll = targets.size == items.size
            pending.clear()
            failedCount = withContext(Dispatchers.IO) {
                com.procompress.vault.vault.GalleryRemover.queue(ctx, targets.map { it.info.uri }.distinct(), pending)
            }
            securing = false
            if (safe.size < items.size) note = "$keptMsg: ${items.size - safe.size} ویڈیو کی کمپریس کاپی گیلری میں مکمل نہیں۔"
            if (targets.size < safe.size) note = "کمپریس شدہ ویڈیو محفوظ رکھنے کے لیے ${safe.size - targets.size} فائل کو ہاتھ نہیں لگایا گیا۔"
            if (targets.isNotEmpty()) removePending()
        }
    }

    private fun removePending() {
        try {
            val request = com.procompress.vault.vault.GalleryRemover.remove(getApplication(), pending)
            if (request != null) deleteRequest = request else finishDelete()
        } catch (e: Exception) { pending.clear(); note = "$keptMsg: ${e.message}" }
    }

    private fun finishDelete() {
        if (failedCount > 0) note = "$keptMsg: فائل کا راستہ یا اجازت دستیاب نہیں۔ گیلری سے خود حذف کریں۔"
        else { if (deletingAll) originalsGone = true; note = listOfNotNull(note, deletedMsg).joinToString("\n") }
    }

    fun onDeleteResult(ok: Boolean) {
        if (!ok) { pending.clear(); note = "$keptMsg: آپ نے اجازت نہیں دی۔" }
        else if (android.os.Build.VERSION.SDK_INT >= 30) { pending.clear(); finishDelete() }
        else removePending()
    }

    fun reset() {
        queue = emptyList(); done = emptyList(); current = 0; progress = 0
        running = false; finished = false; error = null; originalsGone = false; note = null; pending.clear()
    }

    override fun onCleared() { h.removeCallbacks(poller); try { transformer?.cancel() } catch (_: Exception) {} }
}
