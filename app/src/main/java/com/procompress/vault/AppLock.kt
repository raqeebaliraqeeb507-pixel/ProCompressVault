package com.procompress.vault

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Lock type is "pin", "pattern" or "none"; null means the user has not chosen yet. */
object AppLock {
    /** Bumped on every change so that Compose screens re-read the lock state. */
    var changes by mutableIntStateOf(0); private set
    const val MAX_FAILS = 10
    fun fails(c: Context) = p(c).getInt("fail_count", 0)
    fun clearFails(c: Context) { p(c).edit().putInt("fail_count", 0).commit() }
    fun resetPending(c: Context) = p(c).getBoolean("reset_pending", false)
    fun isLocked(c: Context) = type(c).let { it == "pin" || it == "pattern" }

    /** Forgets only the PIN/pattern. Vault files and encryption keys are not touched. */
    fun reset(c: Context) {
        p(c).edit().remove("lock_type").remove("lock_salt").remove("lock_hash").remove("hash").remove("salt")
            .putInt("fail_count", 0).putBoolean("reset_pending", true).commit()
        changes++
    }

    private fun p(c: Context) = c.getSharedPreferences("vault", Context.MODE_PRIVATE)

    // "hash" is the vault PIN saved by earlier versions; it stays valid.
    fun type(c: Context): String? = p(c).getString("lock_type", null) ?: if (p(c).contains("hash")) "pin" else null

    private fun derive(secret: String, salt: ByteArray): String = Base64.encodeToString(
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(secret.toCharArray(), salt, 60_000, 256)).encoded, Base64.NO_WRAP)

    fun set(c: Context, type: String, secret: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        p(c).edit().putString("lock_type", type)
            .putString("lock_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("lock_hash", derive(secret, salt))
            .remove("hash").remove("salt").remove("reset_pending").putInt("fail_count", 0).commit()
        changes++
    }

    fun disable(c: Context) {
        p(c).edit().putString("lock_type", "none")
            .remove("lock_salt").remove("lock_hash").remove("hash").remove("salt")
            .remove("reset_pending").putInt("fail_count", 0).commit()
        changes++
    }

    fun check(c: Context, secret: String): Boolean {
        val hash = p(c).getString("lock_hash", null)
        val ok = if (hash == null) Vault.check(c, secret) else {
            val salt = Base64.decode(p(c).getString("lock_salt", "") ?: "", Base64.NO_WRAP)
            MessageDigest.isEqual(hash.toByteArray(), derive(secret, salt).toByteArray())
        }
        p(c).edit().putInt("fail_count", if (ok) 0 else fails(c) + 1).commit()
        return ok
    }
}

@Composable
fun PatternPad(title: String, error: String?, onPattern: (String) -> Unit) {
    val dots = remember { mutableStateListOf<Int>() }
    var finger by remember { mutableStateOf<Offset?>(null) }
    val done by rememberUpdatedState(onPattern)
    val on = MaterialTheme.colorScheme.primary
    val off = MaterialTheme.colorScheme.outline
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text(error ?: " ", color = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(16.dp))
        Canvas(Modifier.size(288.dp).pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                dots.clear()
                fun hit(at: Offset) {
                    val cell = size.width / 3f
                    for (i in 0..8) {
                        val centre = Offset((i % 3 + 0.5f) * cell, (i / 3 + 0.5f) * cell)
                        if ((at - centre).getDistance() < cell * 0.3f && i !in dots) dots.add(i)
                    }
                }
                hit(down.position)
                var released = false
                while (!released) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                    if (change == null || !change.pressed) released = true
                    else { change.consume(); finger = change.position; hit(change.position) }
                }
                finger = null
                val secret = dots.joinToString("")
                dots.clear()
                if (secret.isNotEmpty()) done(secret)
            }
        }) {
            val cell = size.width / 3f
            fun centre(i: Int) = Offset((i % 3 + 0.5f) * cell, (i / 3 + 0.5f) * cell)
            for (i in 1 until dots.size) drawLine(on, centre(dots[i - 1]), centre(dots[i]), strokeWidth = 8f)
            finger?.let { f -> dots.lastOrNull()?.let { drawLine(on, centre(it), f, strokeWidth = 8f) } }
            for (i in 0..8) drawCircle(if (i in dots) on else off, radius = if (i in dots) cell * 0.13f else cell * 0.08f, center = centre(i))
        }
    }
}

/** Asks for the saved PIN or pattern; Forgot Password appears only after 10 wrong attempts. */
@Composable
fun LockCheck(act: FragmentActivity, onOk: () -> Unit) {
    var error by remember { mutableStateOf<String?>(null) }
    var fails by remember { mutableIntStateOf(AppLock.fails(act)) }
    val confirm = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        AppState.picking = false
        if (it.resultCode == Activity.RESULT_OK) AppLock.reset(act)
    }
    fun unlocked() { AppLock.clearFails(act); onOk() }
    val bio: (() -> Unit)? = if (Vault.canBio(act)) ({ Vault.promptBio(act) { unlocked() } }) else null
    LaunchedEffect(Unit) { bio?.invoke() }
    fun submit(secret: String) {
        if (AppLock.check(act, secret)) onOk()
        else { fails = AppLock.fails(act); error = "غلط، دوبارہ کوشش کریں" }
    }
    fun forgot() {
        val keyguard = act.getSystemService(KeyguardManager::class.java)
        @Suppress("DEPRECATION")
        val intent = if (keyguard.isDeviceSecure)
            keyguard.createConfirmDeviceCredentialIntent("Forgot Password", "موبائل کا پن، پیٹرن یا پاس ورڈ درج کریں") else null
        if (intent == null) error = "موبائل پر کوئی اسکرین لاک نہیں۔ پہلے فون کی Settings میں لاک لگائیں۔"
        else { AppState.beginPick(); confirm.launch(intent) }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (AppLock.type(act) == "pattern") Column(horizontalAlignment = Alignment.CenterHorizontally) {
                PatternPad("Pattern بنائیں", error) {
                    if (it.length < 4) error = "کم از کم 4 نقطے جوڑیں" else submit(it)
                }
                bio?.let { TextButton(onClick = it) { Text("👆 Fingerprint") } }
            } else PinPad("Enter PIN", error, bio) { submit(it) }
        }
        if (fails >= AppLock.MAX_FAILS) TextButton(onClick = { forgot() }) { Text("Forgot Password") }
    }
}

@Composable
fun LockSetup(onExit: () -> Unit, onDone: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var mode by remember { mutableStateOf<String?>(null) }
    var first by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun submit(secret: String) {
        val type = mode ?: return
        val before = first
        when {
            type == "pattern" && secret.length < 4 -> error = "کم از کم 4 نقطے جوڑیں"
            before == null -> { first = secret; error = null }
            before == secret -> { AppLock.set(context, type, secret); onDone() }
            else -> { first = null; error = "دونوں مختلف ہیں، دوبارہ کریں" }
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally) {
        when (mode) {
            null -> {
                Text("ایپ لاک سیٹ کریں", style = MaterialTheme.typography.titleLarge)
                Button(onClick = { mode = "pin" }, modifier = Modifier.fillMaxWidth()) { Text("🔢 PIN لاک سیٹ کریں") }
                Button(onClick = { mode = "pattern" }, modifier = Modifier.fillMaxWidth()) { Text("⠿ Pattern لاک سیٹ کریں") }
                OutlinedButton(onClick = onExit, modifier = Modifier.fillMaxWidth()) { Text("Exit") }
            }
            else -> {
                Box(Modifier.weight(1f)) {
                    if (mode == "pin") PinPad(if (first == null) "Create a 4-digit PIN" else "Confirm your PIN", error, null) { submit(it) }
                    else PatternPad(if (first == null) "نیا Pattern بنائیں" else "Pattern دوبارہ بنائیں", error) { submit(it) }
                }
                TextButton(onClick = { mode = null; first = null; error = null }) { Text("← Back") }
            }
        }
    }
}
