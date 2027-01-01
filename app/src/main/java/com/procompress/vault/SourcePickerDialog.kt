package com.procompress.vault

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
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
    val openDialog: () -> Unit,
) {
    fun launch(input: String) = openDialog()
    fun launch(input: Array<String>) = openDialog()
}

@Composable
fun rememberVideoSourceLauncher(
    onResult: (List<Uri>) -> Unit,
): VideoSourceState {
    var show by remember { mutableStateOf(false) }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia()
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
                            galleryLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                            )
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

    return remember {
        VideoSourceState(openDialog = { show = true })
    }
}
