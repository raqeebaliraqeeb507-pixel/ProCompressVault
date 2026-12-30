package com.procompress.vault

import android.Manifest
import android.app.Activity
import android.app.Application
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.procompress.vault.vault.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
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
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun VideoPlayer(uri: Uri, muted: Boolean, modifier: Modifier = Modifier, autoPlay: Boolean = false, onEnded: () -> Unit = {}) {
    val ended by rememberUpdatedState(onEnded)
    val ctx = LocalContext.current
    val player = remember(uri, muted) {
        val builder = ExoPlayer.Builder(ctx)
        // autoPlay is the vault player: start after a small local buffer.
        if (autoPlay) builder.setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(1500, 15000, 250, 500).build())
        if (uri.path?.endsWith(".bin") == true) {
            val crypto = VaultCryptoStorage(ctx, VaultFolderStore(ctx, "local") { _, _ -> })
            builder.setMediaSourceFactory(ProgressiveMediaSource.Factory(crypto.streamingSource()))
        }
        builder.build().apply {
            setMediaItem(MediaItem.fromUri(uri)); volume = if (muted) 0f else 1f; playWhenReady = autoPlay; prepare()
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) ended() }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener); player.release() }
    }
    AndroidView(factory = { PlayerView(it).apply { this.player = player } }, update = { it.player = player }, modifier = modifier)
}

// ---------------- 3D style ----------------
// These same-package Card/Button names take priority over the material3.* import.
@Composable
private fun Modifier.raised(shape: Shape, top: Color, bottom: Color, enabled: Boolean = true): Modifier {
    var down by remember { mutableStateOf(false) }
    val press by animateFloatAsState(if (down && enabled) 1f else 0f, label = "press")
    return this
        .graphicsLayer { scaleX = 1f - 0.04f * press; scaleY = scaleX; rotationX = 6f * press; alpha = if (enabled) 1f else 0.45f }
        .shadow(if (enabled) 6.dp else 0.dp, shape)
        .background(Brush.verticalGradient(listOf(top, bottom)), shape)
        .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.55f), Color.Black.copy(alpha = 0.2f))), shape)
        .pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false); down = true
                waitForUpOrCancellation(); down = false
            }
        }
}

@Composable
internal fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    androidx.compose.material3.Card(
        modifier.raised(shape, lerp(c.surface, c.primary, 0.08f), lerp(c.surface, c.tertiary, 0.22f)),
        shape = shape, colors = CardDefaults.cardColors(containerColor = Color.Transparent, contentColor = c.onSurface),
        content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Button3D(onClick: () -> Unit, modifier: Modifier, enabled: Boolean, padding: PaddingValues,
                     base: Color, ink: Color, content: @Composable RowScope.() -> Unit) {
    androidx.compose.material3.Button(
        onClick,
        modifier.minimumInteractiveComponentSize().raised(CircleShape, lerp(base, Color.White, 0.15f), lerp(base, Color.Black, 0.18f), enabled),
        enabled = enabled, contentPadding = padding,
        colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent, contentColor = ink,
            disabledContainerColor = Color.Transparent, disabledContentColor = ink),
        content = content)
}

@Composable
internal fun Button(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
                    contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit) =
    Button3D(onClick, modifier, enabled, contentPadding, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary, content)

@Composable
internal fun OutlinedButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
                            contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit) =
    Button3D(onClick, modifier, enabled, contentPadding, MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer, content)

@Composable
internal fun FilledTonalButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
                               contentPadding: PaddingValues = ButtonDefaults.ContentPadding, content: @Composable RowScope.() -> Unit) =
    Button3D(onClick, modifier, enabled, contentPadding, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, content)

// ---------------- Compress (batch) ----------------
@Composable
fun CompressScreen(vm: CompressVM, act: MainActivity) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableIntStateOf(0) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { l ->
        if (l.isNotEmpty()) { msg = null; preview = 0; vm.pick(l) }
    }
    val delLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        vm.onDeleteResult(r.resultCode == Activity.RESULT_OK)
    }
    var confirmDelete by remember { mutableStateOf(false) }
    LaunchedEffect(vm.deleteRequest) {
        vm.deleteRequest?.let { vm.deleteRequest = null; delLauncher.launch(IntentSenderRequest.Builder(it).build()) }
    }
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false },
        title = { Text("اصل ویڈیو حذف کریں؟") },
        text = { Text("کمپریس شدہ کاپی والٹ میں محفوظ کرنے کے بعد اصل ویڈیو مستقل حذف ہو جائے گی۔") },
        confirmButton = { TextButton({ confirmDelete = false; vm.saveAndDelete(vm.done, false) }) { Text("حذف کریں") } },
        dismissButton = { TextButton({ confirmDelete = false }) { Text("منسوخ") } })
    DisposableEffect(vm.running) {
        if (vm.running) act.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { act.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val queue = vm.queue; val done = vm.done
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { picker.launch(arrayOf("video/*")) }, enabled = !vm.running, modifier = Modifier.fillMaxWidth()) {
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
                                Button(enabled = !vm.securing, onClick = { msg = null; vm.saveAndDelete(listOf(d), true) }) { Text("🔒 Move to Vault") }
                            }
                        }
                    }
                }
                if (!vm.originalsGone && done.all { it.file.length() > 0 }) Button(
                    enabled = !vm.securing, modifier = Modifier.fillMaxWidth(), onClick = { msg = null; confirmDelete = true }
                ) { Text("Delete Original Video / اصل ویڈیو حذف کریں") }
            }
            TextButton(onClick = { vm.reset(); preview = 0 }, modifier = Modifier.fillMaxWidth()) { Text("Compress more videos") }
        }
        if (vm.securing) LinearProgressIndicator(Modifier.fillMaxWidth())
        (vm.note ?: msg)?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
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
    // Registered above the lock gate so a result still arrives if the vault re-locks.
    val vm: VaultVM = viewModel()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        AppState.picking = false; vm.add(it)
    }
    val deleter = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        AppState.picking = false; vm.onDeleteResult(it.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(vm.deleteRequest) {
        vm.deleteRequest?.let {
            vm.deleteRequest = null; AppState.beginPick()
            deleter.launch(IntentSenderRequest.Builder(it).build())
        }
    }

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
        VaultContent(act, vm) { types ->
            AppState.beginPick()
            try { picker.launch(types) }
            catch (e: Exception) { AppState.picking = false; vm.msg = "No file picker available: ${e.message}" }
        }
    }
}

class VaultVM(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val store = localVaultStore(app)
    private val crypto = VaultCryptoStorage(app, store)
    var items by mutableStateOf(store.videos); private set
    var folders by mutableStateOf(store.folders); private set
    var folderId by mutableStateOf(saved.get<String>("folder")?.takeIf { id -> store.folders.any { it.id == id } }); private set
    var msg by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false); private set
    var removeAfter by mutableStateOf(true)
    var deleteRequest by mutableStateOf<IntentSender?>(null)
    private val pending = mutableListOf<Uri>()

    private fun work(block: suspend () -> String) {
        if (busy) return
        busy = true; msg = "Working…"
        viewModelScope.launch {
            msg = try { block() } catch (e: Exception) { "Failed: ${e.message}" }
            items = store.videos; folders = store.folders; busy = false
        }
    }

    private fun nameOf(u: Uri) = runCatching {
        getApplication<Application>().contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: "file"

    fun refresh() { items = store.videos; folders = store.folders }
    fun openFolder(id: String?) { folderId = id; saved["folder"] = id; msg = null }
    fun pathOf(id: String?) = (listOf("Vault") + store.path(id).map { it.name }).joinToString(" > ")
    fun newFolder(name: String) {
        val parent = folderId
        work { withContext(Dispatchers.IO) { store.createFolder(name, parent) }; "Folder created." }
    }
    fun deleteFolder(f: VaultFolder) = work {
        withContext(Dispatchers.IO) { store.deleteFolder(f.id) }; "Folder deleted. Its contents moved to ${pathOf(f.parentFolderId)}."
    }
    fun move(v: VaultVideo, target: String?) = work {
        withContext(Dispatchers.IO) { store.move(v, target ?: VAULT_ROOT_ITEMS) }; "Moved to ${pathOf(target)}."
    }

    /** Encrypts videos moved in from Compress; each plain file is deleted only after its verified copy is saved. */
    fun encryptPlain() {
        val plain = Vault.plainFiles(getApplication())
        if (plain.isEmpty() || busy) return
        work {
            var failed = 0
            var duplicate: String? = null
            for (f in plain) {
                try {
                    withContext(Dispatchers.IO) { crypto.import(Uri.fromFile(f), VAULT_ROOT_ITEMS); f.delete() }
                    items = store.videos
                } catch (e: DuplicateVideoException) { f.delete(); duplicate = e.message }
                catch (e: Exception) { failed++ }
            }
            duplicate ?: if (failed == 0) "Encrypted ${plain.size} video(s) from Compress." else "$failed video(s) could not be encrypted and were kept."
        }
    }

    fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val remove = removeAfter
        val target = folderId ?: VAULT_ROOT_ITEMS
        work {
            val errors = mutableListOf<String>()
            var kept = 0
            var duplicates = 0
            var duplicateMsg = ""
            for (u in uris) {
                try {
                    withContext(Dispatchers.IO) { crypto.import(u, target) }
                    items = store.videos
                    if (remove) kept += withContext(Dispatchers.IO) { GalleryRemover.queue(getApplication(), listOf(u), pending) }
                } catch (e: DuplicateVideoException) { duplicates++; duplicateMsg = "\n${e.message}" }
                catch (e: Exception) { errors.add("${nameOf(u)}: ${e.message ?: "import failed"}") }
            }
            val summary = "Added ${uris.size - errors.size - duplicates} of ${uris.size}." + duplicateMsg +
                (if (kept > 0) " $kept اصل فائل(یں) حذف نہ ہو سکیں (اجازت یا جگہ دستیاب نہیں)؛ والٹ کاپی محفوظ ہے۔" else "") +
                errors.joinToString("") { "\nCould not import $it" }
            removePending(summary)
        }
    }

    private fun removePending(ok: String): String = try {
        deleteRequest = GalleryRemover.remove(getApplication(), pending); ok
    } catch (e: Exception) { pending.clear(); "$ok\nOriginals remain: ${e.message}" }

    fun onDeleteResult(ok: Boolean) {
        if (ok && Build.VERSION.SDK_INT < 30) { msg = removePending("Originals removed."); return }
        pending.clear()
        msg = if (ok) "Originals removed from gallery." else "Saved in vault. Originals were kept."
    }

    fun moveToGallery(v: VaultVideo) = work {
        withContext(Dispatchers.IO) { crypto.restore(v); store.remove(v) }; "Moved ${v.name} to Gallery."
    }
    fun delete(v: VaultVideo) = work { withContext(Dispatchers.IO) { store.remove(v) }; "Deleted." }
    fun restore(v: VaultVideo) = work { withContext(Dispatchers.IO) { crypto.restore(v) }; "Restored a copy of ${v.name}." }
    /** Warms the OS file cache with the start of the next video. */
    suspend fun preload(v: VaultVideo) = withContext(Dispatchers.IO) {
        runCatching { store.file(v).inputStream().use { it.read(ByteArray(512 * 1024)) } }
        Unit
    }
    fun open(v: VaultVideo, onReady: (File) -> Unit) = work {
        val out = withContext(Dispatchers.IO) {
            if (v.mime.startsWith("video/")) return@withContext store.file(v).also { check(it.exists()) { "File missing" } }
            val dir = File(getApplication<Application>().cacheDir, "vault_preview").apply { deleteRecursively(); mkdirs() }
            File(dir, v.id).also { f -> f.outputStream().use { crypto.decrypt(store.file(v), it) } }
        }
        onReady(out); ""
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultContent(act: FragmentActivity, vm: VaultVM, pick: (Array<String>) -> Unit) {
    val ctx = LocalContext.current
    var rev by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf<File?>(null) }
    var photo by remember { mutableStateOf<File?>(null) }
    var playlist by remember { mutableStateOf<List<VaultVideo>>(emptyList()) }
    var index by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf<VaultVideo?>(null) }
    var sheet by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<VaultFolder?>(null) }
    var moving by remember { mutableStateOf<VaultVideo?>(null) }
    val current = vm.folderId
    val path = remember(vm.folders, current) {
        generateSequence(vm.folders.find { it.id == current }) { c -> vm.folders.find { it.id == c.parentFolderId } }
            .take(vm.folders.size).toList().reversed()
    }
    val ids = vm.folders.map { it.id }.toSet()
    val subfolders = vm.folders.filter { it.parentFolderId == current }
    val here = vm.items.filter { if (current == null) it.folderId !in ids else it.folderId == current }
    val files = remember(rev, vm.items, vm.busy, current) {
        if (current == null) Vault.plainFiles(ctx).sortedByDescending { it.lastModified() } else emptyList()
    }
    val total = subfolders.size + here.size + files.size
    BackHandler(current != null) { vm.openFolder(path.lastOrNull()?.parentFolderId) }
    LaunchedEffect(Unit) { vm.refresh(); vm.encryptPlain() }
    LaunchedEffect(vm.items) { Auth.profile(act)?.let { Backup.sync(act, it.email) } }
    fun closePlayer() { playing?.let { if (it.parentFile?.name == "vault_preview") it.delete() }; playing = null }
    fun playAt(i: Int) {
        val v = playlist.getOrNull(i) ?: return
        vm.open(v) { if (playing != null) { index = i; playing = it } }
    }
    LaunchedEffect(playing, index) { if (playing != null) playlist.getOrNull(index + 1)?.let { vm.preload(it) } }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        AppState.picking = false
        vm.msg = if (it) "Permission granted. Tap Restore again." else "Storage permission denied."
    }

    DisposableEffect(Unit) {
        act.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            act.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            File(ctx.cacheDir, "vault_preview").deleteRecursively()
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("🔓 $total item(s) here", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { AppState.unlocked = false }) { Text("Lock") }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (current != null) TextButton(onClick = { vm.openFolder(path.lastOrNull()?.parentFolderId) }) { Text("← Back") }
                if (current == null) Text("Vault", fontWeight = FontWeight.Bold)
                else TextButton(onClick = { vm.openFolder(null) }) { Text("Vault") }
                path.forEach { f ->
                    Text(" > ")
                    if (f.id == current) Text(f.name, fontWeight = FontWeight.Bold)
                    else TextButton(onClick = { vm.openFolder(f.id) }) { Text(f.name) }
                }
            }
            if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            vm.msg?.takeIf { it.isNotEmpty() }?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
            if (total == 0) {
                Text(if (current == null) "Vault is empty." else "This folder is empty.")
                Button(onClick = { sheet = true }, enabled = !vm.busy) { Text("+ Add to Vault") }
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(subfolders, key = { "d_" + it.id }) { f ->
                    Card(Modifier.fillMaxWidth().clickable { vm.openFolder(f.id) }) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("📁 ${f.name}", Modifier.weight(1f), fontWeight = FontWeight.Bold, maxLines = 1)
                            TextButton(onClick = { removing = f }, enabled = !vm.busy) { Text("Delete") }
                        }
                    }
                }
                items(here, key = { "e_" + it.id }) { v ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(v.name, fontWeight = FontWeight.Bold, maxLines = 1)
                            Text(fmt(v.size), style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (v.mime.startsWith("video/")) Button(onClick = {
                                    val list = here.filter { it.mime.startsWith("video/") }
                                    vm.open(v) { playlist = list; index = list.indexOf(v); playing = it }
                                }, enabled = !vm.busy) { Text("Play") }
                                if (v.mime.startsWith("image/")) Button(onClick = { vm.open(v) { photo = it } }, enabled = !vm.busy) { Text("View") }
                                Spacer(Modifier.weight(1f))
                                Box {
                                    var menu by remember { mutableStateOf(false) }
                                    TextButton(onClick = { menu = true }, enabled = !vm.busy) { Text("⋮") }
                                    DropdownMenu(menu, { menu = false }) {
                                        DropdownMenuItem({ Text("Move to Folder") }, { menu = false; moving = v })
                                        DropdownMenuItem({ Text("Move to Gallery") }, {
                                            menu = false
                                            if (Build.VERSION.SDK_INT < 29 && ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                                AppState.beginPick(); storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                            } else vm.moveToGallery(v)
                                        })
                                        DropdownMenuItem({ Text("Delete") }, { menu = false; deleting = v })
                                    }
                                }
                            }
                        }
                    }
                }
                items(files, key = { "p_" + it.name }) { f ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            Text(f.name, fontWeight = FontWeight.Bold, maxLines = 1)
                            Text(fmt(f.length()), style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { playlist = emptyList(); playing = f }) { Text("Play") }
                                OutlinedButton(onClick = {
                                    if (Vault.saveToGallery(ctx, f) != null) { f.delete(); rev++; vm.msg = "Restored to Gallery." } else vm.msg = "Restore needs Android 10+."
                                }) { Text("Restore") }
                                TextButton(onClick = { f.delete(); rev++ }) { Text("Delete") }
                            }
                        }
                    }
                }
            }
        }
        FloatingActionButton(
            onClick = { if (vm.busy) vm.msg = "Please wait for the current task." else sheet = true },
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
        ) { Text("+", style = MaterialTheme.typography.headlineMedium) }
    }

    if (sheet) ModalBottomSheet(onDismissRequest = { sheet = false }) {
        Column(Modifier.fillMaxWidth().padding(16.dp).navigationBarsPadding()) {
            TextButton(onClick = { sheet = false; naming = true }, modifier = Modifier.fillMaxWidth()) { Text("New Folder") }
            listOf("Add Photo" to "image/*", "Add Video" to "video/*", "Add File / Document" to "*/*").forEach { (label, type) ->
                TextButton(onClick = { sheet = false; pick(arrayOf(type)) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(vm.removeAfter, { vm.removeAfter = it })
                Text("Remove originals from gallery after saving")
            }
        }
    }
    if (naming) {
        var name by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { naming = false }, title = { Text("New folder") },
            text = { OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true) },
            confirmButton = { TextButton({ naming = false; vm.newFolder(name) }, enabled = name.isNotBlank() && !vm.busy) { Text("Create") } },
            dismissButton = { TextButton({ naming = false }) { Text("Cancel") } })
    }
    removing?.let { f ->
        AlertDialog(onDismissRequest = { removing = null }, title = { Text("Delete folder ${f.name}?") },
            text = { Text("Its subfolders and items move to ${vm.pathOf(f.parentFolderId)}. Nothing inside is deleted.") },
            confirmButton = { TextButton({ removing = null; vm.deleteFolder(f) }, enabled = !vm.busy) { Text("Delete folder") } },
            dismissButton = { TextButton({ removing = null }) { Text("Cancel") } })
    }
    moving?.let { v ->
        val from = v.folderId.takeIf { it in ids }
        val targets = (listOf<String?>(null) + vm.folders.map { it.id }).filter { it != from }
        AlertDialog(onDismissRequest = { moving = null }, title = { Text("Move to Folder") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (targets.isEmpty()) Text("No folders yet. Tap + and choose New Folder.")
                    targets.forEach { id -> TextButton({ moving = null; vm.move(v, id) }) { Text(vm.pathOf(id)) } }
                }
            },
            confirmButton = { TextButton({ moving = null }) { Text("Cancel") } })
    }
    deleting?.let { v ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Delete ${v.name}?") },
            text = { Text("This permanently deletes the vault copy.") },
            confirmButton = { TextButton({ deleting = null; vm.delete(v) }) { Text("Delete") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } })
    }
    photo?.let { f ->
        Dialog(onDismissRequest = { photo = null; f.delete() }) {
            Column {
                AsyncImage(model = f, contentDescription = null, modifier = Modifier.fillMaxWidth().height(420.dp))
                Button(onClick = { photo = null; f.delete() }, modifier = Modifier.fillMaxWidth()) { Text("Close") }
            }
        }
    }
    playing?.let { f ->
        Dialog(onDismissRequest = { closePlayer() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    VideoPlayer(Uri.fromFile(f), false, Modifier.fillMaxWidth().weight(1f), autoPlay = true) { playAt(index + 1) }
                    if (vm.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (playlist.size > 1) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { playAt(index - 1) }, enabled = !vm.busy && index > 0, modifier = Modifier.weight(1f)) { Text("⏮ Previous") }
                        Button(onClick = { playAt(index + 1) }, enabled = !vm.busy && index < playlist.lastIndex, modifier = Modifier.weight(1f)) { Text("Next ⏭") }
                    }
                    Button(onClick = { closePlayer() }, modifier = Modifier.fillMaxWidth().padding(12.dp)) { Text("Close") }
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
            Text("Open the side menu and sign in to use Cloud backup.")
        }
        return
    }
    var rev by remember { mutableIntStateOf(0) }
    var cloud by remember { mutableStateOf<List<CloudFile>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }
    var upName by remember { mutableStateOf<String?>(null) }
    var upPct by remember { mutableIntStateOf(0) }

    val uid = Auth.accountUid(ctx, profile.email)
    val online = Cloud.userId(ctx, profile.email) != null

    fun refresh() {
        scope.launch {
            if (!online) {
                cloud = withContext(Dispatchers.IO) { LocalLibrary.files(ctx, uid).map { CloudFile(it.name, it.length()) } }
                status = null
                return@launch
            }
            if (!Auth.online(ctx)) { status = "Offline — cloud unavailable. Local files are safe."; return@launch }
            try { cloud = Cloud.list(ctx); status = null } catch (e: Exception) { status = e.message ?: "Could not load cloud library" }
        }
    }
    LaunchedEffect(profile) { refresh() }
    val local = remember(rev) {
        (Vault.compressedDir(ctx).listFiles().orEmpty().toList() + Vault.plainFiles(ctx) + LocalLibrary.files(ctx, uid))
            .filter { it.isFile }.distinctBy { it.name }.sortedByDescending { it.lastModified() }
    }
    val cloudNames = cloud.map { it.name }.toSet()

    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("On this phone", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { refresh() }) { Text("Refresh") }
            }
            status?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            BackupPanel(profile.email)
            if (!online) Text(
                if (!Cloud.configured(ctx)) "صرف اسی فون میں محفوظ (بیک اپ نہیں)۔ آن لائن سنک Firebase کلیدیں لگانے پر چلے گا۔"
                else "صرف اسی فون میں محفوظ (بیک اپ نہیں)۔ آن لائن اپ لوڈ کے لیے Google یا Email سے دوبارہ سائن اِن کریں۔",
                style = MaterialTheme.typography.bodySmall)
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
                        if (online) {
                            Text("☁ Backed up")
                            OutlinedButton(onClick = { f.delete(); rev++ }) { Text("Remove Local Copy") }
                        } else Text("📱 Saved on this phone (not online)")
                    } else {
                        Button(enabled = upName == null, onClick = {
                            scope.launch {
                                upName = f.name; upPct = 0
                                try {
                                    if (online) Cloud.upload(ctx, f) { upPct = it }
                                    else withContext(Dispatchers.IO) { LocalLibrary.add(ctx, uid, f) }
                                    status = null; rev++; refresh()
                                }
                                catch (e: Exception) { status = "Upload failed: ${e.message}" }
                                upName = null
                            }
                        }) { Text("Upload to Cloud") }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)); Text(if (online) "Cloud library (${cloud.size})" else "Cloud library — on this phone (${cloud.size})", style = MaterialTheme.typography.titleMedium) }
        items(cloud, key = { "c_" + it.name }) { c ->
            ListItem(headlineContent = { Text(c.name, maxLines = 1) }, supportingContent = { Text(fmt(c.size)) })
        }
    }
}
