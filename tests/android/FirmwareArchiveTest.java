// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public class FirmwareArchiveTest {
    public static void main(String[] args) throws Exception {
        File tmp = Files.createTempDirectory("idroid-fwtest").toFile();
        try {
            File tree = new File(tmp, "DeviceTree.d27ap.im4p");
            File cryptex = new File(tmp, "141-09773-235.dmg.aea");
            File system = new File(tmp, "141-10327-223.dmg.aea");

            byte[] treeData = "IM4P-DT-DATA-0123456789".getBytes(StandardCharsets.UTF_8);
            byte[] cryptexData = new byte[65536];
            byte[] systemData = new byte[131072];
            for (int i = 0; i < cryptexData.length; i++) cryptexData[i] = (byte) (i * 31 + 7);
            for (int i = 0; i < systemData.length; i++) systemData[i] = (byte) (i * 17 + 3);

            writeBytes(tree, treeData);
            writeBytes(cryptex, cryptexData);
            writeBytes(system, systemData);

            File archive = new File(tmp, "export.ipsw");
            String[] names = Device.PHONE.members;
            try (FileOutputStream out = new FileOutputStream(archive)) {
                FirmwareArchive.exportFiles(names, Arrays.asList(tree, cryptex, system), out, null, null);
            }

            // Standard java.util.zip.ZipFile must read the exported ZIP64/DataDescriptor archive cleanly.
            try (ZipFile zf = new ZipFile(archive)) {
                for (String n : names) {
                    ZipEntry ze = zf.getEntry(n);
                    if (ze == null) throw new AssertionError("ZipFile missing " + n);
                    if (ze.getMethod() != ZipEntry.STORED) throw new AssertionError("Expected STORED method for " + n);
                }
                if (zf.getEntry(names[0]).getSize() != treeData.length) throw new AssertionError("Tree size mismatch");
            }

            // FirmwareArchive central directory & import extraction round-trip
            File restoredDir = new File(tmp, "restored");
            try (RandomAccessFile raf = new RandomAccessFile(archive, "r"); FileChannel ch = raf.getChannel()) {
                List<FirmwareArchive.Entry> cd = FirmwareArchive.readCentralDirectory(ch, archive.length());
                if (cd.size() != 3) throw new AssertionError("Expected 3 CD entries, got " + cd.size());
                FirmwareArchive.Spec spec = new FirmwareArchive.Spec(Device.PHONE, cd,
                        treeData.length + cryptexData.length + systemData.length, false);
                FirmwareArchive.importFromChannel(ch, spec, restoredDir, null, null);
            }

            if (!Arrays.equals(Files.readAllBytes(new File(restoredDir, "DeviceTree.d27ap.im4p").toPath()), treeData))
                throw new AssertionError("Restored DeviceTree mismatch");
            if (!Arrays.equals(Files.readAllBytes(new File(restoredDir, "141-09773-235.dmg.aea").toPath()), cryptexData))
                throw new AssertionError("Restored cryptex mismatch");
            if (!Arrays.equals(Files.readAllBytes(new File(restoredDir, "141-10327-223.dmg.aea").toPath()), systemData))
                throw new AssertionError("Restored system mismatch");

            // Device-specific uncompressed sizes match Device members count
            for (Device d : Device.values()) {
                for (int i = 0; i < d.members.length; i++) {
                    if (FirmwareArchive.uncompressedMemberSize(d, i) <= 0)
                        throw new AssertionError("Invalid size for " + d + " member " + i);
                }
            }

            // Offline share filename sanitization, collision handling, and MIME detection
            String clean = GuestShare.sanitizeFileName("../bad/path/.IMG_001.HEIC", "image/heic");
            if (clean.contains("/") || clean.startsWith("."))
                throw new AssertionError("Unsafe sanitized filename: " + clean);
            if (!"image/heic".equals(GuestFileProvider.mimeTypeForName("photo.HEIC")))
                throw new AssertionError("HEIC mime mismatch");
            if (!"video/quicktime".equals(GuestFileProvider.mimeTypeForName("clip.MOV")))
                throw new AssertionError("MOV mime mismatch");
            if (!GuestShare.isIgnoredSystemFile("Photos.sqlite-wal"))
                throw new AssertionError("System sqlite-wal should be ignored");
            if (GuestShare.isIgnoredSystemFile("vacation.jpg"))
                throw new AssertionError("User jpg should not be ignored");

            File collDir = new File(tmp, "share");
            collDir.mkdirs();
            writeBytes(new File(collDir, "pic.jpg"), new byte[] {1});
            File uniq = GuestShare.uniqueTarget(collDir, "pic.jpg");
            if (!"pic (1).jpg".equals(uniq.getName()))
                throw new AssertionError("Expected pic (1).jpg, got " + uniq.getName());

            // Linked folder media sync helpers
            if (!GuestShare.isSupportedGalleryMedia("IMG_1234.HEIC", "application/octet-stream"))
                throw new AssertionError("HEIC image should be supported for gallery sync");
            if (!GuestShare.isSupportedGalleryMedia("VID_001.mp4", "video/mp4"))
                throw new AssertionError("MP4 video should be supported for gallery sync");
            if (GuestShare.isSupportedGalleryMedia("notes.pdf", "application/pdf"))
                throw new AssertionError("PDF should not be synced to gallery");
            if (!GuestShare.isHiddenOrCacheDir(".thumbnails") || !GuestShare.isHiddenOrCacheDir("Android"))
                throw new AssertionError("Hidden/Android cache directories should be skipped");
            if (GuestShare.isHiddenOrCacheDir("Camera"))
                throw new AssertionError("Camera directory should be traversed");
            String k1 = GuestShare.mediaSyncKey("auth", "doc1", 1024, 5000);
            String k2 = GuestShare.mediaSyncKey("auth", "doc1", 2048, 5000);
            if (k1.equals(k2))
                throw new AssertionError("Different file sizes should yield distinct sync keys");

            System.out.println("FirmwareArchive & GuestShare OK");
        } finally {
            deleteTree(tmp);
        }
    }

    private static void writeBytes(File f, byte[] data) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
    }

    private static void deleteTree(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteTree(c);
        }
        f.delete();
    }
}
