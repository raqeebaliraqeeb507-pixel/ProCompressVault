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

    /**
     * Deletes what it can directly and queues gallery items in [pending] for [remove].
     * Returns how many originals could not be deleted or identified.
     */
    fun queue(context: Context, uris: List<Uri>, pending: MutableList<Uri>): Int = uris.count { u ->
        if (u.scheme == "file") return@count !java.io.File(u.path!!).delete()
        val direct = runCatching {
            DocumentsContract.isDocumentUri(context, u) && DocumentsContract.deleteDocument(context.contentResolver, u)
        }.getOrDefault(false)
        if (direct) return@count false
        val media = runCatching {
            mediaUri(u)
                ?: u.takeIf { it.authority == MediaStore.AUTHORITY && it.pathSegments.firstOrNull() != "picker" }
                ?: if (Build.VERSION.SDK_INT >= 29) MediaStore.getMediaUri(context, u) else null
        }.getOrNull()
        if (media != null) pending.add(media)
        media == null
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
