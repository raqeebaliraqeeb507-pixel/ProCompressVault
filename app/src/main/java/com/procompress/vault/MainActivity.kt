package com.procompress.vault
import com.startapp.sdk.adsbase.StartAppSDK
import androidx.compose.runtime.saveable.rememberSaveable

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

object AppState { var unlocked by mutableStateOf(false) }

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StartAppSDK.init(this, \"211152866\", false)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Root(this) }
            }
        }
    }
    override fun onStop() { super.onStop(); AppState.unlocked = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Root(act: MainActivity) {
    val vm: CompressVM = viewModel()
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    var screen by rememberSaveable { mutableStateOf("compress") }
    var profile by remember { mutableStateOf(Auth.profile(act)) }
    var authMsg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun go(s: String) {
        screen = s
        if (s != "vault") AppState.unlocked = false
        scope.launch { drawer.close() }
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet {
                AccountHeader(profile, busy, authMsg, !Auth.online(act),
                    onIn = {
                        scope.launch {
                            busy = true
                            Auth.signIn(act)
                                .onSuccess { profile = it; authMsg = null }
                                .onFailure { authMsg = it.message ?: "Sign-in failed" }
                            busy = false
                        }
                    },
                    onOut = { scope.launch { Auth.signOut(act); profile = null } })
                HorizontalDivider()
                NavigationDrawerItem(label = { Text("🎬  Compress") }, selected = screen == "compress", onClick = { go("compress") })
                NavigationDrawerItem(label = { Text("🔒  Locked Vault") }, selected = screen == "vault", onClick = { go("vault") })
                NavigationDrawerItem(label = { Text("☁  Cloud") }, selected = screen == "cloud", onClick = { go("cloud") })
            }
        }
    ) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(when (screen) { "vault" -> "Locked Vault"; "cloud" -> "Cloud"; else -> "ProCompress Vault" }) },
                navigationIcon = { IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Default.Menu, "Menu") } }
            )
        }) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                when (screen) {
                    "vault" -> VaultScreen(act)
                    "cloud" -> CloudScreen(profile)
                    else -> CompressScreen(vm, act)
                }
            }
        }
    }
}

@Composable
fun AccountHeader(p: Profile?, busy: Boolean, msg: String?, offline: Boolean, onIn: () -> Unit, onOut: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (p != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (p.avatar != null) {
                    AsyncImage(model = p.avatar, contentDescription = null, modifier = Modifier.size(56.dp).clip(CircleShape))
                } else {
                    Box(Modifier.size(56.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                        Text(p.name.take(1).uppercase(), color = MaterialTheme.colorScheme.onPrimary)
                    }
                }
                Column {
                    Text(p.name, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(p.email, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
            TextButton(onClick = onOut) { Text("Sign out") }
        } else {
            Text("ProCompress Vault", style = MaterialTheme.typography.titleLarge)
            Button(onClick = onIn, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "Signing in…" else "Sign in with Gmail")
            }
        }
        if (offline) Text("Offline — sign-in and cloud paused", style = MaterialTheme.typography.bodySmall)
        msg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}
