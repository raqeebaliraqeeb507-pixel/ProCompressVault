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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun VideoSourceDialog(
    show: Boolean,
    onDismiss: () -> Unit,
    onOpenGallery: () -> Unit,
    onFilesPicked: (List<Uri>) -> Unit,
) {
    val fileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        AppState.picking = false
        if (uris.isNotEmpty()) onFilesPicked(uris)
    }

    if (!show) return

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ویڈیو کہاں سے چننی ہے؟") },
        text = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onDismiss()
                        onOpenGallery()
                    },
                ) {
                    Text("Gallery")
                }
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onDismiss()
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
            TextButton(onClick = onDismiss) { Text("بند کریں") }
        },
    )
}
