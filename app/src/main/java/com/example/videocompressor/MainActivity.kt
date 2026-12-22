package com.example.videocompressor

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnSelectVideo: Button
    private lateinit var btnCancel: Button
    private lateinit var startAppAd: StartAppAd

    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            startService(CompressionService.ADD, ArrayList(uris.map { it.toString() }))
        }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it[Manifest.permission.WRITE_EXTERNAL_STORAGE] == false) {
            tvStatus.text = "Storage permission is needed to save videos"
        } else {
            picker.launch(arrayOf("video/*"))
        }
    }

    private var savedSeen = 0
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        progressBar = findViewById(R.id.progressBar)
        btnSelectVideo = findViewById(R.id.btnSelectVideo)
        btnCancel = findViewById(R.id.btnCancel)

        StartAppSDK.init(this, "YOUR_STARTIO_APP_ID", false)
        startAppAd = StartAppAd(this)
        startAppAd.loadAd()

        btnSelectVideo.setOnClickListener {
            val needed = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
            if (Build.VERSION.SDK_INT < 29) needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
            if (needed.isEmpty()) picker.launch(arrayOf("video/*")) else permissions.launch(needed.toTypedArray())
        }
        btnCancel.setOnClickListener { startService(CompressionService.CANCEL) }
    }

    override fun onStart() {
        super.onStart()
        val prefs = CompressionService.prefs(this)
        savedSeen = prefs.getInt("saved", 0)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        if (CompressionService.queue(this).isNotEmpty()) startService("resume")
        render()
    }

    override fun onStop() {
        CompressionService.prefs(this).unregisterOnSharedPreferenceChangeListener(listener)
        super.onStop()
    }

    private fun startService(action: String, uris: ArrayList<String>? = null) {
        val intent = Intent(this, CompressionService::class.java).setAction(action)
        uris?.let { intent.putStringArrayListExtra(CompressionService.URIS, it) }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun render() {
        val prefs = CompressionService.prefs(this)
        val busy = CompressionService.queue(this).isNotEmpty()
        tvStatus.text = prefs.getString("status", "Select a video to compress")
        progressBar.progress = prefs.getInt("progress", 0)
        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
        val saved = prefs.getInt("saved", 0)
        if (saved > savedSeen) {
            savedSeen = saved
            if (!busy) showStartIoAd()
        }
    }

    private fun showStartIoAd() {
        startAppAd.showAd(object : AdDisplayListener {
            override fun adHidden(ad: Ad) { startAppAd.loadAd() }
            override fun adDisplayed(ad: Ad) {}
            override fun adClicked(ad: Ad) {}
            override fun adNotDisplayed(ad: Ad) {
                Toast.makeText(this@MainActivity, "Video saved to gallery", Toast.LENGTH_SHORT).show()
            }
        })
    }
}
