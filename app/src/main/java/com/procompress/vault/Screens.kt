package com.procompress.vault

import android.app.Activity
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.activity.result.IntentSenderRequest
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun VideoPlayer(uri: Uri, muted: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val player = remember(uri, muted) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(MediaItem.fromUri(uri)); volume = if (muted) 0f else 1f; prepare()
        }
    }
    DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(factory = { PlayerView(it).apply { this.player = player } }, update = { it.player = player }, modifier = modifier)
}

// ---------------- Compress (batch) ----------------
private fun deleteOriginals(c: Context, uris: List<Uri>, launch: (IntentSender) -> Unit, done: (Boolean) -> Unit) {
    fun tryDel(u: Uri): Boolean {
        try { if (DocumentsContract.deleteDocument(c.contentResolver, u)) return true } catch (_: Exception) {}
        try { if (c.contentResolver.delete(u, null, null) > 0) return true } catch (_: Exception) {}
        return false
    }
    val left = uris.filter { !tryDel(it) }
    if (left.isEmpty()) { done(true); return }
    if (Build.VERSION.SDK_INT >= 30) {
        try {
            val m = left.mapNotNull { if (Build.VERSION.SDK_INT >= 31) MediaStore.getMediaUri(c, it) else it }
            if (m.isNotEmpty()) { launch(MediaStore.createDeleteRequest(c.contentResolver, m).intentSender); return }
        } catch (_: Exception) {}
    }
    done(false)
}

@Composable
fun CompressScreen(vm: CompressVM, act: MainActivity) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableIntStateOf(0) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { l ->
        if (l.isNotEmpty()) { msg = null; preview = 0; vm.pick(l) }
    }
    val delLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) { vm.originalsGone = true; msg = "Originals deleted. Space freed." }
    }
    DisposableEffect(vm.running) {
        if (vm.running) act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val queue = vm.queue; val done = vm.done
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { picker.launch("video/*") }, enabled = !vm.running, modifier = Modifier.fillMaxWidth()) {
            Text("Pick Videos (select several)")
        }
        vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (queue.isNotEmpty() && !vm.finished) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${queue.size} video(s) selected", fontWeight = FontWeight.Bold)
                    queue.take(5).forEach { Text("• ${it.name} (${fmt(it.sizeBytes)})", maxLines = 1, style = MaterialTheme.typography.bodySmall) }
                    if (queue.size > 5) Text("+ ${queue.size - 5} more", style = MaterialTheme.typography.bodySmall)
                    Text("Original total: ${fmt(queue.sumOf { it.sizeBytes })}")
                    Text("Final total: ~${fmt(queue.sumOf { Compressor.plan(it).targetBytes })}", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Text("Up to 1080p · HEVC/H.264 · AAC", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!vm.running) {
                Button(onClick = { vm.compress() }, modifier = Modifier.fillMaxWidth()) { Text("Compress Now") }
            } else {
                val overall = ((vm.current + vm.progress / 100f) / queue.size).coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { overall }, modifier = Modifier.fillMaxWidth())
                Text("Compressing video ${vm.current + 1} of ${queue.size}… ${vm.progress}%", fontWeight = FontWeight.Bold)
                Text("${queue.getOrNull(vm.current)?.name ?: ""} · ${vm.codec}", maxLines = 1, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { vm.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
            }
        }

        if (vm.finished) {
            if (done.isNotEmpty()) {
                Text("Original: ${fmt(done.sumOf { it.info.sizeBytes })}  →  Compressed: ${fmt(done.sumOf { it.file.length() })}", fontWeight = FontWeight.Bold)
                done.getOrNull(preview)?.let { d ->
                    Row(Modifier.fillMaxWidth().height(220.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("Original", style = MaterialTheme.typography.labelMedium)
                            if (!vm.originalsGone) VideoPlayer(d.info.uri, true, Modifier.fillMaxWidth().weight(1f)) else Text("Deleted")
                        }
                        Column(Modifier.weight(1f)) {
                            Text("Compressed", style = MaterialTheme.typography.labelMedium)
                            VideoPlayer(Uri.fromFile(d.file), false, Modifier.fillMaxWidth().weight(1f))
                        }
                    }
                }
                done.forEachIndexed { i, d ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(d.info.name, fontWeight = FontWeight.Bold, maxLines = 1)
                            Text("${fmt(d.info.sizeBytes)} → ${fmt(d.file.length())}", style = MaterialTheme.typography.bodySmall)
                            Text(if (d.gallery != null) "✓ Saved to Gallery › Compressor App" else "Kept in app (gallery save needs Android 10+)", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { preview = i }) { Text("Preview") }
                                Button(onClick = { msg = if (vm.moveToVault(d)) "Moved to Vault (removed from Gallery)." else "Move failed." }) { Text("🔒 Move to Vault") }
                            }
                        }
                    }
                }
                OutlinedButton(
                    enabled = !vm.originalsGone, modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        deleteOriginals(ctx, done.map { it.info.uri }, { delLauncher.launch(IntentSenderRequest.Builder(it).build()) }) { ok ->
                            if (ok) { vm.originalsGone = true; msg = "Originals deleted. Space freed." } else msg = "Could not delete some originals. Delete them from your Gallery."
                        }
                    }
                ) { Text("Delete Originals to Free Space") }
            }
            TextButton(onClick = { vm.reset(); preview = 0 }, modifier = Modifier.fillMaxWidth()) { Text("Compress more videos") }
        }
        msg?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
    }
}

// ---------------- Vault ----------------
@Composable
fun PinPad(title: String, error: String?, bio: (() -> Unit)?, onPin: (String) -> Unit) {
    var pin by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(4) { i ->
                Box(Modifier.size(16.dp).clip(CircleShape).background(if (i < pin.length) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant))
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(error ?: " ", color = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(8.dp))
        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf(if (bio != null) "👆" else "", "0", "⌫"))
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { k ->
                    if (k.isEmpty()) Spacer(Modifier.size(72.dp)) else
                        FilledTonalButton(modifier = Modifier.size(72.dp), contentPadding = PaddingValues(0.dp), onClick = {
                            when (k) {
                                "⌫" -> pin = pin.dropLast(1)
                                "👆" -> bio?.invoke()
                                else -> if (pin.length < 4) {
                                    pin += k
                                    if (pin.length == 4) { val p = pin; pin = ""; onPin(p) }
                                }
                            }
                        }) { Text(k, style = MaterialTheme.typography.titleLarge) }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
fun VaultScreen(act: FragmentActivity) {
    val ctx = LocalContext.current
    var hasPin by remember { mutableStateOf(Vault.hasPin(ctx)) }
    var first by remember { mutableStateOf<String?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    val bioOk = Vault.canBio(ctx)

    if (!hasPin) {
        PinPad(if (first == null) "Create a 4-digit PIN" else "Confirm your PIN", err, null) { p ->
            val f = first
            if (f == null) { first = p; err = null }
            else if (f == p) { Vault.setPin(ctx, p); hasPin = true; AppState.unlocked = true; first = null; err = null }
            else { err = "PINs don't match"; first = null }
        }
    } else if (!AppState.unlocked) {
        LaunchedEffect(Unit) { if (bioOk) Vault.promptBio(act) { AppState.unlocked = true } }
        PinPad("Enter PIN", err, if (bioOk) ({ Vault.promptBio(act) { AppState.unlocked = true } }) else null) { p ->
            if (Vault.check(ctx, p)) { AppState.unlocked = true; err = null } else err = "Wrong PIN"
        }
    } else {
        VaultContent(act)
    }
}

@Composable
fun VaultContent(act: FragmentActivity) {
    val ctx = LocalContext.current
    var rev by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf<File?>(null) }
    var msg by remember { mutableStateOf<String?>(null) }
    val files = remember(rev) { Vault.dir(ctx).listFiles().orEmpty().filter { it.isFile }.sortedByDescending { it.lastModified() } }

    DisposableEffect(Unit) {
        act.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { act.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("🔓 ${files.size} private video(s)", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            OutlinedButton(onClick = { AppState.unlocked = false }) { Text("Lock") }
        }
        msg?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        if (files.isEmpty()) Text("Vault is empty. Compress a video, then tap \"Move to Vault\".")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(files, key = { it.name }) { f ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(f.name, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text(fmt(f.length()), style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { playing = f }) { Text("Play") }
                            OutlinedButton(onClick = {
                                if (Vault.saveToGallery(ctx, f) != null) { f.delete(); rev++; msg = "Restored to Gallery." } else msg = "Restore needs Android 10+."
                            }) { Text("Restore") }
                            TextButton(onClick = { f.delete(); rev++ }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }
    playing?.let { f ->
        Dialog(onDismissRequest = { playing = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    VideoPlayer(Uri.fromFile(f), false, Modifier.fillMaxWidth().weight(1f))
                    Button(onClick = { playing = null }, modifier = Modifier.fillMaxWidth().padding(12.dp)) { Text("Close") }
                }
            }
        }
    }
}

// ---------------- Cloud ----------------
@Composable
fun CloudScreen(profile: Profile?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    if (profile == null) {
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text("Open the side menu and tap \"Sign in with Gmail\" to use Cloud backup.")
        }
        return
    }
    var rev by remember { mutableIntStateOf(0) }
    var cloud by remember { mutableStateOf<List<CloudFile>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }
    var upName by remember { mutableStateOf<String?>(null) }
    var upPct by remember { mutableIntStateOf(0) }

    fun refresh() {
        scope.launch {
            if (!Auth.online(ctx)) { status = "Offline — cloud unavailable. Local files are safe."; return@launch }
            if (!Cloud.configured(ctx)) { status = "Add your Firebase keys in res/values/strings.xml to enable Cloud."; return@launch }
            try { cloud = Cloud.list(ctx); status = null } catch (e: Exception) { status = e.message ?: "Could not load cloud library" }
        }
    }
    LaunchedEffect(profile) { refresh() }
    val local = remember(rev) {
        (Vault.compressedDir(ctx).listFiles().orEmpty().toList() + Vault.dir(ctx).listFiles().orEmpty().toList())
            .filter { it.isFile }.sortedByDescending { it.lastModified() }
    }
    val cloudNames = cloud.map { it.name }.toSet()

    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("On this phone", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { refresh() }) { Text("Refresh") }
            }
            status?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        if (local.isEmpty()) item { Text("No compressed videos yet.") }
        items(local, key = { it.absolutePath }) { f ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(f.name, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(fmt(f.length()), style = MaterialTheme.typography.bodySmall)
                    if (upName == f.name) {
                        LinearProgressIndicator(progress = { upPct / 100f }, modifier = Modifier.fillMaxWidth())
                        Text("Uploading $upPct%")
                    } else if (f.name in cloudNames) {
                        Text("☁ Backed up")
                        OutlinedButton(onClick = { f.delete(); rev++ }) { Text("Remove Local Copy") }
                    } else {
                        Button(enabled = upName == null, onClick = {
                            scope.launch {
                                upName = f.name; upPct = 0
                                try { Cloud.upload(ctx, f) { upPct = it }; refresh() }
                                catch (e: Exception) { status = "Upload failed: ${e.message}" }
                                upName = null
                            }
                        }) { Text("Upload to Cloud") }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)); Text("Cloud library (${cloud.size})", style = MaterialTheme.typography.titleMedium) }
        items(cloud, key = { "c_" + it.name }) { c ->
            ListItem(headlineContent = { Text(c.name, maxLines = 1) }, supportingContent = { Text(fmt(c.size)) })
        }
    }
}
