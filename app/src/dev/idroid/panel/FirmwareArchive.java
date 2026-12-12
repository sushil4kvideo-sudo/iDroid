// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.Inflater;

/**
 * Pure-Java ZIP64 reader and STORED archive writer for backing up downloaded OS
 * images (which exceed 4 GiB, requiring ZIP64) to Android storage and importing
 * either full official Apple IPSWs or exported iDroid OS archives offline.
 */
final class FirmwareArchive {
    private static final String TAG = "iDroid";

    private static final int SIG_LFH = 0x04034b50;
    private static final int SIG_DD = 0x08074b50;
    private static final int SIG_CDH = 0x02014b50;
    private static final int SIG_EOCD64 = 0x06064b50;
    private static final int SIG_LOC64 = 0x07064b50;
    private static final int SIG_EOCD = 0x06054b50;
    private static final long ZIP64_LIMIT = 0xFFFFFFFFL;
    private static final int IO_BUF = 2 << 20;

    static final class Entry {
        final String name;
        final int method;
        final long crc;
        final long compressedSize;
        final long uncompressedSize;
        final long localHeaderOffset;

        Entry(String name, int method, long crc, long compressedSize, long uncompressedSize, long localHeaderOffset) {
            this.name = name;
            this.method = method;
            this.crc = crc;
            this.compressedSize = compressedSize;
            this.uncompressedSize = uncompressedSize;
            this.localHeaderOffset = localHeaderOffset;
        }
    }

    static final class Spec {
        final Device device;
        final List<Entry> entries;
        final long totalBytes;
        final boolean fullOriginalIpsw;

        Spec(Device device, List<Entry> entries, long totalBytes, boolean fullOriginalIpsw) {
            this.device = device;
            this.entries = entries;
            this.totalBytes = totalBytes;
            this.fullOriginalIpsw = fullOriginalIpsw;
        }
    }

    static final class ExportStatus {
        volatile boolean running;
        volatile long done;
        volatile long total;
        volatile String error;
        volatile boolean ok;
    }

    static final class ImportStatus {
        volatile boolean running;
        volatile long done;
        volatile long total;
        volatile String currentMember;
        volatile String error;
        volatile boolean ok;
    }

    static final ExportStatus exportStatus = new ExportStatus();
    static final ImportStatus importStatus = new ImportStatus();

    interface Progress {
        void onBytes(long done, long total);
    }

    interface StopCheck {
        boolean stopped();
    }

    static final class CancelledException extends IOException {
        CancelledException() { super("Cancelled"); }
    }

    private FirmwareArchive() { }

    static String suggestedFileName(Device d) {
        return "iDroid-" + d.system + "-" + d.version + "-" + d.build + ".ipsw";
    }

    /** Exact uncompressed byte count of member {@code index} for {@code d} (matches tools/fwprep/install.go). */
    static long uncompressedMemberSize(Device d, int index) {
        if (index == 0) {
            switch (d) {
                case PHONE: return 51568L;
                case WATCH: return 39613L;
                case MAC: return 43208L;
                case PAD: return 40079L;
            }
        }
        return d.sizes[index];
    }

    static long exportTotalBytes(Context c, Device d) {
        long total = 0;
        File dir = new File(d.home(c), "firmware");
        for (int i = 0; i < d.members.length; i++) {
            File f = memberFile(dir, d.members[i]);
            total += f.isFile() ? f.length() : uncompressedMemberSize(d, i);
        }
        return total;
    }

    static boolean hasCompleteImages(Context c, Device d) {
        File dir = new File(d.home(c), "firmware");
        for (int i = 0; i < d.members.length; i++) {
            File f = memberFile(dir, d.members[i]);
            if (!f.isFile() || f.length() != uncompressedMemberSize(d, i)) return false;
        }
        return true;
    }

    private static File memberFile(File firmwareDir, String memberPath) {
        return new File(firmwareDir, memberPath.substring(memberPath.lastIndexOf('/') + 1));
    }

    // ---- Export (downloaded OS files -> ZIP64 STORED .ipsw on user storage) ----

    static void exportToUri(Context c, Device d, Uri dst, StopCheck stop) throws IOException {
        File dir = new File(d.home(c), "firmware");
        List<File> files = new ArrayList<>(d.members.length);
        long totalBytes = 0;
        for (int i = 0; i < d.members.length; i++) {
            File f = memberFile(dir, d.members[i]);
            if (!f.isFile()) throw new IOException("Missing OS file: " + f.getName());
            files.add(f);
            totalBytes += f.length();
        }
        exportStatus.total = totalBytes;
        exportStatus.done = 0;
        try (OutputStream raw = c.getContentResolver().openOutputStream(dst, "w")) {
            if (raw == null) throw new IOException("Cannot open destination file for writing");
            exportFiles(d.members, files, raw, (done, total) -> exportStatus.done = done, stop);
        }
    }

    /** Writes {@code files} under {@code entryNames} as a standard ZIP64 STORED archive in a single pass. */
    static void exportFiles(String[] entryNames, List<File> files, OutputStream out,
                            Progress progress, StopCheck stop) throws IOException {
        if (entryNames.length != files.size()) throw new IllegalArgumentException();
        long totalBytes = 0;
        for (File f : files) totalBytes += f.length();

        CountingOutputStream cout = new CountingOutputStream(out);
        List<Entry> cd = new ArrayList<>(files.size());
        byte[] buf = new byte[IO_BUF];
        long writtenPayload = 0;

        for (int i = 0; i < files.size(); i++) {
            if (stop != null && stop.stopped()) throw new CancelledException();
            String name = entryNames[i];
            byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
            File f = files.get(i);
            long size = f.length();
            boolean zip64Entry = size >= ZIP64_LIMIT;
            long lfhOffset = cout.count;

            // Local file header with flag 0x08 (data descriptor follows data) so CRC32 is computed in 1 pass.
            byte[] extra = zip64Entry ? zip64Extra(0L, 0L, -1L) : new byte[0];
            ByteBuffer lfh = ByteBuffer.allocate(30 + nameBytes.length + extra.length).order(ByteOrder.LITTLE_ENDIAN);
            lfh.putInt(SIG_LFH);
            lfh.putShort((short) (zip64Entry ? 45 : 20)); // version needed
            lfh.putShort((short) 0x0808);                 // bits: data descriptor (0x08) + UTF-8 (0x800)
            lfh.putShort((short) 0);                      // method: STORED
            lfh.putShort((short) 0);                      // mod time
            lfh.putShort((short) 0x5421);                 // mod date (2022-01-01)
            lfh.putInt(0);                                // crc in descriptor
            lfh.putInt(zip64Entry ? (int) ZIP64_LIMIT : 0);
            lfh.putInt(zip64Entry ? (int) ZIP64_LIMIT : 0);
            lfh.putShort((short) nameBytes.length);
            lfh.putShort((short) extra.length);
            lfh.put(nameBytes);
            lfh.put(extra);
            cout.write(lfh.array());

            CRC32 crc = new CRC32();
            try (InputStream in = new FileInputStream(f)) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    if (stop != null && stop.stopped()) throw new CancelledException();
                    cout.write(buf, 0, n);
                    crc.update(buf, 0, n);
                    writtenPayload += n;
                    if (progress != null) progress.onBytes(writtenPayload, totalBytes);
                }
            }
            long crcVal = crc.getValue();

            // Data descriptor matching LFH (24 bytes with 64-bit sizes when ZIP64, else 16 bytes)
            ByteBuffer dd = ByteBuffer.allocate(zip64Entry ? 24 : 16).order(ByteOrder.LITTLE_ENDIAN);
            dd.putInt(SIG_DD);
            dd.putInt((int) crcVal);
            if (zip64Entry) {
                dd.putLong(size);
                dd.putLong(size);
            } else {
                dd.putInt((int) size);
                dd.putInt((int) size);
            }
            cout.write(dd.array());

            cd.add(new Entry(name, 0, crcVal, size, size, lfhOffset));
        }

        long cdOffset = cout.count;
        for (Entry e : cd) {
            byte[] nameBytes = e.name.getBytes(StandardCharsets.UTF_8);
            boolean needSize = e.uncompressedSize >= ZIP64_LIMIT || e.compressedSize >= ZIP64_LIMIT;
            boolean needOffset = e.localHeaderOffset >= ZIP64_LIMIT;
            byte[] extra = (needSize || needOffset)
                    ? zip64Extra(needSize ? e.uncompressedSize : -1L,
                            needSize ? e.compressedSize : -1L,
                            needOffset ? e.localHeaderOffset : -1L)
                    : new byte[0];

            ByteBuffer cdh = ByteBuffer.allocate(46 + nameBytes.length + extra.length).order(ByteOrder.LITTLE_ENDIAN);
            cdh.putInt(SIG_CDH);
            cdh.putShort((short) 45);
            cdh.putShort((short) ((needSize || needOffset) ? 45 : 20));
            cdh.putShort((short) 0x0808);
            cdh.putShort((short) 0);
            cdh.putShort((short) 0);
            cdh.putShort((short) 0x5421);
            cdh.putInt((int) e.crc);
            cdh.putInt(e.compressedSize >= ZIP64_LIMIT ? (int) ZIP64_LIMIT : (int) e.compressedSize);
            cdh.putInt(e.uncompressedSize >= ZIP64_LIMIT ? (int) ZIP64_LIMIT : (int) e.uncompressedSize);
            cdh.putShort((short) nameBytes.length);
            cdh.putShort((short) extra.length);
            cdh.putShort((short) 0);
            cdh.putShort((short) 0);
            cdh.putShort((short) 0);
            cdh.putInt(0);
            cdh.putInt(e.localHeaderOffset >= ZIP64_LIMIT ? (int) ZIP64_LIMIT : (int) e.localHeaderOffset);
            cdh.put(nameBytes);
            cdh.put(extra);
            cout.write(cdh.array());
        }
        long cdSize = cout.count - cdOffset;

        boolean needZip64End = cdOffset >= ZIP64_LIMIT || cdSize >= ZIP64_LIMIT || cd.size() >= 0xFFFF;
        if (needZip64End) {
            long eocd64Offset = cout.count;
            ByteBuffer e64 = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
            e64.putInt(SIG_EOCD64);
            e64.putLong(44L);
            e64.putShort((short) 45);
            e64.putShort((short) 45);
            e64.putInt(0);
            e64.putInt(0);
            e64.putLong(cd.size());
            e64.putLong(cd.size());
            e64.putLong(cdSize);
            e64.putLong(cdOffset);
            cout.write(e64.array());

            ByteBuffer loc = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
            loc.putInt(SIG_LOC64);
            loc.putInt(0);
            loc.putLong(eocd64Offset);
            loc.putInt(1);
            cout.write(loc.array());
        }

        ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        eocd.putInt(SIG_EOCD);
        eocd.putShort((short) 0);
        eocd.putShort((short) 0);
        eocd.putShort((short) Math.min(cd.size(), 0xFFFF));
        eocd.putShort((short) Math.min(cd.size(), 0xFFFF));
        eocd.putInt(cdSize >= ZIP64_LIMIT ? (int) ZIP64_LIMIT : (int) cdSize);
        eocd.putInt(cdOffset >= ZIP64_LIMIT ? (int) ZIP64_LIMIT : (int) cdOffset);
        eocd.putShort((short) 0);
        cout.write(eocd.array());
        cout.flush();
    }

    private static byte[] zip64Extra(long uncompressed, long compressed, long headerOffset) {
        int fieldsSize = (uncompressed >= 0 ? 8 : 0) + (compressed >= 0 ? 8 : 0) + (headerOffset >= 0 ? 8 : 0);
        ByteBuffer b = ByteBuffer.allocate(4 + fieldsSize).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 1);
        b.putShort((short) fieldsSize);
        if (uncompressed >= 0) b.putLong(uncompressed);
        if (compressed >= 0) b.putLong(compressed);
        if (headerOffset >= 0) b.putLong(headerOffset);
        return b.array();
    }

    // ---- Inspect & Import (storage archive -> <home>/firmware/) ----

    static Spec inspectUri(Context c, Device expectedDevice, Uri src) throws IOException {
        try (ParcelFileDescriptor pfd = c.getContentResolver().openFileDescriptor(src, "r")) {
            if (pfd == null) throw new IOException("Cannot open selected archive");
            try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                FileChannel ch = fis.getChannel();
                return inspectChannel(expectedDevice, ch, ch.size());
            }
        }
    }

    static Spec inspectChannel(Device expectedDevice, FileChannel ch, long fileSize) throws IOException {
        List<Entry> all = readCentralDirectory(ch, fileSize);
        Spec matched = matchDevice(expectedDevice, all, fileSize);
        if (matched != null) return matched;
        for (Device other : Device.values()) {
            if (other != expectedDevice && matchDevice(other, all, fileSize) != null) {
                throw new IOException("This OS archive is for " + other.name + " (" + other.system
                        + "). Switch device to " + other.name + " first.");
            }
        }
        throw new IOException("The selected file is missing OS firmware files required for " + expectedDevice.name + ".");
    }

    private static Spec matchDevice(Device d, List<Entry> all, long fileSize) {
        Map<String, Entry> byName = new LinkedHashMap<>();
        for (Entry e : all) byName.put(e.name, e);
        List<Entry> picked = new ArrayList<>(d.members.length);
        long total = 0;
        for (int i = 0; i < d.members.length; i++) {
            String m = d.members[i];
            Entry e = byName.get(m);
            if (e == null) return null;
            if (e.method != 0 && e.method != 8) return null;
            long wantUncompressed = uncompressedMemberSize(d, i);
            if (e.uncompressedSize != wantUncompressed) return null;
            if (e.method == 0 && e.compressedSize != wantUncompressed) return null;
            picked.add(e);
            total += wantUncompressed;
        }
        return new Spec(d, picked, total, fileSize == d.ipswSize);
    }

    static void importFromUri(Context c, Device device, Uri src, StopCheck stop) throws IOException {
        importStatus.error = null;
        importStatus.ok = false;
        importStatus.done = 0;
        try (ParcelFileDescriptor pfd = c.getContentResolver().openFileDescriptor(src, "r")) {
            if (pfd == null) throw new IOException("Cannot open selected archive");
            try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                FileChannel ch = fis.getChannel();
                Spec spec = inspectChannel(device, ch, ch.size());
                importStatus.total = spec.totalBytes;
                File dir = new File(device.home(c), "firmware");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create firmware folder");
                importFromChannel(ch, spec, dir, (done, total) -> {
                    importStatus.done = done;
                    importStatus.total = total;
                }, stop);
                importStatus.ok = true;
            }
        }
    }

    static void importFromChannel(FileChannel ch, Spec spec, File firmwareDir,
                                  Progress progress, StopCheck stop) throws IOException {
        if (!firmwareDir.isDirectory() && !firmwareDir.mkdirs()) {
            throw new IOException("Cannot create " + firmwareDir);
        }
        long doneBase = 0;
        byte[] buf = new byte[IO_BUF];
        for (Entry e : spec.entries) {
            if (stop != null && stop.stopped()) throw new CancelledException();
            importStatus.currentMember = e.name;
            File outFile = memberFile(firmwareDir, e.name);
            File partFile = new File(outFile.getPath() + ".part");
            File chunksFile = new File(outFile.getPath() + ".part.chunks");
            File chunksNew = new File(outFile.getPath() + ".part.chunks.new");
            chunksFile.delete();
            chunksNew.delete();
            if (outFile.isFile() && outFile.length() == e.uncompressedSize) {
                doneBase += e.uncompressedSize;
                if (progress != null) progress.onBytes(doneBase, spec.totalBytes);
                continue;
            }
            partFile.delete();

            long dataOffset = readDataOffset(ch, e);
            CRC32 crc = new CRC32();
            try (FileOutputStream out = new FileOutputStream(partFile)) {
                if (e.method == 0) {
                    long remaining = e.compressedSize;
                    long pos = dataOffset;
                    while (remaining > 0) {
                        if (stop != null && stop.stopped()) throw new CancelledException();
                        int want = (int) Math.min(buf.length, remaining);
                        ByteBuffer bb = ByteBuffer.wrap(buf, 0, want);
                        int n = readFullyAt(ch, bb, pos);
                        if (n <= 0) throw new IOException("Unexpected EOF reading " + e.name);
                        out.write(buf, 0, n);
                        crc.update(buf, 0, n);
                        pos += n;
                        remaining -= n;
                        if (progress != null) {
                            progress.onBytes(doneBase + (e.uncompressedSize - remaining), spec.totalBytes);
                        }
                    }
                } else {
                    // Deflated small entry (e.g., compressed DeviceTree from a standard IPSW)
                    if (e.compressedSize > (64L << 20)) throw new IOException("Deflated entry too large: " + e.name);
                    byte[] raw = new byte[(int) e.compressedSize];
                    if (readFullyAt(ch, ByteBuffer.wrap(raw), dataOffset) != raw.length) {
                        throw new IOException("Short deflated read for " + e.name);
                    }
                    Inflater inf = new Inflater(true);
                    try {
                        inf.setInput(raw);
                        long totalOut = 0;
                        while (!inf.finished()) {
                            int n = inf.inflate(buf);
                            if (n == 0) {
                                if (inf.needsInput() || inf.needsDictionary()) break;
                                continue;
                            }
                            out.write(buf, 0, n);
                            crc.update(buf, 0, n);
                            totalOut += n;
                        }
                        if (totalOut != e.uncompressedSize) {
                            throw new IOException("Size mismatch inflating " + e.name);
                        }
                    } catch (java.util.zip.DataFormatException ex) {
                        throw new IOException("Corrupt compressed entry: " + e.name, ex);
                    } finally {
                        inf.end();
                    }
                }
                out.getFD().sync();
            } catch (IOException ex) {
                partFile.delete();
                throw ex;
            }
            if (e.crc != 0 && crc.getValue() != e.crc) {
                partFile.delete();
                throw new IOException("Checksum mismatch for " + e.name);
            }
            if (outFile.exists()) outFile.delete();
            if (!partFile.renameTo(outFile)) {
                partFile.delete();
                throw new IOException("Cannot finalize " + outFile.getName());
            }
            doneBase += e.uncompressedSize;
            if (progress != null) progress.onBytes(doneBase, spec.totalBytes);
        }
    }

    static List<Entry> readCentralDirectory(FileChannel ch, long fileSize) throws IOException {
        if (fileSize < 22) throw new IOException("File is too small to be a ZIP/IPSW archive");
        int tailLen = (int) Math.min(65536L, fileSize);
        byte[] tail = new byte[tailLen];
        if (readFullyAt(ch, ByteBuffer.wrap(tail), fileSize - tailLen) != tailLen) {
            throw new IOException("Cannot read archive trailer");
        }
        ByteBuffer b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        int eocd = -1;
        for (int i = tailLen - 22; i >= 0; i--) {
            if (b.getInt(i) == SIG_EOCD) {
                int commentLen = b.getShort(i + 20) & 0xFFFF;
                if (i + 22 + commentLen == tailLen) {
                    eocd = i;
                    break;
                }
            }
        }
        if (eocd < 0) {
            for (int i = tailLen - 22; i >= 0; i--) {
                if (b.getInt(i) == SIG_EOCD) { eocd = i; break; }
            }
        }
        if (eocd < 0) throw new IOException("Not a valid ZIP / IPSW archive");

        long cdSize = b.getInt(eocd + 12) & 0xFFFFFFFFL;
        long cdOffset = b.getInt(eocd + 16) & 0xFFFFFFFFL;
        if (cdOffset == ZIP64_LIMIT || cdSize == ZIP64_LIMIT) {
            int loc = eocd - 20;
            if (loc < 0 || b.getInt(loc) != SIG_LOC64) throw new IOException("Missing ZIP64 locator");
            long z = b.getLong(loc + 8);
            if (z < 0 || z + 56 > fileSize) throw new IOException("Invalid ZIP64 offset");
            ByteBuffer r = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
            if (readFullyAt(ch, r, z) != 56 || r.getInt(0) != SIG_EOCD64) {
                throw new IOException("Bad ZIP64 end of central directory");
            }
            cdSize = r.getLong(40);
            cdOffset = r.getLong(48);
        }
        if (cdSize < 0 || cdSize > (32L << 20) || cdOffset < 0 || cdOffset + cdSize > fileSize) {
            throw new IOException("Invalid central directory size or offset");
        }

        byte[] cdBytes = new byte[(int) cdSize];
        if (readFullyAt(ch, ByteBuffer.wrap(cdBytes), cdOffset) != cdBytes.length) {
            throw new IOException("Truncated central directory");
        }
        ByteBuffer cd = ByteBuffer.wrap(cdBytes).order(ByteOrder.LITTLE_ENDIAN);
        List<Entry> entries = new ArrayList<>();
        for (int p = 0; p + 46 <= cd.limit() && cd.getInt(p) == SIG_CDH; ) {
            int method = cd.getShort(p + 10) & 0xFFFF;
            long crc = cd.getInt(p + 16) & 0xFFFFFFFFL;
            long compressedSize = cd.getInt(p + 20) & 0xFFFFFFFFL;
            long uncompressedSize = cd.getInt(p + 24) & 0xFFFFFFFFL;
            int nameLen = cd.getShort(p + 28) & 0xFFFF;
            int extraLen = cd.getShort(p + 30) & 0xFFFF;
            int commentLen = cd.getShort(p + 32) & 0xFFFF;
            long headerOffset = cd.getInt(p + 42) & 0xFFFFFFFFL;
            if (p + 46 + nameLen + extraLen + commentLen > cd.limit()) break;
            String name = new String(cdBytes, p + 46, nameLen, StandardCharsets.UTF_8);

            for (int e = p + 46 + nameLen; e + 4 <= p + 46 + nameLen + extraLen; ) {
                int id = cd.getShort(e) & 0xFFFF;
                int len = cd.getShort(e + 2) & 0xFFFF;
                if (id == 1) {
                    int f = e + 4;
                    if (uncompressedSize == ZIP64_LIMIT && f + 8 <= e + 4 + len) { uncompressedSize = cd.getLong(f); f += 8; }
                    if (compressedSize == ZIP64_LIMIT && f + 8 <= e + 4 + len) { compressedSize = cd.getLong(f); f += 8; }
                    if (headerOffset == ZIP64_LIMIT && f + 8 <= e + 4 + len) { headerOffset = cd.getLong(f); }
                }
                e += 4 + len;
            }
            entries.add(new Entry(name, method, crc, compressedSize, uncompressedSize, headerOffset));
            p += 46 + nameLen + extraLen + commentLen;
        }
        return entries;
    }

    private static long readDataOffset(FileChannel ch, Entry e) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
        if (readFullyAt(ch, h, e.localHeaderOffset) != 30 || h.getInt(0) != SIG_LFH) {
            throw new IOException("Bad local file header for " + e.name);
        }
        int nameLen = h.getShort(26) & 0xFFFF;
        int extraLen = h.getShort(28) & 0xFFFF;
        return e.localHeaderOffset + 30L + nameLen + extraLen;
    }

    private static int readFullyAt(FileChannel ch, ByteBuffer dst, long offset) throws IOException {
        int total = 0;
        while (dst.hasRemaining()) {
            int n = ch.read(dst, offset + total);
            if (n < 0) break;
            total += n;
        }
        return total;
    }

    private static final class CountingOutputStream extends OutputStream {
        private final OutputStream out;
        long count;

        CountingOutputStream(OutputStream out) { this.out = out; }

        @Override public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }

        @Override public void flush() throws IOException { out.flush(); }
        @Override public void close() throws IOException { out.close(); }
    }
}
