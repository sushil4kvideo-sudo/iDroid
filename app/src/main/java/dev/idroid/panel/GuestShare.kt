// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Locale

/**
 * Direct offline bridge for photos, videos, and files between Android and iOS/iPadOS/macOS
 * without requiring internet or broad storage permissions.
 */
object GuestShare {
    private const val TAG = "iDroid"
    private const val MAX_SCAN_DEPTH = 6
    private const val MAX_ITEMS = 600
    private const val ANDROID_FOLDER_NAME = "From Android"
    private const val MEDIA_INBOX_REL = "Media/iDroidMediaInbox"
    private const val PREFS = "guest_share_prefs"
    private const val KEY_TREE_URIS = "linked_photo_trees"
    private const val KEY_SYNCED_MEDIA = "synced_media_keys"
    private const val MAX_TREE_DEPTH = 4
    private const val MAX_SYNC_PER_RUN = 150
    private val SYNC_LOCK = Any()

    enum class Category { ALL, MEDIA, FILES }

    class Item(
        @JvmField val file: File,
        @JvmField val sourceLabel: String,
        @JvmField val mime: String,
        @JvmField val shareUri: Uri
    ) {
        @JvmField val name: String = file.name
        @JvmField val size: Long = file.length()
        @JvmField val modified: Long = file.lastModified()
        @JvmField val isImage: Boolean = mime.startsWith("image/")
        @JvmField val isVideo: Boolean = mime.startsWith("video/")
        @JvmField val isMedia: Boolean = isImage || isVideo
    }

    class SendResult(
        @JvmField val totalSaved: Int,
        @JvmField val mediaQueued: Int
    )

    @JvmStatic
    fun extractUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val uris = LinkedHashSet<Uri>()
        intent.data?.let { uris.add(it) }
        val action = intent.action
        if (Intent.ACTION_SEND == action) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { uris.add(it) }
        } else if (Intent.ACTION_SEND_MULTIPLE == action) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.forEach {
                uris.add(it)
            }
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        }
        return ArrayList(uris)
    }

    @JvmStatic
    fun listGuestItems(c: Context, device: Device): List<Item> {
        val userBase = GuestFileProvider.guestUserBase(c, device)
        if (!userBase.isDirectory) return emptyList()
        val baseCanon = try {
            userBase.canonicalPath
        } catch (_: IOException) {
            return emptyList()
        }
        val items = ArrayList<Item>()
        val seenPaths = HashSet<String>()

        if (device == Device.MAC) {
            scanRoot(c, device, userBase, baseCanon, File(userBase, "Pictures"), "Pictures", items, seenPaths)
            scanRoot(c, device, userBase, baseCanon, File(userBase, "Downloads"), "Downloads", items, seenPaths)
            scanRoot(c, device, userBase, baseCanon, File(userBase, "Documents"), "Documents", items, seenPaths)
            scanRoot(c, device, userBase, baseCanon, File(userBase, "Desktop"), "Desktop", items, seenPaths)
        } else {
            scanRoot(c, device, userBase, baseCanon, File(userBase, "Media/DCIM"), "Photos", items, seenPaths)
            scanRoot(c, device, userBase, baseCanon, File(userBase, "Media/Downloads"), "Downloads", items, seenPaths)
            scanRoot(c, device, userBase, baseCanon, File(userBase, "Media/iDroidShared"), "Shared", items, seenPaths)

            File(userBase, "Containers/Shared/AppGroup").listFiles()?.forEach { g ->
                val fp = File(g, "File Provider Storage")
                if (fp.isDirectory) scanRoot(c, device, userBase, baseCanon, fp, "Files app", items, seenPaths)
            }
            File(userBase, "Containers/Data/Application").listFiles()?.forEach { app ->
                val docs = File(app, "Documents")
                if (docs.isDirectory) scanRoot(c, device, userBase, baseCanon, docs, "App Files", items, seenPaths)
            }
        }
        items.sortWith { a, b -> b.modified.compareTo(a.modified) }
        return items
    }

    private fun scanRoot(
        c: Context,
        device: Device,
        userBase: File,
        baseCanon: String,
        dir: File,
        label: String,
        out: MutableList<Item>,
        seenPaths: MutableSet<String>
    ) {
        if (!dir.isDirectory || out.size >= MAX_ITEMS) return
        walk(c, device, userBase, baseCanon, dir, label, 0, out, seenPaths)
    }

    private fun walk(
        c: Context,
        device: Device,
        userBase: File,
        baseCanon: String,
        dir: File,
        label: String,
        depth: Int,
        out: MutableList<Item>,
        seenPaths: MutableSet<String>
    ) {
        if (depth > MAX_SCAN_DEPTH || out.size >= MAX_ITEMS) return
        if (Files.isSymbolicLink(dir.toPath())) return
        try {
            if (!dir.canonicalPath.startsWith(baseCanon)) return
        } catch (_: IOException) {
            return
        }
        val children = dir.listFiles() ?: return
        for (f in children) {
            if (out.size >= MAX_ITEMS) return
            val name = f.name
            if (name.startsWith(".") || Files.isSymbolicLink(f.toPath())) continue
            if (f.isDirectory) {
                if ("Inbox" == name && depth == 0) continue
                walk(c, device, userBase, baseCanon, f, label, depth + 1, out, seenPaths)
            } else if (f.isFile && f.length() > 0 && !isIgnoredSystemFile(name)) {
                try {
                    val canon = f.canonicalPath
                    if (!canon.startsWith(baseCanon + File.separator) || !seenPaths.add(canon)) continue
                    val mime = GuestFileProvider.mimeTypeForName(name)
                    val uri = GuestFileProvider.uriFor(c, device, f, userBase)
                    out.add(Item(f, label, mime, uri))
                } catch (_: IOException) {
                } catch (_: SecurityException) {
                }
            }
        }
    }

    @JvmStatic
    fun isIgnoredSystemFile(name: String): Boolean {
        val low = name.lowercase(Locale.ROOT)
        return low.startsWith(".") || low.endsWith(".part") || low.endsWith(".tmp") || low.endsWith(".lock") ||
            low.endsWith(".plist") || low.endsWith(".sqlite") || low.endsWith(".sqlite-shm") ||
            low.endsWith(".sqlite-wal") || low.endsWith(".db") || low.endsWith(".aae") ||
            low.endsWith(".thm") || low.endsWith(".bplist") || "thumbs.db" == low
    }

    @JvmStatic
    fun loadThumbnail(item: Item?, targetPx: Int): Bitmap? {
        if (item == null || !item.isMedia) return null
        try {
            if (item.isImage) {
                if (Build.VERSION.SDK_INT >= 28) {
                    val src = ImageDecoder.createSource(item.file)
                    return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                        val w = info.size.width
                        val h = info.size.height
                        val max = maxOf(w, h)
                        if (max > targetPx && targetPx > 0) {
                            val ratio = targetPx.toFloat() / max
                            decoder.setTargetSize(
                                maxOf(1, kotlin.math.round(w * ratio).toInt()),
                                maxOf(1, kotlin.math.round(h * ratio).toInt())
                            )
                        }
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(item.file.path, opts)
                val max = maxOf(opts.outWidth, opts.outHeight)
                var sample = 1
                while (max / sample > targetPx * 2 && sample < 32) sample *= 2
                opts.inJustDecodeBounds = false
                opts.inSampleSize = sample
                return BitmapFactory.decodeFile(item.file.path, opts)
            } else if (item.isVideo) {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(item.file.path)
                    if (Build.VERSION.SDK_INT >= 27) {
                        mmr.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetPx, targetPx)
                            ?.let { return it }
                    }
                    return mmr.getFrameAtTime(-1L)
                } finally {
                    try {
                        mmr.release()
                    } catch (_: IOException) {
                    }
                }
            }
        } catch (e: RuntimeException) {
            Log.d(TAG, "Thumbnail decode skipped for ${item.name}: ${e.message}")
        } catch (e: IOException) {
            Log.d(TAG, "Thumbnail decode skipped for ${item.name}: ${e.message}")
        }
        return null
    }

    @JvmStatic
    @Throws(IOException::class)
    fun saveToAndroidMediaStore(c: Context, item: Item): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        val collection: Uri
        val relPath: String
        when {
            item.isImage -> {
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                relPath = "${Environment.DIRECTORY_PICTURES}/iDroid"
            }
            item.isVideo -> {
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                relPath = "${Environment.DIRECTORY_MOVIES}/iDroid"
            }
            else -> {
                collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                relPath = "${Environment.DIRECTORY_DOWNLOADS}/iDroid"
            }
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val dest = c.contentResolver.insert(collection, values)
            ?: throw IOException("Cannot create entry in Android storage")
        try {
            FileInputStream(item.file).use { input ->
                val out = c.contentResolver.openOutputStream(dest, "w")
                    ?: throw IOException("Cannot open Android destination")
                out.use { copyStream(input, it) }
            }
        } catch (e: IOException) {
            try { c.contentResolver.delete(dest, null, null) } catch (_: RuntimeException) {}
            throw e
        } catch (e: RuntimeException) {
            try { c.contentResolver.delete(dest, null, null) } catch (_: RuntimeException) {}
            throw e
        }
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        c.contentResolver.update(dest, done, null, null)
        return dest
    }

    @JvmStatic
    @Throws(IOException::class)
    fun saveToUri(c: Context, item: Item, dst: Uri) {
        FileInputStream(item.file).use { input ->
            val out = c.contentResolver.openOutputStream(dst, "w") ?: throw IOException("Cannot open destination")
            out.use { copyStream(input, it) }
        }
    }

    @JvmStatic
    fun shareOffline(a: Activity, items: List<Item>?) {
        if (items.isNullOrEmpty()) return
        val send: Intent
        if (items.size == 1) {
            val item = items[0]
            send = Intent(Intent.ACTION_SEND)
                .setType(item.mime)
                .putExtra(Intent.EXTRA_STREAM, item.shareUri)
                .putExtra(Intent.EXTRA_SUBJECT, item.name)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = ClipData.newRawUri(item.name, item.shareUri) }
        } else {
            var allImages = true
            var allVideos = true
            val uris = ArrayList<Uri>(items.size)
            var clip: ClipData? = null
            for (it in items) {
                allImages = allImages && it.isImage
                allVideos = allVideos && it.isVideo
                uris.add(it.shareUri)
                if (clip == null) clip = ClipData.newRawUri(it.name, it.shareUri)
                else clip.addItem(ClipData.Item(it.shareUri))
            }
            val type = when {
                allImages -> "image/*"
                allVideos -> "video/*"
                else -> "*/*"
            }
            send = Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType(type)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = clip }
        }
        val chooser = Intent.createChooser(send, a.getString(R.string.share_offline_send))
        chooser.putExtra(
            Intent.EXTRA_EXCLUDE_COMPONENTS,
            arrayOf(
                ComponentName(a, ShareToGuestActivity::class.java),
                ComponentName(a, InstallActivity::class.java)
            )
        )
        a.startActivity(chooser)
    }

    @JvmStatic
    @Throws(IOException::class)
    fun sendToGuest(c: Context, device: Device, uris: List<Uri>?): SendResult {
        if (uris.isNullOrEmpty()) return SendResult(0, 0)
        if (!device.ios() && device != Device.MAC) {
            throw IOException(c.getString(R.string.share_no_target_os))
        }
        val userBase = GuestFileProvider.guestUserBase(c, device)
        if (!userBase.isDirectory && !userBase.mkdirs()) {
            throw IOException("Target OS storage is not prepared yet")
        }
        if (device == Device.MAC) {
            var saved = 0
            val downloads = File(userBase, "Downloads").apply { mkdirs() }
            val pictures = File(userBase, "Pictures/$ANDROID_FOLDER_NAME").apply { mkdirs() }
            for (u in uris) {
                val rawName = resolveDisplayName(c, u)
                val mime = resolveMimeType(c, u, rawName)
                val media = mime.startsWith("image/") || mime.startsWith("video/")
                val dir = if (media) pictures else downloads
                writeAtomicFromUri(c, u, uniqueTarget(dir, sanitizeFileName(rawName, mime)))
                saved++
            }
            return SendResult(saved, 0)
        }

        val downloadsDir = File(userBase, "Media/Downloads").apply { mkdirs() }
        val filesAppDir = findFilesAppTarget(userBase)?.apply { mkdirs() }
        val mediaInboxDir = File(userBase, MEDIA_INBOX_REL).apply { mkdirs() }

        var saved = 0
        var mediaQueued = 0
        for (u in uris) {
            val rawName = resolveDisplayName(c, u)
            val mime = resolveMimeType(c, u, rawName)
            val cleanName = sanitizeFileName(rawName, mime)
            val primaryDst = uniqueTarget(downloadsDir, cleanName)
            writeAtomicFromUri(c, u, primaryDst)
            saved++
            if (filesAppDir != null) {
                linkOrCopy(primaryDst, uniqueTarget(filesAppDir, cleanName))
            }
            if (mime.startsWith("image/") || mime.startsWith("video/")) {
                linkOrCopy(primaryDst, uniqueTarget(mediaInboxDir, cleanName))
                mediaQueued++
            }
        }
        if (mediaQueued > 0) {
            val wakeFifo = File(InstallJobs(device.home(c)).inbox, ".wake")
            Installer.signalWake(wakeFifo, 'M'.code.toByte())
        }
        return SendResult(saved, mediaQueued)
    }

    private fun findFilesAppTarget(userBase: File): File? {
        val groups = File(userBase, "Containers/Shared/AppGroup").listFiles() ?: return null
        var best: File? = null
        for (g in groups) {
            val fp = File(g, "File Provider Storage")
            if (fp.isDirectory && (File(fp, "Downloads").isDirectory || best == null)) best = fp
        }
        return best?.let { File(it, ANDROID_FOLDER_NAME) }
    }

    @Throws(IOException::class)
    private fun writeAtomicFromUri(c: Context, src: Uri, dst: File) {
        val part = File(dst.parentFile, ".${dst.name}.part")
        try {
            val input = c.contentResolver.openInputStream(src) ?: throw IOException("Cannot read $src")
            input.use {
                FileOutputStream(part).use { out ->
                    copyStream(it, out)
                    out.fd.sync()
                }
            }
            part.setReadable(true, false)
            if (!part.renameTo(dst)) throw IOException("Cannot save ${dst.name}")
        } catch (e: IOException) {
            part.delete()
            throw e
        } catch (e: RuntimeException) {
            part.delete()
            throw e
        }
    }

    @Throws(IOException::class)
    private fun linkOrCopy(src: File, dst: File) {
        try {
            Os.link(src.path, dst.path)
            return
        } catch (_: ErrnoException) {
        }
        val part = File(dst.parentFile, ".${dst.name}.part")
        try {
            FileInputStream(src).use { input ->
                FileOutputStream(part).use { out ->
                    copyStream(input, out)
                    out.fd.sync()
                }
            }
        } catch (e: IOException) {
            part.delete()
            throw e
        }
        part.setReadable(true, false)
        if (!part.renameTo(dst)) {
            part.delete()
            throw IOException("Cannot publish ${dst.name}")
        }
    }

    @JvmStatic
    fun resolveDisplayName(c: Context, u: Uri): String {
        if ("file" == u.scheme) {
            val last = u.lastPathSegment
            if (!last.isNullOrEmpty()) return last
        }
        try {
            c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
                if (cur.moveToFirst() && !cur.isNull(0)) {
                    val n = cur.getString(0)
                    if (!n.isNullOrBlank()) return n
                }
            }
        } catch (_: RuntimeException) {
        }
        val last = u.lastPathSegment
        return if (!last.isNullOrEmpty()) last else "file_${System.currentTimeMillis()}"
    }

    @JvmStatic
    fun resolveMimeType(c: Context, u: Uri, name: String): String {
        val m = c.contentResolver.getType(u)
        return if (!m.isNullOrEmpty() && "application/octet-stream" != m) m
        else GuestFileProvider.mimeTypeForName(name)
    }

    @JvmStatic
    fun sanitizeFileName(raw: String?, mime: String?): String {
        var s = (raw ?: "").replace('/', '_').replace('\\', '_').replace('\u0000', '_').trim()
        while (s.startsWith(".")) s = s.substring(1)
        if (s.isEmpty() || "." == s || ".." == s) s = "shared_${System.currentTimeMillis()}"
        if (!s.contains(".") && mime != null) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            if (!ext.isNullOrEmpty()) s = "$s.$ext"
        }
        if (s.length > 140) {
            val dot = s.lastIndexOf('.')
            val ext = if (dot > 0 && s.length - dot <= 12) s.substring(dot) else ""
            s = s.substring(0, maxOf(1, 140 - ext.length)) + ext
        }
        return s
    }

    @JvmStatic
    fun uniqueTarget(dir: File, name: String): File {
        val f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1 until 10000) {
            val cand = File(dir, "$base ($i)$ext")
            if (!cand.exists()) return cand
        }
        return File(dir, "${base}_${System.currentTimeMillis()}$ext")
    }

    @Throws(IOException::class)
    private fun copyStream(input: InputStream, out: OutputStream) {
        val buf = ByteArray(256 shl 10)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        out.flush()
    }

    @JvmStatic
    fun connectPhotosFolderIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        if (Build.VERSION.SDK_INT >= 26) {
            putExtra(
                DocumentsContract.EXTRA_INITIAL_URI,
                Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADCIM")
            )
        }
    }

    @JvmStatic
    fun addLinkedFolder(c: Context, treeUri: Uri?): Boolean {
        if (treeUri == null) return false
        try {
            c.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot persist folder permission for $treeUri", e)
        }
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = HashSet(prefs.getStringSet(KEY_TREE_URIS, emptySet()) ?: emptySet())
        set.add(treeUri.toString())
        prefs.edit().putStringSet(KEY_TREE_URIS, set).apply()
        return true
    }

    @JvmStatic
    fun linkedFolders(c: Context): List<Uri> {
        val raw = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_TREE_URIS, emptySet()) ?: emptySet()
        return raw.mapNotNull { if (it.isNullOrEmpty()) null else Uri.parse(it) }
    }

    @JvmStatic
    fun clearLinkedFolders(c: Context) {
        for (u in linkedFolders(c)) {
            try {
                c.contentResolver.releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
            }
        }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TREE_URIS)
            .remove(KEY_SYNCED_MEDIA)
            .apply()
    }

    @JvmStatic
    fun folderLabel(treeUri: Uri?): String {
        val raw = treeUri?.lastPathSegment
        if (raw.isNullOrEmpty()) return "Storage"
        val colon = raw.indexOf(':')
        val sub = if (colon >= 0 && colon + 1 < raw.length) raw.substring(colon + 1) else raw
        return if (sub.isEmpty()) "Storage" else sub
    }

    @JvmStatic
    fun isSupportedGalleryMedia(name: String, mime: String?): Boolean {
        val resolved = if (!mime.isNullOrEmpty() && "application/octet-stream" != mime) mime
        else GuestFileProvider.mimeTypeForName(name)
        return resolved.startsWith("image/") || resolved.startsWith("video/")
    }

    @JvmStatic
    fun isHiddenOrCacheDir(name: String?): Boolean =
        name.isNullOrEmpty() || name.startsWith(".") || "Android".equals(name, ignoreCase = true) ||
            "Thumbnails".equals(name, ignoreCase = true)

    @JvmStatic
    fun mediaSyncKey(authority: String?, docId: String?, size: Long, modified: Long): String =
        "${authority ?: ""}|${docId ?: ""}|$size|$modified"

    @JvmStatic
    fun syncLinkedFoldersAsync(c: Context, device: Device) {
        val app = c.applicationContext
        if (linkedFolders(app).isEmpty()) return
        Thread({
            try {
                syncLinkedFolders(app, device)
            } catch (e: IOException) {
                Log.w(TAG, "Folder media sync failed", e)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Folder media sync failed", e)
            }
        }, "guest-photo-sync").start()
    }

    @JvmStatic
    @Throws(IOException::class)
    fun syncLinkedFolders(c: Context, device: Device): SendResult {
        if (!device.ios() && device != Device.MAC) return SendResult(0, 0)
        val roots = linkedFolders(c)
        if (roots.isEmpty()) return SendResult(0, 0)
        synchronized(SYNC_LOCK) {
            val userBase = GuestFileProvider.guestUserBase(c, device)
            if (!userBase.isDirectory && !userBase.mkdirs()) return SendResult(0, 0)

            val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var synced = HashSet(prefs.getStringSet(KEY_SYNCED_MEDIA, emptySet()) ?: emptySet())

            val downloadsDir = if (device == Device.MAC) File(userBase, "Pictures/$ANDROID_FOLDER_NAME")
            else File(userBase, "Media/Downloads")
            val filesAppDir = if (device == Device.MAC) null else findFilesAppTarget(userBase)
            val mediaInboxDir = if (device == Device.MAC) null else File(userBase, MEDIA_INBOX_REL)
            downloadsDir.mkdirs()
            filesAppDir?.mkdirs()
            mediaInboxDir?.mkdirs()

            val counts = intArrayOf(0, 0)
            for (treeUri in roots) {
                if (counts[0] >= MAX_SYNC_PER_RUN) break
                val rootDocId = try {
                    DocumentsContract.getTreeDocumentId(treeUri)
                } catch (_: IllegalArgumentException) {
                    continue
                }
                syncTreeDir(c, treeUri, rootDocId, 0, synced, downloadsDir, filesAppDir, mediaInboxDir, counts)
            }

            if (synced.size > 5000) {
                val trimmed = HashSet<String>()
                var keep = 0
                for (s in synced) {
                    trimmed.add(s)
                    if (++keep >= 4000) break
                }
                synced = trimmed
            }
            prefs.edit().putStringSet(KEY_SYNCED_MEDIA, synced).apply()
            if (counts[1] > 0 && device.ios()) {
                val wakeFifo = File(InstallJobs(device.home(c)).inbox, ".wake")
                Installer.signalWake(wakeFifo, 'M'.code.toByte())
            }
            return SendResult(counts[0], counts[1])
        }
    }

    private fun syncTreeDir(
        c: Context,
        treeUri: Uri,
        docId: String,
        depth: Int,
        synced: MutableSet<String>,
        downloadsDir: File,
        filesAppDir: File?,
        mediaInboxDir: File?,
        counts: IntArray
    ) {
        if (depth > MAX_TREE_DEPTH || counts[0] >= MAX_SYNC_PER_RUN) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        try {
            c.contentResolver.query(childrenUri, proj, null, null, null)?.use { cur ->
                while (cur.moveToNext() && counts[0] < MAX_SYNC_PER_RUN) {
                    val childId = cur.getString(0) ?: continue
                    val name = cur.getString(1) ?: continue
                    val mime = cur.getString(2)
                    val size = if (cur.isNull(3)) -1L else cur.getLong(3)
                    val mod = if (cur.isNull(4)) 0L else cur.getLong(4)
                    if (DocumentsContract.Document.MIME_TYPE_DIR == mime) {
                        if (!isHiddenOrCacheDir(name)) {
                            syncTreeDir(c, treeUri, childId, depth + 1, synced, downloadsDir, filesAppDir, mediaInboxDir, counts)
                        }
                        continue
                    }
                    if (name.startsWith(".") || size == 0L || !isSupportedGalleryMedia(name, mime)) continue
                    val key = mediaSyncKey(treeUri.authority, childId, size, mod)
                    if (synced.contains(key)) continue

                    val itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    val resolvedMime = resolveMimeType(c, itemUri, name)
                    val cleanName = sanitizeFileName(name, resolvedMime)
                    try {
                        val primaryDst = uniqueTarget(downloadsDir, cleanName)
                        writeAtomicFromUri(c, itemUri, primaryDst)
                        counts[0]++
                        if (filesAppDir != null) linkOrCopy(primaryDst, uniqueTarget(filesAppDir, cleanName))
                        if (mediaInboxDir != null) {
                            linkOrCopy(primaryDst, uniqueTarget(mediaInboxDir, cleanName))
                            counts[1]++
                        }
                        synced.add(key)
                    } catch (e: IOException) {
                        Log.w(TAG, "Skipped syncing $name", e)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Skipped syncing $name", e)
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot read linked folder $treeUri", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Cannot read linked folder $treeUri", e)
        }
    }
}
