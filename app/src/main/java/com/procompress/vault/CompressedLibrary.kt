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

class VaultAddVM(app: Application) : AndroidViewModel(app) {
    var busy by mutableStateOf(false); private set
    var msg by mutableStateOf<String?>(null); private set
    var version by mutableIntStateOf(0); private set
    var deleteRequest by mutableStateOf<IntentSender?>(null)
    private val pending = mutableListOf<Uri>()
    private var removed: () -> Unit = {}

    fun add(video: GalleryVideo, encryptAndDelete: Boolean, onRemoved: () -> Unit) {
        if (busy) return
        busy = true; msg = if (encryptAndDelete) "انکرپشن جاری…" else "کاپی ہو رہی ہے…"
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            try {
                var saved: VaultVideo? = null
                withContext(Dispatchers.IO) {
                    val crypto = VaultCryptoStorage(ctx, localVaultStore(ctx))
                    try { saved = crypto.import(video.uri, VAULT_ROOT_ITEMS, encryptAndDelete) }
                    catch (e: DuplicateVideoException) { } // a verified copy is already in the vault
                    Unit
                }
                if (!encryptAndDelete) { stop("والٹ میں کاپی ہو گئی؛ گیلری کی ویڈیو برقرار ہے۔"); return@launch }
                msg = "بیک اپ مکمل ہونے کا انتظار…"
                VaultSync.enqueue(ctx)
                val metered = ctx.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered
                val backedUp = !(VaultSync.wifiOnly(ctx) && metered) && kotlinx.coroutines.withTimeoutOrNull(600_000) {
                    while (localVaultStore(ctx).videos.filter { saved == null || it.id == saved?.id }
                            .any { VaultSync.state(ctx, it) != SyncState.Synced }) kotlinx.coroutines.delay(2000)
                    true
                } == true
                if (!backedUp) {
                    stop("ویڈیو والٹ میں محفوظ ہے۔ بیک اپ ابھی باقی ہے، اس لیے گیلری کاپی حذف نہیں کی گئی۔")
                    return@launch
                }
                removed = onRemoved
                pending.clear()
                check(GalleryRemover.queue(ctx, listOf(video.uri), pending) == 0) { "گیلری فائل کی شناخت نہ ہو سکی" }
                removeNext()
            } catch (e: Exception) { pending.clear(); stop("ناکام، گیلری ویڈیو برقرار ہے: ${e.message}") }
        }
    }

    private fun removeNext() {
        val dialog = GalleryRemover.remove(getApplication(), pending)
        if (dialog != null) deleteRequest = dialog
        else { removed(); stop("انکرپٹ اور بیک اپ مکمل؛ گیلری کاپی حذف ہو گئی۔") }
    }

    fun onDeleteResult(ok: Boolean) {
        if (!ok) { pending.clear(); stop("والٹ میں محفوظ ہے؛ آپ نے گیلری کاپی حذف کرنے کی اجازت نہیں دی۔"); return }
        if (Build.VERSION.SDK_INT >= 30) pending.clear()
        try { removeNext() } catch (e: Exception) { pending.clear(); stop("گیلری کاپی حذف نہ ہو سکی: ${e.message}") }
    }

    private fun stop(text: String) { msg = text; busy = false; version++ }
}

/** The Compress section's view of Movies/ProCompressVault, plus the "add to vault" dialog. */
@Composable
fun CompressedSection(compress: CompressVM, asked: Uri?, ask: (Uri?) -> Unit) {
    val ctx = LocalContext.current
    val vm: VaultAddVM = viewModel()
    var videos by remember { mutableStateOf(emptyList<GalleryVideo>()) }
    var playing by remember { mutableStateOf<GalleryVideo?>(null) }
    LaunchedEffect(vm.version, compress.done) { videos = withContext(Dispatchers.IO) { galleryVideos(ctx) } }

    val deleter = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        vm.onDeleteResult(it.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(vm.deleteRequest) {
        vm.deleteRequest?.let { vm.deleteRequest = null; deleter.launch(IntentSenderRequest.Builder(it).build()) }
    }

    Text("📁 $GALLERY_FOLDER", fontWeight = FontWeight.Bold)
    if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    vm.msg?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
    if (videos.isEmpty()) Text("ابھی کوئی کمپریس شدہ ویڈیو نہیں۔", style = MaterialTheme.typography.bodySmall)
    videos.forEach { v ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text(v.name, maxLines = 1, fontWeight = FontWeight.Bold)
                Text(fmt(v.size), style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { playing = v }) { Text("Play") }
                    OutlinedButton(onClick = { ask(v.uri) }, enabled = !vm.busy) { Text("🔒 والٹ میں ڈالیں") }
                }
            }
        }
    }

    videos.firstOrNull { it.uri == asked }?.let { v ->
        fun choose(encryptAndDelete: Boolean) {
            ask(null)
            vm.add(v, encryptAndDelete) {
                File(Vault.compressedDir(ctx), v.name).delete() // the app's private copy must not survive
                compress.done = compress.done.filterNot { it.file.name == v.name }
            }
        }
        AlertDialog(onDismissRequest = { ask(null) },
            title = { Text("والٹ میں ڈالیں") },
            text = {
                Column {
                    TextButton(onClick = { choose(true) }, enabled = !vm.busy) { Text("انکرپٹ کریں اور اصل ویڈیو ڈیلیٹ کریں") }
                    TextButton(onClick = { choose(false) }, enabled = !vm.busy) { Text("صرف والٹ میں کاپی کریں") }
                }
            },
            confirmButton = { TextButton({ ask(null) }) { Text("منسوخ") } })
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
