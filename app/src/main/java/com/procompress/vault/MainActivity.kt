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
import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import com.google.android.gms.auth.api.identity.Identity
import kotlinx.coroutines.tasks.await

object AppState {
    var unlocked by mutableStateOf(false)
    var appUnlocked by mutableStateOf(true)
    var everUnlocked by mutableStateOf(false) // false until the first unlock of this process
    var picking = false // true while a system picker or dialog we opened is on top
    var pickStarted = 0L
    fun beginPick() { picking = true; pickStarted = android.os.SystemClock.elapsedRealtime() }
}

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        VaultExport.cleanShares(this)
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
        if (AppState.picking && android.os.SystemClock.elapsedRealtime() - AppState.pickStarted > 120_000) { AppState.unlocked = false; AppState.appUnlocked = true }
    }
    override fun onResume() { super.onResume(); window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE) }
    override fun onStop() { super.onStop(); if (!AppState.picking && !isChangingConfigurations) { AppState.unlocked = false; AppState.appUnlocked = true } }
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
    var autoAsked by rememberSaveable { mutableStateOf(false) }

    fun go(s: String) {
        screen = s
        if (s != "vault") AppState.unlocked = false
        scope.launch { drawer.close() }
    }

    fun accept(p: Profile) {
        if (p.email != profile?.email) {
            Backup.prefs(act).edit().remove("setup_" + Backup.hash(p.email)).apply()
            Backup.status = ""
            AppState.unlocked = false
        }
        profile = p; authMsg = null
    }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val email = r.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
        if (email != null) accept(Auth.saveDeviceAccount(act, email)) else authMsg = "اکاؤنٹ منتخب نہیں کیا گیا۔"
    }

    fun openAccountList() {
        try {
            chooser.launch(android.accounts.AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"), null, null, null, null))
        } catch (e: Exception) { authMsg = "اکاؤنٹ کی فہرست نہیں کھل سکی۔" }
    }

    val signIn: () -> Unit = {
        if (!Auth.online(act)) authMsg = "انٹرنیٹ دستیاب نہیں۔"
        else if (!Auth.googleConfigured(act)) openAccountList()
        else scope.launch {
            busy = true
            Auth.signIn(act)
                .onSuccess { accept(it) }
                .onFailure { authMsg = it.message; if (it.message != "گوگل سائن ان منسوخ ہو گیا۔") openAccountList() }
            busy = false
        }
    }

    var lockType by remember { mutableStateOf(AppLock.type(act)) }
    fun opened() { lockType = AppLock.type(act); AppState.appUnlocked = true; AppState.everUnlocked = true }

    // After Forgot Password: choose a new lock (or none) before anything else.
    if (remember(AppLock.changes) { AppLock.resetPending(act) }) {
        LockSetup(onExit = { AppLock.disable(act); opened() }, onDone = { opened() })
        return
    }
    // A fresh start with a lock: nothing inside the app is composed until it is opened.
    if (!AppState.everUnlocked && remember(AppLock.changes) { AppLock.isLocked(act) }) {
        LockCheck(act) { opened(); if (screen == "vault") AppState.unlocked = true }
        return
    }

    val account = profile
    if (account == null) {
        LaunchedEffect(Unit) { if (!autoAsked) { autoAsked = true; signIn() } }
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("ProCompress Vault", style = MaterialTheme.typography.titleLarge)
            Button(onClick = signIn, enabled = !busy) { Text("Gmail اکاؤنٹ منتخب کریں") }
            authMsg?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        return
    }

    val hash = Backup.hash(account.email)
    var granted by remember(hash) {
        mutableStateOf(Backup.prefs(act).getBoolean("drive_$hash", false) ||
            (!Auth.online(act) && Backup.prefs(act).getBoolean("setup_$hash", false)))
    }
    if (!granted) {
        DriveGate(act, account, busy, authMsg, onOther = signIn) {
            Backup.prefs(act).edit().putBoolean("drive_$hash", true).apply(); granted = true
        }
        return
    }
    LaunchedEffect(account.email) {
        if (!Backup.prefs(act).getBoolean("setup_$hash", false) && Backup.restoreAll(act, account.email))
            Backup.prefs(act).edit().putBoolean("setup_$hash", true).apply()
        Backup.sync(act, account.email)
    }

    var changingLock by remember { mutableStateOf(false) }
    if (lockType == null) {
        LockSetup(onExit = { AppLock.disable(act); opened() }, onDone = { opened() })
        return
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet {
                NavigationDrawerItem(label = { Text("🎬  Compress") }, selected = screen == "compress", onClick = { go("compress") })
                NavigationDrawerItem(label = { Text("🔒  Locked Vault") }, selected = screen == "vault", onClick = { go("vault") })
                NavigationDrawerItem(label = { Text("🔑  App Lock") }, selected = false, onClick = { changingLock = true; scope.launch { drawer.close() } })
            }
        }
    ) {
        Scaffold(topBar = {
            TopAppBar(
                title = { Text(if (screen == "vault") "Locked Vault" else "ProCompress Vault") },
                navigationIcon = { IconButton(onClick = { scope.launch { drawer.open() } }) { Icon(Icons.Default.Menu, "Menu") } },
                actions = {
                    ProfileMenu(account, busy, authMsg, onSwitch = signIn, onOut = {
                        scope.launch {
                            autoAsked = true
                            Auth.signOut(act)
                            AppState.unlocked = false; Backup.status = ""; authMsg = null; profile = null
                        }
                    })
                }
            )
        }) { pad ->
            Box(Modifier.padding(pad).fillMaxSize()) {
                if (screen == "vault") VaultScreen(act) else CompressScreen(vm, act)
            }
        }
    }

    if (changingLock) LockDialog(onBack = { changingLock = false }) {
        LockSetup(onExit = { changingLock = false },
            onDone = { changingLock = false; opened() })
    }
    // Drawn as its own window so it also covers players, while launchers underneath stay alive.
    if (remember(AppLock.changes) { AppLock.isLocked(act) } && !AppState.appUnlocked) LockDialog(onBack = { act.moveTaskToBack(true) }) {
        LockCheck(act) { AppState.appUnlocked = true; if (screen == "vault") AppState.unlocked = true }
    }
}

@Composable
private fun LockDialog(onBack: () -> Unit, content: @Composable () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onBack,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize()) { content() }
    }
}

@Composable
fun DriveGate(act: MainActivity, p: Profile, switching: Boolean, authMsg: String?, onOther: () -> Unit, onGranted: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember(p.email) { mutableStateOf<String?>(null) }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        busy = false
        val ok = r.resultCode == Activity.RESULT_OK && runCatching {
            Identity.getAuthorizationClient(act).getAuthorizationResultFromIntent(r.data!!).accessToken != null
        }.getOrDefault(false)
        if (ok) onGranted() else error = "Drive کی اجازت نہیں ملی۔"
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Avatar(p, 72.dp)
        Text(p.name, fontWeight = FontWeight.Bold)
        Text(p.email)
        Button(enabled = !busy && !switching, onClick = {
            busy = true; error = null
            scope.launch {
                try {
                    val res = Identity.getAuthorizationClient(act).authorize(Backup.request(p.email)).await()
                    val intent = res.pendingIntent
                    if (res.hasResolution() && intent != null) consent.launch(IntentSenderRequest.Builder(intent.intentSender).build())
                    else { busy = false; onGranted() }
                } catch (e: Exception) { busy = false; error = "Drive سیٹ اپ ناکام: ${e.message}" }
            }
        }) { Text("Continue") }
        TextButton(onClick = onOther, enabled = !busy && !switching) { Text("دوسرا اکاؤنٹ") }
        (error ?: authMsg)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
fun Avatar(p: Profile, size: Dp) {
    val colors = listOf(Color(0xFF1565C0), Color(0xFF2E7D32), Color(0xFF6A1B9A), Color(0xFFC62828), Color(0xFFAD5700))
    Box(Modifier.size(size).clip(CircleShape).background(colors[Math.floorMod(p.email.hashCode(), colors.size)]),
        contentAlignment = Alignment.Center) {
        Text(p.name.ifBlank { p.email }.trim().take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold)
        p.avatar?.let {
            AsyncImage(model = it, contentDescription = "Profile", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
    }
}

@Composable
fun ProfileMenu(p: Profile, busy: Boolean, msg: String?, onSwitch: () -> Unit, onOut: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Avatar(p, 32.dp) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(p.name, fontWeight = FontWeight.Bold)
                Text(p.email, style = MaterialTheme.typography.bodySmall)
                msg?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text("Switch Account") }, enabled = !busy, onClick = { open = false; onSwitch() })
            DropdownMenuItem(text = { Text("Sign Out") }, enabled = !busy, onClick = { open = false; onOut() })
        }
    }
}
