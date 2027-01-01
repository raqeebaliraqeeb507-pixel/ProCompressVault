package com.procompress.vault

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun allVideos(c: Context): List<GalleryVideo> {
    val table = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val columns = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE)
    return runCatching {
        c.contentResolver.query(table, columns, null, null, "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use {
            buildList {
                while (it.moveToNext()) add(GalleryVideo(ContentUris.withAppendedId(table, it.getLong(0)), it.getString(1) ?: "video.mp4", it.getLong(2)))
            }
        }
    }.getOrNull() ?: emptyList()
}

/** In-app gallery with tick marks; MediaStore URIs can later be removed with a delete request. */
@Composable
fun VideoPickerDialog(removeAfter: Boolean, onRemoveAfter: (Boolean) -> Unit, onDismiss: () -> Unit, onAdd: (List<Uri>) -> Unit) {
    val ctx = LocalContext.current
    var videos by remember { mutableStateOf<List<GalleryVideo>?>(null) }
    var picked by remember { mutableStateOf(emptySet<Uri>()) }
    LaunchedEffect(Unit) { videos = withContext(Dispatchers.IO) { allVideos(ctx) } }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Text("✓ ${picked.size}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Button(onClick = { onAdd(picked.toList()) }, enabled = picked.isNotEmpty()) { Text("Add") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(removeAfter, onRemoveAfter)
                    Text("Remove originals from gallery after saving")
                }
                val list = videos
                if (list == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (list.isEmpty()) Text("گیلری میں کوئی ویڈیو نہیں ملی۔")
                else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(list, key = { it.uri.toString() }) { v ->
                        val ticked = v.uri in picked
                        VideoRow(v.name, fmt(v.size), v.uri, selected = ticked,
                            onClick = { picked = if (ticked) picked - v.uri else picked + v.uri })
                    }
                }
            }
        }
    }
}
