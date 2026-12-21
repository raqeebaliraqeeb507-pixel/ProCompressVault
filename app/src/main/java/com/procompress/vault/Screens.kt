package com.procompress.vault

import android.app.Activity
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

// ---------------- Compress ----------------
@Composable
fun CompressScreen(vm: CompressVM, act: MainActivity) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val u = r.data?.data
        if (r.resultCode == Activity.RESULT_OK && u != null) {
            try {
                ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (_: Exception) {
                try { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            }
            msg = null; vm.pick(u)
        }
    }
    val delLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) { vm.originalGone = true; msg = "Original deleted. Space freed." }
    }
    DisposableEffect(vm.running) {
        if (vm.running) act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val info = vm.info; val plan = vm.plan; val out = vm.output
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = {
                picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "video/*"; addCategory(Intent.CATEGORY_OPENABLE)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                })
            },
            enabled = !vm.running, modifier = Modifier.fillMaxWidth()
        ) { Text("Pick Video") }

        vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (info != null && plan != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(info.name, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("Original size: ${fmt(info.sizeBytes)}")
                    Text("Final compressed size: ~${fmt(plan.targetBytes)}", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Text("${info.width}×${info.height} → " + (if (plan.outHeight != null) "1080p" else "same HD resolution") + " · HEVC/AAC")
                }
            }
        }
        if (info != null && out == null) {
            if (!vm.running) {
                Button(onClick = { vm.compress() }, modifier = Modifier.fillMaxWidth()) { Text("Compress Now") }
            } else {
                LinearProgressIndicator(progress = { vm.progress / 100f }, modifier = Modifier.fillMaxWidth())
                Text("${vm.progress}% · ${vm.codec}")
                OutlinedButton(onClick = { vm.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
            }
        }
        if (info != null && out != null) {
            Text("Original: ${fmt(info.sizeBytes)}  →  Compressed: ${fmt(out.length())}", fontWeight = FontWeight.Bold)
            Text("Saved ${fmt((info.sizeBytes - out.length()).coerceAtLeast(0))}", color = MaterialTheme.colorScheme.primary)
            var saved by remember(out) { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().height(220.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Original", style = MaterialTheme.typography.labelMedium)
                    if (!vm.originalGone) VideoPlayer(info.uri, true, Modifier.fillMaxWidth().weight(1f)) else Text("Deleted")
                }
                Column(Modifier.weight(1f)) {
                    Text("Compressed", style = MaterialTheme.typography.labelMedium)
                    VideoPlayer(Uri.fromFile(out), false, Modifier.fillMaxWidth().weight(1f))
                }
            }
            Button(onClick = {
                msg = if (Vault.moveIn(ctx, out)) "Moved to Vault. Open Locked Vault to watch it." else "Move failed."
                vm.reset()
            }, modifier = Modifier.fillMaxWidth()) { Text("🔒 Move to Vault") }
            Button(enabled = !saved, onClick = {
                if (Vault.saveToGallery(ctx, out, info.sizeBytes) != null) { saved = true; msg = "Saved to Gallery › Compressor App." }
                else msg = "Gallery save needs Android 10+."
            }, modifier = Modifier.fillMaxWidth()) { Text(if (saved) "✓ Saved to Gallery" else "Save to Gallery") }
            OutlinedButton(
                onClick = {
                    Vault.deleteOriginal(ctx, info.uri, { delLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(it).build()) }) { ok ->
                        if (ok) { vm.originalGone = true; msg = "Original deleted. Space freed." } else msg = "Could not delete original. Delete it from your Gallery."
                    }
                },
                enabled = !vm.originalGone, modifier = Modifier.fillMaxWidth()
            ) { Text("Delete Original to Free Space") }
            TextButton(onClick = { vm.reset() }, modifier = Modifier.fillMaxWidth()) { Text("Compress another video") }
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
