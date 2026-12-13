// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * The logs' archives (LogShare) to the app they are shared with: the files of cache/logs,
 * read-only, to an app the share's intent grants the one it names. Not exported.
 */
class LogProvider : ContentProvider() {
    @Throws(FileNotFoundException::class)
    private fun file(uri: Uri): File {
        val name = uri.lastPathSegment
        if (name == null || name.contains("/") || name.startsWith(".")) throw FileNotFoundException(uri.toString())
        val ctx = context ?: throw FileNotFoundException("No context")
        val f = File(dir(ctx), name)
        if (!f.isFile) throw FileNotFoundException(uri.toString())
        return f
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "application/zip"

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read-only: $uri")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        args: Array<String>?,
        order: String?
    ): Cursor? {
        val f = try {
            file(uri)
        } catch (_: FileNotFoundException) {
            return null
        }
        val proj = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val columns = ArrayList<String>()
        val values = ArrayList<Any>()
        for (col in proj) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> { columns.add(col); values.add(f.name) }
                OpenableColumns.SIZE -> { columns.add(col); values.add(f.length()) }
            }
        }
        return MatrixCursor(columns.toTypedArray(), 1).apply { addRow(values.toTypedArray()) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = throw UnsupportedOperationException()

    companion object {
        @JvmStatic
        fun authority(c: Context): String = "${c.packageName}.logs"

        @JvmStatic
        fun dir(c: Context): File = File(c.cacheDir, "logs")

        @JvmStatic
        fun uri(c: Context, f: File): Uri =
            Uri.Builder().scheme("content").authority(authority(c)).appendPath(f.name).build()
    }
}
