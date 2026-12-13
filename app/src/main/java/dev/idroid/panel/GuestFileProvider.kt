// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.util.Locale

/**
 * Read-only ContentProvider exposing user photos, videos, downloads, and documents inside
 * the guest root to Android's offline share sheet without requiring storage permissions.
 */
class GuestFileProvider : ContentProvider() {
    @Throws(FileNotFoundException::class)
    private fun resolveFile(uri: Uri): File {
        val c = context ?: throw FileNotFoundException("No context")
        val segs = uri.pathSegments
        if (segs == null || segs.size < 2) throw FileNotFoundException(uri.toString())
        val d = try {
            Device.valueOf(segs[0])
        } catch (_: IllegalArgumentException) {
            throw FileNotFoundException("Unknown device")
        }
        val base = guestUserBase(c, d)
        var cur = base
        for (i in 1 until segs.size) {
            val s = segs[i]
            if (s.isEmpty() || s == "." || s == ".." || s.contains("/") || s.contains("\\")) {
                throw FileNotFoundException("Invalid segment")
            }
            cur = File(cur, s)
        }
        try {
            if (Files.isSymbolicLink(cur.toPath())) throw FileNotFoundException("Symlink refused")
            val baseCanon = base.canonicalPath
            val targetCanon = cur.canonicalPath
            if (!targetCanon.startsWith(baseCanon + File.separator) || !cur.isFile) {
                throw FileNotFoundException(uri.toString())
            }
            return cur
        } catch (_: IOException) {
            throw FileNotFoundException(uri.toString())
        }
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = try {
        mimeTypeForName(resolveFile(uri).name)
    } catch (_: FileNotFoundException) {
        "application/octet-stream"
    }

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only access: $uri")
        return ParcelFileDescriptor.open(resolveFile(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        args: Array<String>?,
        order: String?
    ): Cursor? {
        val f = try {
            resolveFile(uri)
        } catch (_: FileNotFoundException) {
            return null
        }
        val proj = projection ?: arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE
        )
        val cols = ArrayList<String>()
        val vals = ArrayList<Any>()
        for (col in proj) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> {
                    cols.add(col); vals.add(f.name)
                }
                OpenableColumns.SIZE -> {
                    cols.add(col); vals.add(f.length())
                }
                MediaStore.MediaColumns.MIME_TYPE -> {
                    cols.add(col); vals.add(mimeTypeForName(f.name))
                }
            }
        }
        return MatrixCursor(cols.toTypedArray(), 1).apply { addRow(vals.toTypedArray()) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = throw UnsupportedOperationException()

    companion object {
        @JvmStatic
        fun authority(c: Context): String = "${c.packageName}.files"

        @JvmStatic
        @Throws(IOException::class)
        fun uriFor(c: Context, device: Device, guestFile: File, guestUserBase: File): Uri {
            val baseCanon = guestUserBase.canonicalPath
            val fileCanon = guestFile.canonicalPath
            if (!fileCanon.startsWith(baseCanon + File.separator)) {
                throw SecurityException("Outside guest user directory")
            }
            val rel = fileCanon.substring(baseCanon.length + 1)
            val b = Uri.Builder().scheme("content").authority(authority(c)).appendPath(device.name)
            for (seg in rel.split("/")) {
                if (seg.isNotEmpty()) b.appendPath(seg)
            }
            return b.build()
        }

        @JvmStatic
        fun guestUserBase(c: Context, d: Device): File {
            val root = File(d.home(c), "root")
            return if (d == Device.MAC) File(root, "Users/darwin") else File(root, "private/var/mobile")
        }

        @JvmStatic
        fun mimeTypeForName(name: String?): String {
            if (name == null) return "application/octet-stream"
            val dot = name.lastIndexOf('.')
            val ext = if (dot >= 0 && dot + 1 < name.length) name.substring(dot + 1).lowercase(Locale.ROOT) else ""
            if (ext.isEmpty()) return "application/octet-stream"
            return when (ext) {
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "dng" -> "image/x-adobe-dng"
                "mov" -> "video/quicktime"
                "mp4", "m4v" -> "video/mp4"
                "3gp" -> "video/3gpp"
                "m4a" -> "audio/mp4"
                "mp3" -> "audio/mpeg"
                "wav" -> "audio/wav"
                "pdf" -> "application/pdf"
                "txt", "log", "md" -> "text/plain"
                "json" -> "application/json"
                "zip" -> "application/zip"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }
        }
    }
}
