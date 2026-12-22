package com.procompress.vault.vault

import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore

object GalleryRemover {
    /** Maps a system-picker URI to its gallery entry; null if it cannot be identified safely. */
    fun mediaUri(uri: Uri): Uri? {
        if (uri.authority != "com.android.providers.media.documents") return null
        val parts = DocumentsContract.getDocumentId(uri).split(":")
        val id = parts.getOrNull(1)?.toLongOrNull() ?: return null
        val base = when (parts[0]) {
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else -> return null
        }
        return ContentUris.withAppendedId(base, id)
    }

    /** Returns a system dialog to launch, or null when finished. Handled URIs are removed from [pending]. */
    fun remove(context: Context, pending: MutableList<Uri>): IntentSender? {
        if (pending.isEmpty()) return null
        if (Build.VERSION.SDK_INT >= 30) {
            return MediaStore.createDeleteRequest(context.contentResolver, pending.toList()).intentSender
        }
        while (pending.isNotEmpty()) {
            try {
                context.contentResolver.delete(pending.first(), null, null)
                pending.removeAt(0)
            } catch (e: SecurityException) {
                if (Build.VERSION.SDK_INT == 29 && e is RecoverableSecurityException) {
                    return e.userAction.actionIntent.intentSender
                }
                throw e
            }
        }
        return null
    }
}
