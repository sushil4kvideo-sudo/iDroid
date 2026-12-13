// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Pure-Kotlin ZIP64 reader and STORED archive writer for backing up downloaded OS
 * images (which exceed 4 GiB, requiring ZIP64) to Android storage and importing
 * either full official Apple IPSWs or exported iDroid OS archives offline.
 */
object FirmwareArchive {
    private const val SIG_LFH = 0x04034b50
    private const val SIG_DD = 0x08074b50
    private const val SIG_CDH = 0x02014b50
    private const val SIG_EOCD64 = 0x06064b50
    private const val SIG_LOC64 = 0x07064b50
    private const val SIG_EOCD = 0x06054b50
    private const val ZIP64_LIMIT = 0xFFFFFFFFL
    private const val IO_BUF = 2 shl 20

    class Entry(
        @JvmField val name: String,
        @JvmField val method: Int,
        @JvmField val crc: Long,
        @JvmField val compressedSize: Long,
        @JvmField val uncompressedSize: Long,
        @JvmField val localHeaderOffset: Long
    )

    class Spec(
        @JvmField val device: Device,
        @JvmField val entries: List<Entry>,
        @JvmField val totalBytes: Long,
        @JvmField val fullOriginalIpsw: Boolean
    )

    class ExportStatus {
        @Volatile @JvmField var running = false
        @Volatile @JvmField var done = 0L
        @Volatile @JvmField var total = 0L
        @Volatile @JvmField var error: String? = null
        @Volatile @JvmField var ok = false
    }

    class ImportStatus {
        @Volatile @JvmField var running = false
        @Volatile @JvmField var done = 0L
        @Volatile @JvmField var total = 0L
        @Volatile @JvmField var currentMember: String? = null
        @Volatile @JvmField var error: String? = null
        @Volatile @JvmField var ok = false
    }

    @JvmField
    val exportStatus = ExportStatus()

    @JvmField
    val importStatus = ImportStatus()

    fun interface Progress {
        fun onBytes(done: Long, total: Long)
    }

    fun interface StopCheck {
        fun stopped(): Boolean
    }

    class CancelledException : IOException("Cancelled")

    @JvmStatic
    fun suggestedFileName(d: Device): String =
        "iDroid-${d.system}-${d.version}-${d.build}.ipsw"

    /** Exact uncompressed byte count of member [index] for [d] (matches tools/fwprep/install.go). */
    @JvmStatic
    fun uncompressedMemberSize(d: Device, index: Int): Long {
        if (index == 0) {
            return when (d) {
                Device.PHONE -> 51568L
                Device.WATCH -> 39613L
                Device.MAC -> 43208L
                Device.PAD -> 40079L
            }
        }
        return d.sizes[index]
    }

    @JvmStatic
    fun exportTotalBytes(c: Context, d: Device): Long {
        var total = 0L
        val dir = File(d.home(c), "firmware")
        for (i in d.members.indices) {
            val f = memberFile(dir, d.members[i])
            total += if (f.isFile) f.length() else uncompressedMemberSize(d, i)
        }
        return total
    }

    @JvmStatic
    fun hasCompleteImages(c: Context, d: Device): Boolean {
        val dir = File(d.home(c), "firmware")
        for (i in d.members.indices) {
            val f = memberFile(dir, d.members[i])
            if (!f.isFile || f.length() != uncompressedMemberSize(d, i)) return false
        }
        return true
    }

    private fun memberFile(firmwareDir: File, memberPath: String): File =
        File(firmwareDir, memberPath.substring(memberPath.lastIndexOf('/') + 1))

    // ---- Export (downloaded OS files -> ZIP64 STORED .ipsw on user storage) ----

    @JvmStatic
    @Throws(IOException::class)
    fun exportToUri(c: Context, d: Device, dst: Uri, stop: StopCheck?) {
        val dir = File(d.home(c), "firmware")
        val files = ArrayList<File>(d.members.size)
        var totalBytes = 0L
        for (i in d.members.indices) {
            val f = memberFile(dir, d.members[i])
            if (!f.isFile) throw IOException("Missing OS file: ${f.name}")
            files.add(f)
            totalBytes += f.length()
        }
        exportStatus.total = totalBytes
        exportStatus.done = 0L
        val raw = c.contentResolver.openOutputStream(dst, "w")
            ?: throw IOException("Cannot open destination file for writing")
        raw.use {
            exportFiles(d.members, files, it, { done, _ -> exportStatus.done = done }, stop)
        }
    }

    /** Writes [files] under [entryNames] as a standard ZIP64 STORED archive in a single pass. */
    @JvmStatic
    @Throws(IOException::class)
    fun exportFiles(
        entryNames: Array<String>,
        files: List<File>,
        out: OutputStream,
        progress: Progress?,
        stop: StopCheck?
    ) {
        require(entryNames.size == files.size)
        var totalBytes = 0L
        for (f in files) totalBytes += f.length()

        val cout = CountingOutputStream(out)
        val cd = ArrayList<Entry>(files.size)
        val buf = ByteArray(IO_BUF)
        var writtenPayload = 0L

        for (i in files.indices) {
            if (stop?.stopped() == true) throw CancelledException()
            val name = entryNames[i]
            val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
            val f = files[i]
            val size = f.length()
            val zip64Entry = size >= ZIP64_LIMIT
            val lfhOffset = cout.count

            val extra = if (zip64Entry) zip64Extra(0L, 0L, -1L) else ByteArray(0)
            val lfh = ByteBuffer.allocate(30 + nameBytes.size + extra.size).order(ByteOrder.LITTLE_ENDIAN)
            lfh.putInt(SIG_LFH)
            lfh.putShort((if (zip64Entry) 45 else 20).toShort())
            lfh.putShort(0x0808.toShort())
            lfh.putShort(0.toShort())
            lfh.putShort(0.toShort())
            lfh.putShort(0x5421.toShort())
            lfh.putInt(0)
            lfh.putInt(if (zip64Entry) ZIP64_LIMIT.toInt() else 0)
            lfh.putInt(if (zip64Entry) ZIP64_LIMIT.toInt() else 0)
            lfh.putShort(nameBytes.size.toShort())
            lfh.putShort(extra.size.toShort())
            lfh.put(nameBytes)
            lfh.put(extra)
            cout.write(lfh.array())

            val crc = CRC32()
            FileInputStream(f).use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (stop?.stopped() == true) throw CancelledException()
                    cout.write(buf, 0, n)
                    crc.update(buf, 0, n)
                    writtenPayload += n
                    progress?.onBytes(writtenPayload, totalBytes)
                }
            }
            val crcVal = crc.value

            val dd = ByteBuffer.allocate(if (zip64Entry) 24 else 16).order(ByteOrder.LITTLE_ENDIAN)
            dd.putInt(SIG_DD)
            dd.putInt(crcVal.toInt())
            if (zip64Entry) {
                dd.putLong(size)
                dd.putLong(size)
            } else {
                dd.putInt(size.toInt())
                dd.putInt(size.toInt())
            }
            cout.write(dd.array())

            cd.add(Entry(name, 0, crcVal, size, size, lfhOffset))
        }

        val cdOffset = cout.count
        for (e in cd) {
            val nameBytes = e.name.toByteArray(StandardCharsets.UTF_8)
            val needSize = e.uncompressedSize >= ZIP64_LIMIT || e.compressedSize >= ZIP64_LIMIT
            val needOffset = e.localHeaderOffset >= ZIP64_LIMIT
            val extra = if (needSize || needOffset) {
                zip64Extra(
                    if (needSize) e.uncompressedSize else -1L,
                    if (needSize) e.compressedSize else -1L,
                    if (needOffset) e.localHeaderOffset else -1L
                )
            } else {
                ByteArray(0)
            }

            val cdh = ByteBuffer.allocate(46 + nameBytes.size + extra.size).order(ByteOrder.LITTLE_ENDIAN)
            cdh.putInt(SIG_CDH)
            cdh.putShort(45.toShort())
            cdh.putShort((if (needSize || needOffset) 45 else 20).toShort())
            cdh.putShort(0x0808.toShort())
            cdh.putShort(0.toShort())
            cdh.putShort(0.toShort())
            cdh.putShort(0x5421.toShort())
            cdh.putInt(e.crc.toInt())
            cdh.putInt(if (e.compressedSize >= ZIP64_LIMIT) ZIP64_LIMIT.toInt() else e.compressedSize.toInt())
            cdh.putInt(if (e.uncompressedSize >= ZIP64_LIMIT) ZIP64_LIMIT.toInt() else e.uncompressedSize.toInt())
            cdh.putShort(nameBytes.size.toShort())
            cdh.putShort(extra.size.toShort())
            cdh.putShort(0.toShort())
            cdh.putShort(0.toShort())
            cdh.putShort(0.toShort())
            cdh.putInt(0)
            cdh.putInt(if (e.localHeaderOffset >= ZIP64_LIMIT) ZIP64_LIMIT.toInt() else e.localHeaderOffset.toInt())
            cdh.put(nameBytes)
            cdh.put(extra)
            cout.write(cdh.array())
        }
        val cdSize = cout.count - cdOffset

        val needZip64End = cdOffset >= ZIP64_LIMIT || cdSize >= ZIP64_LIMIT || cd.size >= 0xFFFF
        if (needZip64End) {
            val eocd64Offset = cout.count
            val e64 = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
            e64.putInt(SIG_EOCD64)
            e64.putLong(44L)
            e64.putShort(45.toShort())
            e64.putShort(45.toShort())
            e64.putInt(0)
            e64.putInt(0)
            e64.putLong(cd.size.toLong())
            e64.putLong(cd.size.toLong())
            e64.putLong(cdSize)
            e64.putLong(cdOffset)
            cout.write(e64.array())

            val loc = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            loc.putInt(SIG_LOC64)
            loc.putInt(0)
            loc.putLong(eocd64Offset)
            loc.putInt(1)
            cout.write(loc.array())
        }

        val eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
        eocd.putInt(SIG_EOCD)
        eocd.putShort(0.toShort())
        eocd.putShort(0.toShort())
        eocd.putShort(minOf(cd.size, 0xFFFF).toShort())
        eocd.putShort(minOf(cd.size, 0xFFFF).toShort())
        eocd.putInt(if (cdSize >= ZIP64_LIMIT) ZIP64_LIMIT.toInt() else cdSize.toInt())
        eocd.putInt(if (cdOffset >= ZIP64_LIMIT) ZIP64_LIMIT.toInt() else cdOffset.toInt())
        eocd.putShort(0.toShort())
        cout.write(eocd.array())
        cout.flush()
    }

    private fun zip64Extra(uncompressed: Long, compressed: Long, headerOffset: Long): ByteArray {
        val fieldsSize = (if (uncompressed >= 0) 8 else 0) +
            (if (compressed >= 0) 8 else 0) +
            (if (headerOffset >= 0) 8 else 0)
        val b = ByteBuffer.allocate(4 + fieldsSize).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(1.toShort())
        b.putShort(fieldsSize.toShort())
        if (uncompressed >= 0) b.putLong(uncompressed)
        if (compressed >= 0) b.putLong(compressed)
        if (headerOffset >= 0) b.putLong(headerOffset)
        return b.array()
    }

    // ---- Inspect & Import (storage archive -> <home>/firmware/) ----

    @JvmStatic
    @Throws(IOException::class)
    fun inspectUri(c: Context, expectedDevice: Device, src: Uri): Spec {
        val pfd = c.contentResolver.openFileDescriptor(src, "r")
            ?: throw IOException("Cannot open selected archive")
        pfd.use {
            FileInputStream(it.fileDescriptor).use { fis ->
                val ch = fis.channel
                return inspectChannel(expectedDevice, ch, ch.size())
            }
        }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun inspectChannel(expectedDevice: Device, ch: FileChannel, fileSize: Long): Spec {
        val all = readCentralDirectory(ch, fileSize)
        matchDevice(expectedDevice, all, fileSize)?.let { return it }
        for (other in Device.entries) {
            if (other != expectedDevice && matchDevice(other, all, fileSize) != null) {
                throw IOException(
                    "This OS archive is for ${other.deviceName} (${other.system}). Switch device to ${other.deviceName} first."
                )
            }
        }
        throw IOException("The selected file is missing OS firmware files required for ${expectedDevice.deviceName}.")
    }

    private fun matchDevice(d: Device, all: List<Entry>, fileSize: Long): Spec? {
        val byName = LinkedHashMap<String, Entry>()
        for (e in all) byName[e.name] = e
        val picked = ArrayList<Entry>(d.members.size)
        var total = 0L
        for (i in d.members.indices) {
            val m = d.members[i]
            val e = byName[m] ?: return null
            if (e.method != 0 && e.method != 8) return null
            val wantUncompressed = uncompressedMemberSize(d, i)
            if (e.uncompressedSize != wantUncompressed) return null
            if (e.method == 0 && e.compressedSize != wantUncompressed) return null
            picked.add(e)
            total += wantUncompressed
        }
        return Spec(d, picked, total, fileSize == d.ipswSize)
    }

    @JvmStatic
    @Throws(IOException::class)
    fun importFromUri(c: Context, device: Device, src: Uri, stop: StopCheck?) {
        importStatus.error = null
        importStatus.ok = false
        importStatus.done = 0L
        val pfd = c.contentResolver.openFileDescriptor(src, "r")
            ?: throw IOException("Cannot open selected archive")
        pfd.use {
            FileInputStream(it.fileDescriptor).use { fis ->
                val ch = fis.channel
                val spec = inspectChannel(device, ch, ch.size())
                importStatus.total = spec.totalBytes
                val dir = File(device.home(c), "firmware")
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create firmware folder")
                importFromChannel(ch, spec, dir, { done, total ->
                    importStatus.done = done
                    importStatus.total = total
                }, stop)
                importStatus.ok = true
            }
        }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun importFromChannel(
        ch: FileChannel,
        spec: Spec,
        firmwareDir: File,
        progress: Progress?,
        stop: StopCheck?
    ) {
        if (!firmwareDir.isDirectory && !firmwareDir.mkdirs()) {
            throw IOException("Cannot create $firmwareDir")
        }
        var doneBase = 0L
        val buf = ByteArray(IO_BUF)
        for (e in spec.entries) {
            if (stop?.stopped() == true) throw CancelledException()
            importStatus.currentMember = e.name
            val outFile = memberFile(firmwareDir, e.name)
            val partFile = File("${outFile.path}.part")
            val chunksFile = File("${outFile.path}.part.chunks")
            val chunksNew = File("${outFile.path}.part.chunks.new")
            chunksFile.delete()
            chunksNew.delete()
            if (outFile.isFile && outFile.length() == e.uncompressedSize) {
                doneBase += e.uncompressedSize
                progress?.onBytes(doneBase, spec.totalBytes)
                continue
            }
            partFile.delete()

            val dataOffset = readDataOffset(ch, e)
            val crc = CRC32()
            try {
                FileOutputStream(partFile).use { out ->
                    if (e.method == 0) {
                        var remaining = e.compressedSize
                        var pos = dataOffset
                        while (remaining > 0) {
                            if (stop?.stopped() == true) throw CancelledException()
                            val want = minOf(buf.size.toLong(), remaining).toInt()
                            val bb = ByteBuffer.wrap(buf, 0, want)
                            val n = readFullyAt(ch, bb, pos)
                            if (n <= 0) throw IOException("Unexpected EOF reading ${e.name}")
                            out.write(buf, 0, n)
                            crc.update(buf, 0, n)
                            pos += n
                            remaining -= n
                            progress?.onBytes(doneBase + (e.uncompressedSize - remaining), spec.totalBytes)
                        }
                    } else {
                        if (e.compressedSize > (64L shl 20)) throw IOException("Deflated entry too large: ${e.name}")
                        val raw = ByteArray(e.compressedSize.toInt())
                        if (readFullyAt(ch, ByteBuffer.wrap(raw), dataOffset) != raw.size) {
                            throw IOException("Short deflated read for ${e.name}")
                        }
                        val inf = Inflater(true)
                        try {
                            inf.setInput(raw)
                            var totalOut = 0L
                            while (!inf.finished()) {
                                val n = inf.inflate(buf)
                                if (n == 0) {
                                    if (inf.needsInput() || inf.needsDictionary()) break
                                    continue
                                }
                                out.write(buf, 0, n)
                                crc.update(buf, 0, n)
                                totalOut += n
                            }
                            if (totalOut != e.uncompressedSize) {
                                throw IOException("Size mismatch inflating ${e.name}")
                            }
                        } catch (ex: DataFormatException) {
                            throw IOException("Corrupt compressed entry: ${e.name}", ex)
                        } finally {
                            inf.end()
                        }
                    }
                    out.fd.sync()
                }
            } catch (ex: IOException) {
                partFile.delete()
                throw ex
            }
            if (e.crc != 0L && crc.value != e.crc) {
                partFile.delete()
                throw IOException("Checksum mismatch for ${e.name}")
            }
            if (outFile.exists()) outFile.delete()
            if (!partFile.renameTo(outFile)) {
                partFile.delete()
                throw IOException("Cannot finalize ${outFile.name}")
            }
            doneBase += e.uncompressedSize
            progress?.onBytes(doneBase, spec.totalBytes)
        }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun readCentralDirectory(ch: FileChannel, fileSize: Long): List<Entry> {
        if (fileSize < 22) throw IOException("File is too small to be a ZIP/IPSW archive")
        val tailLen = minOf(65536L, fileSize).toInt()
        val tail = ByteArray(tailLen)
        if (readFullyAt(ch, ByteBuffer.wrap(tail), fileSize - tailLen) != tailLen) {
            throw IOException("Cannot read archive trailer")
        }
        val b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        var eocd = -1
        for (i in tailLen - 22 downTo 0) {
            if (b.getInt(i) == SIG_EOCD) {
                val commentLen = b.getShort(i + 20).toInt() and 0xFFFF
                if (i + 22 + commentLen == tailLen) {
                    eocd = i
                    break
                }
            }
        }
        if (eocd < 0) {
            for (i in tailLen - 22 downTo 0) {
                if (b.getInt(i) == SIG_EOCD) {
                    eocd = i
                    break
                }
            }
        }
        if (eocd < 0) throw IOException("Not a valid ZIP / IPSW archive")

        var cdSize = b.getInt(eocd + 12).toLong() and 0xFFFFFFFFL
        var cdOffset = b.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
        if (cdOffset == ZIP64_LIMIT || cdSize == ZIP64_LIMIT) {
            val loc = eocd - 20
            if (loc < 0 || b.getInt(loc) != SIG_LOC64) throw IOException("Missing ZIP64 locator")
            val z = b.getLong(loc + 8)
            if (z < 0 || z + 56 > fileSize) throw IOException("Invalid ZIP64 offset")
            val r = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
            if (readFullyAt(ch, r, z) != 56 || r.getInt(0) != SIG_EOCD64) {
                throw IOException("Bad ZIP64 end of central directory")
            }
            cdSize = r.getLong(40)
            cdOffset = r.getLong(48)
        }
        if (cdSize < 0 || cdSize > (32L shl 20) || cdOffset < 0 || cdOffset + cdSize > fileSize) {
            throw IOException("Invalid central directory size or offset")
        }

        val cdBytes = ByteArray(cdSize.toInt())
        if (readFullyAt(ch, ByteBuffer.wrap(cdBytes), cdOffset) != cdBytes.size) {
            throw IOException("Truncated central directory")
        }
        val cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN)
        val entries = ArrayList<Entry>()
        var p = 0
        while (p + 46 <= cd.limit() && cd.getInt(p) == SIG_CDH) {
            val method = cd.getShort(p + 10).toInt() and 0xFFFF
            val crc = cd.getInt(p + 16).toLong() and 0xFFFFFFFFL
            var compressedSize = cd.getInt(p + 20).toLong() and 0xFFFFFFFFL
            var uncompressedSize = cd.getInt(p + 24).toLong() and 0xFFFFFFFFL
            val nameLen = cd.getShort(p + 28).toInt() and 0xFFFF
            val extraLen = cd.getShort(p + 30).toInt() and 0xFFFF
            val commentLen = cd.getShort(p + 32).toInt() and 0xFFFF
            var headerOffset = cd.getInt(p + 42).toLong() and 0xFFFFFFFFL
            if (p + 46 + nameLen + extraLen + commentLen > cd.limit()) break
            val name = String(cdBytes, p + 46, nameLen, StandardCharsets.UTF_8)

            var e = p + 46 + nameLen
            val extraEnd = e + extraLen
            while (e + 4 <= extraEnd) {
                val id = cd.getShort(e).toInt() and 0xFFFF
                val len = cd.getShort(e + 2).toInt() and 0xFFFF
                if (id == 1) {
                    var f = e + 4
                    if (uncompressedSize == ZIP64_LIMIT && f + 8 <= e + 4 + len) {
                        uncompressedSize = cd.getLong(f); f += 8
                    }
                    if (compressedSize == ZIP64_LIMIT && f + 8 <= e + 4 + len) {
                        compressedSize = cd.getLong(f); f += 8
                    }
                    if (headerOffset == ZIP64_LIMIT && f + 8 <= e + 4 + len) {
                        headerOffset = cd.getLong(f)
                    }
                }
                e += 4 + len
            }
            entries.add(Entry(name, method, crc, compressedSize, uncompressedSize, headerOffset))
            p += 46 + nameLen + extraLen + commentLen
        }
        return entries
    }

    @Throws(IOException::class)
    private fun readDataOffset(ch: FileChannel, e: Entry): Long {
        val h = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
        if (readFullyAt(ch, h, e.localHeaderOffset) != 30 || h.getInt(0) != SIG_LFH) {
            throw IOException("Bad local file header for ${e.name}")
        }
        val nameLen = h.getShort(26).toInt() and 0xFFFF
        val extraLen = h.getShort(28).toInt() and 0xFFFF
        return e.localHeaderOffset + 30L + nameLen + extraLen
    }

    @Throws(IOException::class)
    private fun readFullyAt(ch: FileChannel, dst: ByteBuffer, offset: Long): Int {
        var total = 0
        while (dst.hasRemaining()) {
            val n = ch.read(dst, offset + total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private class CountingOutputStream(private val out: OutputStream) : OutputStream() {
        var count = 0L

        @Throws(IOException::class)
        override fun write(b: Int) {
            out.write(b)
            count++
        }

        @Throws(IOException::class)
        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }

        @Throws(IOException::class)
        override fun flush() = out.flush()

        @Throws(IOException::class)
        override fun close() = out.close()
    }
}
