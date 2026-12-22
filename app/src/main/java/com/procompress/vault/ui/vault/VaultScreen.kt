package com.procompress.vault.ui.vault

import android.Manifest
import android.app.Activity
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.procompress.vault.ui.common.ForegroundPlaybackGuard
import com.procompress.vault.vault.*
import kotlinx.coroutines.*
import java.io.File

/** Show only after your wallet lock has unlocked. */
@Composable
fun VaultScreen(accountId: String, sync: VaultSyncHook) {
    val context = LocalContext.current
    val store = remember(accountId) { VaultFolderStore(context, accountId, sync) }
    val crypto = remember(store) { VaultCryptoStorage(context, store) }
    val scope = rememberCoroutineScope()
    var version by remember { mutableStateOf(0) }
    var folderId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<VaultFolder?>(null) } // empty id = new
    var deleting by remember { mutableStateOf<VaultFolder?>(null) }
    var moving by remember { mutableStateOf<VaultVideo?>(null) }
    var preview by remember { mutableStateOf<File?>(null) }
    val pending = remember { mutableListOf<Uri>() }
    val previewDir = remember { File(context.cacheDir, "vault_preview") }
    LaunchedEffect(Unit) { previewDir.deleteRecursively() }

    fun work(label: String, block: suspend () -> String) {
        busy = true; message = label
        scope.launch {
            message = try { withContext(Dispatchers.IO) { block() } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { "Failed: ${e.message}" }
            busy = false; version++
        }
    }

    lateinit var launchDelete: (android.content.IntentSender) -> Unit
    fun removeOriginals() {
        try { GalleryRemover.remove(context, pending)?.let { launchDelete(it) } }
        catch (e: Exception) { message = "Saved in vault, but originals remain: ${e.message}" }
    }
    val deleteDialog = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        if (it.resultCode != Activity.RESULT_OK) { pending.clear(); message = "Saved in vault. Originals were kept in the gallery." }
        else if (Build.VERSION.SDK_INT >= 30) { pending.clear(); message = "Moved to vault and removed from gallery" }
        else removeOriginals()
    }
    launchDelete = { deleteDialog.launch(IntentSenderRequest.Builder(it).build()) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val target = folderId
        if (target != null && uris.isNotEmpty()) {
            busy = true; message = "Encrypting and verifying ${uris.size} video(s)..."
            scope.launch {
                var failed = 0; var manual = 0
                withContext(Dispatchers.IO) {
                    uris.forEach { uri ->
                        try {
                            crypto.import(uri, target)
                            val media = GalleryRemover.mediaUri(uri)
                            if (media != null) pending.add(media) else manual++
                        } catch (e: Exception) { failed++ }
                    }
                }
                busy = false; version++
                message = "Saved ${uris.size - failed}. Failed: $failed. Delete manually: $manual"
                removeOriginals()
            }
        }
    }
    val oldStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) message = "Permission granted. Tap the action again." else message = "Storage permission denied"
    }
    fun allowed(): Boolean {
        val ok = Build.VERSION.SDK_INT >= 29 ||
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!ok) oldStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        return ok
    }

    BackHandler(folderId != null) { folderId = null }
    val folders = remember(version, store) { store.folders }
    val videos = remember(version, store, folderId) { store.videos.filter { it.folderId == folderId } }

    Box(Modifier.fillMaxSize().padding(16.dp)) {
        Column {
            if (folderId != null) TextButton({ folderId = null }) { Text("Back") }
            Text(folders.find { it.id == folderId }?.name ?: "Private Vault", style = MaterialTheme.typography.headlineSmall)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(message)
            LazyColumn(Modifier.weight(1f)) {
                if (folderId == null) items(folders, key = { it.id }) { f ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(f.name, Modifier.weight(1f).clickable(!busy) { folderId = f.id }.padding(12.dp))
                        TextButton({ naming = f }, enabled = !busy) { Text("Rename") }
                        TextButton({ deleting = f }, enabled = !busy) { Text("Delete") }
                    }
                } else items(videos, key = { it.id }) { v ->
                    Column(Modifier.padding(8.dp)) {
                        Text(v.name)
                        Row {
                            TextButton({ work("Opening...") {
                                previewDir.mkdirs()
                                val file = File(previewDir, v.id)
                                file.outputStream().use { crypto.decrypt(store.file(v), it) }
                                preview = file; ""
                            } }, enabled = !busy) { Text("Play") }
                            TextButton({ moving = v }, enabled = !busy) { Text("Move") }
                            TextButton({ if (allowed()) work("Restoring...") { crypto.restore(v); "Restored to Movies/ProCompressVault" } },
                                enabled = !busy) { Text("Restore to Gallery") }
                        }
                    }
                }
            }
        }
        Box(Modifier.align(Alignment.BottomEnd)) {
            FloatingActionButton({ if (!busy) menu = true }) { Text("+", style = MaterialTheme.typography.headlineMedium) }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Add video") }, {
                    menu = false
                    if (folderId == null) message = "Open or create a folder first"
                    else if (allowed()) picker.launch(arrayOf("video/*"))
                })
                DropdownMenuItem({ Text("New folder") }, { menu = false; naming = VaultFolder("", "") })
            }
        }
    }

    naming?.let { f ->
        var name by remember(f) { mutableStateOf(f.name) }
        AlertDialog(onDismissRequest = { naming = null },
            title = { Text(if (f.id.isEmpty()) "New folder" else "Rename folder") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true) },
            confirmButton = { TextButton({
                naming = null
                work("Saving...") { if (f.id.isEmpty()) store.createFolder(name.trim()) else store.renameFolder(f.id, name.trim()); "" }
            }, enabled = name.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton({ naming = null }) { Text("Cancel") } })
    }
    deleting?.let { f ->
        AlertDialog(onDismissRequest = { deleting = null },
            title = { Text("Delete ${f.name}?") },
            text = { Text("This permanently deletes ${store.videos.count { it.folderId == f.id }} video(s) inside. Restore or move any you want first.") },
            confirmButton = { TextButton({ deleting = null; work("Deleting...") { store.deleteFolder(f.id); "Folder deleted" } }) { Text("Delete") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } })
    }
    moving?.let { v ->
        AlertDialog(onDismissRequest = { moving = null },
            title = { Text("Move to") },
            text = { Column {
                val others = folders.filter { it.id != v.folderId }
                if (others.isEmpty()) Text("Create another folder first")
                others.forEach { f -> TextButton({ moving = null; work("Moving...") { store.move(v, f.id); "Moved" } }) { Text(f.name) } }
            } },
            confirmButton = { TextButton({ moving = null }) { Text("Cancel") } })
    }
    preview?.let { file ->
        Dialog(onDismissRequest = { preview = null }) {
            val owner = LocalLifecycleOwner.current
            val player = remember(file) {
                ExoPlayer.Builder(context).build().apply {
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                    prepare()
                    playWhenReady = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                }
            }
            // The dialog shares the activity lifecycle, so the guard sees app backgrounding.
            DisposableEffect(player, owner) {
                val guard = ForegroundPlaybackGuard.of(player)
                owner.lifecycle.addObserver(guard)
                onDispose { owner.lifecycle.removeObserver(guard); player.release(); file.delete() }
            }
            AndroidView({ PlayerView(it).apply { this.player = player } }, Modifier.fillMaxWidth().height(320.dp))
        }
    }
}
