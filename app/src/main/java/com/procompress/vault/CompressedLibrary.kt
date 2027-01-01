package com.procompress.vault

import android.app.Activity
import android.app.Application
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.procompress.vault.vault.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

const val GALLERY_FOLDER = "ProCompressVault"

data class GalleryVideo(val uri: Uri, val name: String, val size: Long)

fun galleryVideos(c: Context): List<GalleryVideo> {
    val table = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val (where, arg) =
        if (Build.VERSION.SDK_INT >= 29) "${MediaStore.Video.Media.RELATIVE_PATH}=?" to "Movies/$GALLERY_FOLDER/"
        else "${MediaStore.Video.Media.DATA} LIKE ?" to "%/Movies/$GALLERY_FOLDER/%"
    val columns = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.SIZE)
    return runCatching {
        c.contentResolver.query(table, columns, where, arrayOf(arg), "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use {
            buildList {
                while (it.moveToNext()) add(GalleryVideo(ContentUris.withAppendedId(table, it.getLong(0)), it.getString(1) ?: "video.mp4", it.getLong(2)))
            }
        }
    }.getOrNull() ?: emptyList()
}

class BackupWorker(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try { if (VaultSync.upload(applicationContext)) Result.success() else Result.retry() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { Backup.status = "بیک اپ رکا: ${e.message}"; Result.retry() }
    }
}

/** The Compress section's view of Movies/ProCompressVault. */
@Composable
fun CompressedSection(compress: CompressVM) {
    val ctx = LocalContext.current
    var videos by remember { mutableStateOf(emptyList<GalleryVideo>()) }
    var playing by remember { mutableStateOf<GalleryVideo?>(null) }
    LaunchedEffect(compress.done) { videos = withContext(Dispatchers.IO) { galleryVideos(ctx) } }

    Text("📁 $GALLERY_FOLDER", fontWeight = FontWeight.Bold)
    if (videos.isEmpty()) Text("ابھی کوئی کمپریس شدہ ویڈیو نہیں۔", style = MaterialTheme.typography.bodySmall)
    videos.forEach { v ->
        key(v.uri) { VideoRow(v.name, fmt(v.size), v.uri, onClick = { playing = v }) }
    }

    playing?.let { v ->
        Dialog(onDismissRequest = { playing = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column {
                    VideoPlayer(v.uri, false, Modifier.fillMaxWidth().weight(1f), autoPlay = true)
                    Button(onClick = { playing = null }, modifier = Modifier.fillMaxWidth().padding(12.dp)) { Text("Close") }
                }
            }
        }
    }
}
