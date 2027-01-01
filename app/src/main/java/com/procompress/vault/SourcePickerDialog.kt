package com.procompress.vault

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class VideoSourceState(
    private val launchGallery: () -> Unit,
    private val launchFiles: () -> Unit,
    val openDialog: () -> Unit,
) {
    fun launch(input: String) {
        openDialog()
    }
    fun launch(input: Array<String>) {
        openDialog()
    }
    internal fun pickGallery() {
        AppState.picking = true
        launchGallery()
    }
    internal fun pickFiles() {
        AppState.picking = true
        launchFiles()
    }
}

@Composable
fun rememberVideoSourceLauncher(
    onResult: (List<Uri>) -> Unit,
): VideoSourceState {
    var show by remember { mutableStateOf(false) }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        AppState.picking = false
        onResult(uris)
    }

    val fileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        AppState.picking = false
        onResult(uris)
    }

    if (show) {
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("ویڈیو کہاں سے چننی ہے؟") },
            text = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Button(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            show = false
                            AppState.picking = true
                            galleryLauncher.launch("video/*")
                        },
                    ) {
                        Text("Gallery")
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            show = false
                            AppState.picking = true
                            fileLauncher.launch(arrayOf("video/*"))
                        },
                    ) {
                        Text("File")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { show = false }) { Text("بند کریں") }
            },
        )
    }

    return remember(galleryLauncher, fileLauncher) {
        VideoSourceState(
            launchGallery = { galleryLauncher.launch("video/*") },
            launchFiles = { fileLauncher.launch(arrayOf("video/*")) },
            openDialog = { show = true },
        )
    }
}
