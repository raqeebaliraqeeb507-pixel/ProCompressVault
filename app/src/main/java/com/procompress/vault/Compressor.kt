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
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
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
import kotlin.math.min
import kotlin.math.roundToInt

data class VideoInfo(val uri: Uri, val name: String, val sizeBytes: Long, val durationMs: Long, val width: Int, val height: Int)
data class Plan(val targetBytes: Long, val videoBitrate: Int, val outHeight: Int?)

object Compressor {
    private const val RATIO = 0.20          // 1 GB -> ~205 MB
    private const val AUDIO_BPS = 160_000L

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

    fun plan(i: VideoInfo): Plan {
        val target = (i.sizeBytes * RATIO).toLong()
        val secs = (i.durationMs / 1000.0).coerceAtLeast(1.0)
        val vb = ((target * 8 / secs) - AUDIO_BPS).toLong().coerceIn(400_000L, 80_000_000L).toInt()
        val short = min(i.width, i.height)
        val outH = if (short > 1080) ((i.height * (1080.0 / short)) / 2).roundToInt() * 2 else null
        return Plan(target, vb, outH)
    }

    fun hevcSupported(): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals("video/hevc", true) }
        }
    } catch (e: Exception) { false }

    fun start(ctx: Context, info: VideoInfo, plan: Plan, out: File, hevc: Boolean, onDone: (Exception?) -> Unit): Transformer {
        out.delete()
        val enc = DefaultEncoderFactory.Builder(ctx)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(plan.videoBitrate).build())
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
        val h = (plan.outHeight ?: info.height) and 1.inv()
        val fx: List<Effect> = if (h > 0) listOf(Presentation.createForHeight(h)) else emptyList()
        val item = EditedMediaItem.Builder(MediaItem.fromUri(info.uri))
            .setEffects(Effects(emptyList<AudioProcessor>(), fx))
            .build()
        t.start(item, out.absolutePath)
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
        run(info, Compressor.plan(info), out, Compressor.hevcSupported(), i)
    }

    private fun run(info: VideoInfo, plan: Plan, out: File, hevc: Boolean, i: Int) {
        codec = if (hevc) "H.265 (HEVC)" else "H.264"
        val fail = { e: Exception ->
            if (hevc) run(info, plan, out, false, i)
            else { out.delete(); error = "Skipped ${info.name}: ${e.message}"; next(i + 1) }
        }
        try {
            transformer = Compressor.start(getApplication(), info, plan, out, hevc) { e ->
                h.removeCallbacks(poller)
                if (e == null) finish(info, out, i) else fail(e)
            }
            h.removeCallbacks(poller); h.post(poller)
        } catch (e: Exception) { fail(e) }
    }

    private fun finish(info: VideoInfo, out: File, i: Int) {
        progress = 100
        viewModelScope.launch {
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

    fun moveToVault(d: Done): Boolean {
        val ctx = getApplication<Application>()
        d.gallery?.let { try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
        val ok = Vault.moveIn(ctx, d.file)
        if (ok) done = done - d
        return ok
    }

    fun reset() {
        queue = emptyList(); done = emptyList(); current = 0; progress = 0
        running = false; finished = false; error = null; originalsGone = false
    }

    override fun onCleared() { h.removeCallbacks(poller); try { transformer?.cancel() } catch (_: Exception) {} }
}
