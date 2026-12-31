package com.procompress.vault.ui.vault

import android.view.GestureDetector
import android.view.MotionEvent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.procompress.vault.Backup
import com.procompress.vault.VaultSync
import com.procompress.vault.ui.common.ForegroundPlaybackGuard
import com.procompress.vault.vault.Pcv
import com.procompress.vault.vault.VaultVideo
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupControls(onRestore: () -> Unit) {
    val context = LocalContext.current
    var wifi by remember { mutableStateOf(VaultSync.wifiOnly(context)) }
    fun choose(value: Boolean) { if (wifi != value) { wifi = value; VaultSync.setWifiOnly(context, value) } }
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(wifi, { choose(true) }, { Text("صرف Wi-Fi") })
            FilterChip(!wifi, { choose(false) }, { Text("موبائل ڈیٹا + Wi-Fi") })
        }
        OutlinedButton(onRestore, enabled = !Backup.restoring) { Text("Restore Vault") }
    }
}

@Composable
fun SyncBadge(v: VaultVideo) {
    val context = LocalContext.current
    val state = remember(v, VaultSync.revision, VaultSync.syncingKey) { VaultSync.state(context, v) }
    Text("☁ ${state.name}", style = MaterialTheme.typography.labelSmall)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultPlayer(file: File, hasPrevious: Boolean, hasNext: Boolean, onPrevious: () -> Unit, onNext: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val prefs = remember { context.getSharedPreferences("vault_player", 0) }
    var repeat by remember { mutableStateOf(prefs.getBoolean("repeat", false)) }
    var hold by remember { mutableStateOf(prefs.getFloat("hold", 2f)) }
    var boosting by remember { mutableStateOf(false) }
    val holdSpeed by rememberUpdatedState(hold)
    val canNext by rememberUpdatedState(hasNext)
    val next by rememberUpdatedState(onNext)
    val player = remember(file) {
        ExoPlayer.Builder(context).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(10_000).build().apply {
            val item = MediaItem.fromUri(android.net.Uri.fromFile(file))
            if (file.extension == "pcv") setMediaSource(ProgressiveMediaSource.Factory(Pcv.source(context)).createMediaSource(item))
            else setMediaItem(item)
            prepare(); playWhenReady = true
        }
    }
    val current by rememberUpdatedState(player)
    LaunchedEffect(player, repeat) { player.repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF }
    DisposableEffect(player, owner) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && !repeat && canNext) next()
            }
        }
        val guard = ForegroundPlaybackGuard.of(player)
        player.addListener(listener); owner.lifecycle.addObserver(guard)
        onDispose { owner.lifecycle.removeObserver(guard); player.removeListener(listener); player.release() }
    }
    Column(Modifier.fillMaxSize()) {
        if (boosting) Text("▶▶ ${hold.toInt()}x", Modifier.padding(8.dp))
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).also { view ->
                    var held = false
                    val detector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
                        override fun onDown(e: MotionEvent) = true
                        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { view.performClick(); return true }
                        override fun onDoubleTap(e: MotionEvent): Boolean {
                            if (e.x < view.width / 2) current.seekBack() else current.seekForward()
                            return true
                        }
                        override fun onLongPress(e: MotionEvent) { held = true; boosting = true; current.setPlaybackSpeed(holdSpeed) }
                    })
                    view.setOnTouchListener { _, event ->
                        detector.onTouchEvent(event)
                        val up = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
                        if (up && held) { held = false; boosting = false; current.setPlaybackSpeed(1f) }
                        true
                    }
                }
            },
            update = { it.player = player },
            modifier = Modifier.fillMaxWidth().weight(1f))
        Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(2f, 3f).forEach { s ->
                FilterChip(hold == s, { hold = s; prefs.edit().putFloat("hold", s).apply() }, { Text("${s.toInt()}x") })
            }
            FilterChip(true, { repeat = !repeat; prefs.edit().putBoolean("repeat", repeat).apply() },
                { Text(if (repeat) "🔂 یہی دہرائیں" else "⏭ اگلی خودکار") })
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onPrevious, Modifier.weight(1f), enabled = hasPrevious) { Text("⏮") }
            OutlinedButton(onNext, Modifier.weight(1f), enabled = hasNext) { Text("⏭") }
            Button(onClose, Modifier.weight(1f)) { Text("Close") }
        }
    }
}
