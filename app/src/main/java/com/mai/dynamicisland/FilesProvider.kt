package com.mai.dynamicisland

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/** Shares finished audio/video files with other apps (WhatsApp, gallery…). */
class FilesProvider : ContentProvider() {
    companion object {
        fun dir(ctx: Context) = File(ctx.cacheDir, "out").apply { mkdirs() }
        fun updatesDir(ctx: Context) = File(ctx.cacheDir, "updates").apply { mkdirs() }
        fun uri(ctx: Context, f: File): Uri = Uri.parse("content://${ctx.packageName}.files/${Uri.encode(f.name)}")
        fun mime(name: String) = when (name.substringAfterLast('.').lowercase()) {
            "mp4" -> "video/mp4"; "wav" -> "audio/wav"; "m4a" -> "audio/mp4"; "mp3" -> "audio/mpeg"; "ogg" -> "audio/ogg"; "aac" -> "audio/aac"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }
    private fun file(uri: Uri): File {
        val name = uri.lastPathSegment ?: throw SecurityException()
        if (name != File(name).name) throw SecurityException()
        val ctx = context!!
        val roots = listOf(dir(ctx).canonicalPath, updatesDir(ctx).canonicalPath)
        val candidates = roots.map { File(it, name) }
        val f = candidates.firstOrNull { it.exists() } ?: candidates.first()
        if (f.parentFile?.canonicalPath !in roots) throw SecurityException()
        return f
    }
    override fun onCreate() = true
    override fun getType(uri: Uri) = mime(uri.lastPathSegment ?: "")
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = file(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        c.addRow(cols.map { when (it) { OpenableColumns.DISPLAY_NAME -> f.name; OpenableColumns.SIZE -> f.length(); else -> null } }.toTypedArray())
        return c
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
