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

object AppState {
    var unlocked by mutableStateOf(false)
    var picking = false // true while a system picker or dialog we opened is on top
    var pickStarted = 0L
    fun beginPick() { picking = true; pickStarted = android.os.SystemClock.elapsedRealtime() }
}

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StartAppSDK.init(this, "211152866", false)
        com.startapp.sdk.adsbase.StartAppAd.showAd(this)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Root(this) }
            }
        }
    }
    override fun onStart() {
        super.onStart()
        if (AppState.picking && android.os.SystemClock.elapsedRealtime() - AppState.pickStarted > 120_000) AppState.unlocked = false
    }
    override fun onStop() { super.onStop(); if (!AppState.picking) AppState.unlocked = false }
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
    var emailForm by remember { mutableStateOf(false) }

    fun go(s: String) {
        screen = s
        if (s != "vault") AppState.unlocked = false
        scope.launch { drawer.close() }
    }

    val chooser = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        val email = r.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
        if (email != null) { profile = Auth.saveDeviceAccount(act, email); authMsg = null }
        else authMsg = "اکاؤنٹ منتخب نہیں کیا گیا۔"
    }

    fun openAccountList() {
        try {
            chooser.launch(android.accounts.AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"), null, null, null, null))
        } catch (e: Exception) { authMsg = "اکاؤنٹ کی فہرست نہیں کھل سکی۔" }
    }

    if (emailForm) EmailDialog(act, onDone = { profile = it; authMsg = null; emailForm = false }, onClose = { emailForm = false })

    val signIn: () -> Unit = {
        if (!Auth.online(act)) authMsg = "انٹرنیٹ دستیاب نہیں۔ کنکشن آن کر کے دوبارہ کوشش کریں۔"
        else if (!Auth.googleConfigured(act)) openAccountList()
        else scope.launch {
            busy = true
            Auth.signIn(act)
                .onSuccess { profile = it; authMsg = null }
                .onFailure { authMsg = it.message; openAccountList() }
            busy = false
        }
    }

    // Mandatory sign-in: nothing else is composed until there is a saved account.
    val account = profile
    if (account == null) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            AccountHeader(null, busy, authMsg, !Auth.online(act), onIn = signIn, onOut = {}, onEmail = {})
        }
        return
    }
    val setupKey = "setup_" + Backup.hash(account.email)
    var setupDone by remember { mutableStateOf(Backup.prefs(act).getBoolean(setupKey, false)) }
    if (!setupDone) {
        RestoreGate(account.email) { Backup.prefs(act).edit().putBoolean(setupKey, true).apply(); setupDone = true }
        return
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet {
                AccountHeader(profile, busy, authMsg, !Auth.online(act),
                    onIn = signIn,
                    onOut = { scope.launch { Auth.signOut(act); profile = null; authMsg = null } },
                    onEmail = { authMsg = null; emailForm = true })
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
                    "cloud" -> CloudHub(account)
                    else -> CompressScreen(vm, act)
                }
            }
        }
    }
}

@Composable
fun AccountHeader(p: Profile?, busy: Boolean, msg: String?, offline: Boolean, onIn: () -> Unit, onOut: () -> Unit, onEmail: () -> Unit) {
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
            p.idToken?.let { token ->
                Text("ID token", style = MaterialTheme.typography.labelMedium)
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(token, style = MaterialTheme.typography.bodySmall, maxLines = 3,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
        } else {
            Text("ProCompress Vault", style = MaterialTheme.typography.titleLarge)
            Button(onClick = onIn, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "Signing in…" else "Sign up with Gmail")
            }
        }
        if (offline) Text("Offline — Google sign-in and cloud paused", style = MaterialTheme.typography.bodySmall)
        msg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
fun EmailDialog(act: MainActivity, onDone: (Profile) -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val cloud = Cloud.configured(act)
    var email by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var create by remember { mutableStateOf(true) }
    var local by remember { mutableStateOf(!cloud) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        title = { Text(if (create) "Create account" else "Sign in") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true)
                OutlinedTextField(pass, { pass = it }, label = { Text("Password (6+ characters)") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                if (cloud) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(local, { local = it }); Text("Offline account on this phone")
                }
                if (local) Text("Stored only on this phone. No cloud backup. Don't reuse your Gmail password.",
                    style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = { create = !create; error = null }, enabled = !busy) {
                    Text(if (create) "I already have an account" else "Create a new account")
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true; error = null
                scope.launch {
                    Auth.emailAuth(act, email, pass, create, local)
                        .onSuccess(onDone)
                        .onFailure { error = it.message }
                    busy = false
                }
            }) { Text(if (busy) "Please wait…" else if (create) "Sign up" else "Sign in") }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !busy) { Text("Cancel") } })
}
