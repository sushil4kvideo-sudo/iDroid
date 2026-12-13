// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

/**
 * A deliberately narrow content provider used only to hand a downloaded update APK
 * to Android's package installer.
 */
class UpdateApkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = APK_MIME

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?
    ): Cursor? {
        val file = try {
            resolve(uri)
        } catch (_: IOException) {
            return null
        }
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columns, 1)
        val row = arrayOfNulls<Any>(columns.size)
        for (i in columns.indices) {
            if (OpenableColumns.DISPLAY_NAME == columns[i]) row[i] = file.name
            else if (OpenableColumns.SIZE == columns[i]) row[i] = file.length()
        }
        cursor.addRow(row)
        return cursor
    }

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Update APK is read-only")
        return try {
            ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
    }

    @Throws(IOException::class)
    private fun resolve(uri: Uri?): File {
        if (uri == null || uri.pathSegments.size != 2 || uri.pathSegments[0] != "apk") {
            throw FileNotFoundException("Invalid update APK URI")
        }
        val name = uri.lastPathSegment
        if (name.isNullOrEmpty() || name.contains("/") || name.contains("\\") ||
            !name.lowercase(Locale.ROOT).endsWith(".apk")
        ) {
            throw FileNotFoundException("Invalid update APK name")
        }
        val c = context ?: throw FileNotFoundException("Provider is not attached")
        val base = c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(c.filesDir, "downloads")
        val root = File(base, "updates").canonicalFile
        val file = File(root, name).canonicalFile
        if (root != file.parentFile || !file.isFile) {
            throw FileNotFoundException("Update APK does not exist")
        }
        return file
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException("Read-only provider")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    companion object {
        private const val APK_MIME = "application/vnd.android.package-archive"
    }
}
