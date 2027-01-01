package com.procompress.vault

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.procompress.vault.vault.Pcv
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

internal data class Thumb(val image: Bitmap?, val durationMs: Long)

/** Thumbnails stay in memory only, so vault frames are never written to disk. */
object VideoThumbs {
    private val cache = LruCache<String, Thumb>(60)
    private val gate = Semaphore(2)
    fun clear() = cache.evictAll()

    internal suspend fun load(c: Context, source: Any): Thumb? = withContext(Dispatchers.IO) {
        val id = if (source is File) "${source.path}:${source.length()}:${source.lastModified()}" else source.toString()
        cache.get(id) ?: gate.withPermit {
            val r = MediaMetadataRetriever()
            var data: MediaDataSource? = null
            try {
                when {
                    source is Uri -> r.setDataSource(c, source)
                    source is File && source.extension == "pcv" -> {
                        data = Pcv.retrieverSource(c, source)
                        r.setDataSource(data)
                    }
                    source is File && source.extension != "bin" -> r.setDataSource(source.path)
                    else -> return@withPermit null
                }
                val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val frame = r.getFrameAtTime(minOf(ms, 2000L) * 1000)
                val small = frame?.let {
                    Bitmap.createScaledBitmap(it, (it.width * 180 / it.height).coerceAtLeast(1), 180, true)
                }
                Thumb(small, ms).also { cache.put(id, it) }
            } catch (e: Exception) { null }
            finally { r.release(); data?.close() }
        }
    }
}

private fun clock(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VideoRow(
    name: String, size: String, source: Any?, icon: String = "🎞",
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    selected: Boolean? = null,
    extra: @Composable ColumnScope.() -> Unit = {},
    trailing: @Composable () -> Unit = {}
) {
    val ctx = LocalContext.current
    val thumb by produceState<Thumb?>(null, source) {
        value = null
        value = source?.let { VideoThumbs.load(ctx, it) }
    }
    // Keeps the thumbnail on the left, also on right-to-left phones.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Card(Modifier.fillMaxWidth().combinedClickable(enabled = onClick != null || onLongClick != null,
            onLongClick = onLongClick, onClick = { onClick?.invoke() })) {
            Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(120.dp, 68.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black),
                    contentAlignment = Alignment.Center) {
                    val image = thumb?.image
                    if (image != null) Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Text(icon)
                    val ms = thumb?.durationMs ?: 0L
                    if (ms > 0) Text(clock(ms), Modifier.align(Alignment.BottomEnd).padding(3.dp)
                        .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(3.dp)).padding(horizontal = 4.dp),
                        color = Color.White, style = MaterialTheme.typography.labelSmall)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodyMedium)
                    Text(size, style = MaterialTheme.typography.bodySmall)
                    extra()
                }
                if (selected != null) Checkbox(selected, onCheckedChange = null)
                trailing()
            }
        }
    }
}
