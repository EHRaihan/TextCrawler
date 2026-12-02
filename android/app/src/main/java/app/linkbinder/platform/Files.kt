package app.linkbinder.platform

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.OutputStream

/** Saves outputs to Downloads/LinkBinder (no storage permission needed on Android 10+), and opens/shares them. */
object Files {
    fun mimeOf(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "pdf" -> "application/pdf"
        "epub" -> "application/epub+zip"
        "md" -> "text/markdown"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    fun create(context: Context, name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LinkBinder")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create the file in Downloads")
    }

    fun createPdf(context: Context, name: String): Uri = create(context, name)

    fun write(context: Context, uri: Uri, block: (OutputStream) -> Unit) {
        val resolver = context.contentResolver
        try {
            resolver.openOutputStream(uri)?.use(block) ?: throw IllegalStateException("Could not open the file for writing")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)   // never leave a half-written file behind
            throw e
        }
    }

    fun exists(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
            ?.use { it.count > 0 } ?: false
    } catch (e: Exception) {
        false
    }

    /** Size in bytes, or -1. */
    fun size(context: Context, uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L
    } catch (e: Exception) {
        -1L
    }

    /** Display name of a picked file, or null. */
    fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    fun delete(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.delete(uri, null, null) > 0
    } catch (e: Exception) {
        false
    }

    private fun typeOf(context: Context, uri: Uri) = context.contentResolver.getType(uri) ?: "application/pdf"

    /** Returns an error message, or null on success. */
    fun open(context: Context, uri: Uri): String? = try {
        context.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, typeOf(context, uri))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        null
    } catch (e: ActivityNotFoundException) {
        when (typeOf(context, uri)) {
            "application/pdf" -> "No PDF viewer found. Install one (for example Google Drive), or use Share."
            "application/epub+zip" -> "No e-book reader found. Install one (for example ReadEra or Librera), or use Share."
            else -> "No app found to open it. Use Share instead."
        }
    }

    fun share(context: Context, uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = typeOf(context, uri)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun humanSize(bytes: Long): String = when {
        bytes < 0 -> ""
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }
}
