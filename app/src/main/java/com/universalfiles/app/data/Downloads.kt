package com.universalfiles.app.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.io.OutputStream

object Downloads {
    val dir: File get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    fun stamp(key: String): String =
        if (key.startsWith("/")) File(key).let { "${it.lastModified()}:${it.length()}" } else ""

    /** Writes into Download. Pass [previous] to overwrite an earlier copy. Returns its path or uri. */
    fun save(ctx: Context, name: String, previous: String?, write: (OutputStream) -> Unit): String {
        if (Storage.hasAccess(ctx)) {
            dir.mkdirs()
            val f = if (previous != null && previous.startsWith("/")) File(previous) else FileOps.uniqueName(dir, name)
            f.outputStream().buffered().use(write)
            MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), null, null)
            return f.absolutePath
        }
        if (Build.VERSION.SDK_INT < 29) throw IOException("Allow file access first")
        val cr = ctx.contentResolver
        if (previous != null && previous.startsWith("content:")) {
            try {
                val out = cr.openOutputStream(Uri.parse(previous), "wt")
                if (out != null) {
                    out.use(write)
                    return previous
                }
            } catch (_: Exception) {
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(
                MediaStore.MediaColumns.MIME_TYPE,
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase())
                    ?: "application/octet-stream"
            )
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Can't create the file in Download")
        (cr.openOutputStream(uri) ?: throw IOException("Can't write to Download")).use(write)
        return uri.toString()
    }
}
