// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Direct offline bridge for photos, videos, and files between Android and iOS/iPadOS/macOS
 * without requiring internet or broad storage permissions.
 *
 * <ul>
 *   <li>iOS → Android: scans guest Photos (DCIM), Downloads, Files app storage, and app Documents;
 *       saves via MediaStore (API 29+) or SAF Document creation, and shares via {@link GuestFileProvider}.</li>
 *   <li>Android → iOS: copies selected or shared media/files directly into iOS Downloads,
 *       Files app ("On My iPhone/iPad → From Android"), and Media/iDroidMediaInbox (waking
 *       {@code idroid-installd} to import photos &amp; videos straight into the iOS Photos library).</li>
 * </ul>
 */
final class GuestShare {
    private static final String TAG = "iDroid";
    private static final int MAX_SCAN_DEPTH = 6;
    private static final int MAX_ITEMS = 600;
    private static final String ANDROID_FOLDER_NAME = "From Android";
    private static final String MEDIA_INBOX_REL = "Media/iDroidMediaInbox";
    private static final String PREFS = "guest_share_prefs";
    private static final String KEY_TREE_URIS = "linked_photo_trees";
    private static final String KEY_SYNCED_MEDIA = "synced_media_keys";
    private static final int MAX_TREE_DEPTH = 4;
    private static final int MAX_SYNC_PER_RUN = 150;
    private static final Object SYNC_LOCK = new Object();

    enum Category { ALL, MEDIA, FILES }

    static final class Item {
        final File file;
        final String name;
        final String sourceLabel;
        final String mime;
        final long size;
        final long modified;
        final boolean isImage;
        final boolean isVideo;
        final boolean isMedia;
        final Uri shareUri;

        Item(File file, String sourceLabel, String mime, Uri shareUri) {
            this.file = file;
            this.name = file.getName();
            this.sourceLabel = sourceLabel;
            this.mime = mime;
            this.size = file.length();
            this.modified = file.lastModified();
            this.isImage = mime.startsWith("image/");
            this.isVideo = mime.startsWith("video/");
            this.isMedia = isImage || isVideo;
            this.shareUri = shareUri;
        }
    }

    static final class SendResult {
        final int totalSaved;
        final int mediaQueued;

        SendResult(int totalSaved, int mediaQueued) {
            this.totalSaved = totalSaved;
            this.mediaQueued = mediaQueued;
        }
    }

    private GuestShare() { }

    // ---- Scanning guest files (iOS -> Android) ----

    static List<Item> listGuestItems(Context c, Device device) {
        File userBase = GuestFileProvider.guestUserBase(c, device);
        if (!userBase.isDirectory()) return Collections.emptyList();
        String baseCanon;
        try {
            baseCanon = userBase.getCanonicalPath();
        } catch (IOException e) {
            return Collections.emptyList();
        }
        List<Item> items = new ArrayList<>();
        Set<String> seenPaths = new HashSet<>();

        if (device == Device.MAC) {
            scanRoot(c, device, userBase, baseCanon, new File(userBase, "Pictures"), "Pictures", items, seenPaths);
            scanRoot(c, device, userBase, baseCanon, new File(userBase, "Downloads"), "Downloads", items, seenPaths);
            scanRoot(c, device, userBase, baseCanon, new File(userBase, "Documents"), "Documents", items, seenPaths);
            scanRoot(c, device, userBase, baseCanon, new File(userBase, "Desktop"), "Desktop", items, seenPaths);
        } else {
            scanRoot(c, device, userBase, baseCanon, new File(userBase, "Media/DCIM"), "Photos", items, seenPaths);
            scanRoot(c, device, userBase, baseCanon, new File(userBase, "Media/Downloads"), "Downloads", items, seenPaths);
            scanRoot(c, device, userBase, baseCanon, new File(userBase, "Media/iDroidShared"), "Shared", items, seenPaths);

            File appGroups = new File(userBase, "Containers/Shared/AppGroup");
            File[] groups = appGroups.listFiles();
            if (groups != null) {
                for (File g : groups) {
                    File fp = new File(g, "File Provider Storage");
                    if (fp.isDirectory()) {
                        scanRoot(c, device, userBase, baseCanon, fp, "Files app", items, seenPaths);
                    }
                }
            }
            File appData = new File(userBase, "Containers/Data/Application");
            File[] apps = appData.listFiles();
            if (apps != null) {
                for (File app : apps) {
                    File docs = new File(app, "Documents");
                    if (docs.isDirectory()) {
                        scanRoot(c, device, userBase, baseCanon, docs, "App Files", items, seenPaths);
                    }
                }
            }
        }

        Collections.sort(items, (a, b) -> Long.compare(b.modified, a.modified));
        return items;
    }

    private static void scanRoot(Context c, Device device, File userBase, String baseCanon, File dir,
                                 String label, List<Item> out, Set<String> seenPaths) {
        if (!dir.isDirectory() || out.size() >= MAX_ITEMS) return;
        walk(c, device, userBase, baseCanon, dir, label, 0, out, seenPaths);
    }

    private static void walk(Context c, Device device, File userBase, String baseCanon, File dir,
                             String label, int depth, List<Item> out, Set<String> seenPaths) {
        if (depth > MAX_SCAN_DEPTH || out.size() >= MAX_ITEMS) return;
        if (Files.isSymbolicLink(dir.toPath())) return;
        String canonDir;
        try {
            canonDir = dir.getCanonicalPath();
            if (!canonDir.startsWith(baseCanon)) return;
        } catch (IOException e) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File f : children) {
            if (out.size() >= MAX_ITEMS) return;
            String name = f.getName();
            if (name.startsWith(".") || Files.isSymbolicLink(f.toPath())) continue;
            if (f.isDirectory()) {
                if ("Inbox".equals(name) && depth == 0) continue;
                walk(c, device, userBase, baseCanon, f, label, depth + 1, out, seenPaths);
            } else if (f.isFile() && f.length() > 0 && !isIgnoredSystemFile(name)) {
                try {
                    String canon = f.getCanonicalPath();
                    if (!canon.startsWith(baseCanon + File.separator) || !seenPaths.add(canon)) continue;
                    String mime = GuestFileProvider.mimeTypeForName(name);
                    Uri uri = GuestFileProvider.uriFor(c, device, f, userBase);
                    out.add(new Item(f, label, mime, uri));
                } catch (IOException | SecurityException ignored) { }
            }
        }
    }

    static boolean isIgnoredSystemFile(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        return low.startsWith(".") || low.endsWith(".part") || low.endsWith(".tmp") || low.endsWith(".lock")
                || low.endsWith(".plist") || low.endsWith(".sqlite") || low.endsWith(".sqlite-shm")
                || low.endsWith(".sqlite-wal") || low.endsWith(".db") || low.endsWith(".aae")
                || low.endsWith(".thm") || low.endsWith(".bplist") || "thumbs.db".equals(low);
    }

    // ---- Thumbnails ----

    static Bitmap loadThumbnail(Item item, int targetPx) {
        if (item == null || !item.isMedia) return null;
        try {
            if (item.isImage) {
                if (Build.VERSION.SDK_INT >= 28) {
                    ImageDecoder.Source src = ImageDecoder.createSource(item.file);
                    return ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                        int w = info.getSize().getWidth();
                        int h = info.getSize().getHeight();
                        int max = Math.max(w, h);
                        if (max > targetPx && targetPx > 0) {
                            float ratio = (float) targetPx / max;
                            decoder.setTargetSize(Math.max(1, Math.round(w * ratio)),
                                    Math.max(1, Math.round(h * ratio)));
                        }
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    });
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(item.file.getPath(), opts);
                int max = Math.max(opts.outWidth, opts.outHeight);
                int sample = 1;
                while (max / sample > targetPx * 2 && sample < 32) sample *= 2;
                opts.inJustDecodeBounds = false;
                opts.inSampleSize = sample;
                return BitmapFactory.decodeFile(item.file.getPath(), opts);
            } else if (item.isVideo) {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(item.file.getPath());
                    if (Build.VERSION.SDK_INT >= 27) {
                        Bitmap b = mmr.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                targetPx, targetPx);
                        if (b != null) return b;
                    }
                    return mmr.getFrameAtTime(-1L);
                } finally {
                    try { mmr.release(); } catch (IOException ignored) { }
                }
            }
        } catch (RuntimeException | IOException e) {
            Log.d(TAG, "Thumbnail decode skipped for " + item.name + ": " + e.getMessage());
        }
        return null;
    }

    // ---- Saving & Sharing iOS -> Android ----

    /**
     * Saves {@code item} directly to Android MediaStore (Pictures/iDroid, Movies/iDroid,
     * or Download/iDroid) on API 29+ with zero storage permissions. Returns null on API &lt; 29.
     */
    static Uri saveToAndroidMediaStore(Context c, Item item) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return null;
        Uri collection;
        String relPath;
        if (item.isImage) {
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            relPath = Environment.DIRECTORY_PICTURES + "/iDroid";
        } else if (item.isVideo) {
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            relPath = Environment.DIRECTORY_MOVIES + "/iDroid";
        } else {
            collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            relPath = Environment.DIRECTORY_DOWNLOADS + "/iDroid";
        }

        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, item.name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, item.mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri dest = c.getContentResolver().insert(collection, values);
        if (dest == null) throw new IOException("Cannot create entry in Android storage");
        try (InputStream in = new FileInputStream(item.file);
             OutputStream out = c.getContentResolver().openOutputStream(dest, "w")) {
            if (out == null) throw new IOException("Cannot open Android destination");
            copyStream(in, out);
        } catch (IOException | RuntimeException e) {
            try { c.getContentResolver().delete(dest, null, null); } catch (RuntimeException ignored) { }
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        c.getContentResolver().update(dest, done, null, null);
        return dest;
    }

    static void saveToUri(Context c, Item item, Uri dst) throws IOException {
        try (InputStream in = new FileInputStream(item.file);
             OutputStream out = c.getContentResolver().openOutputStream(dst, "w")) {
            if (out == null) throw new IOException("Cannot open destination");
            copyStream(in, out);
        }
    }

    static void shareOffline(Activity a, List<Item> items) {
        if (items == null || items.isEmpty()) return;
        Intent send;
        if (items.size() == 1) {
            Item item = items.get(0);
            send = new Intent(Intent.ACTION_SEND)
                    .setType(item.mime)
                    .putExtra(Intent.EXTRA_STREAM, item.shareUri)
                    .putExtra(Intent.EXTRA_SUBJECT, item.name)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(item.name, item.shareUri));
        } else {
            boolean allImages = true, allVideos = true;
            ArrayList<Uri> uris = new ArrayList<>(items.size());
            ClipData clip = null;
            for (Item it : items) {
                allImages &= it.isImage;
                allVideos &= it.isVideo;
                uris.add(it.shareUri);
                if (clip == null) clip = ClipData.newRawUri(it.name, it.shareUri);
                else clip.addItem(new ClipData.Item(it.shareUri));
            }
            String type = allImages ? "image/*" : allVideos ? "video/*" : "*/*";
            send = new Intent(Intent.ACTION_SEND_MULTIPLE)
                    .setType(type)
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(clip);
        }
        Intent chooser = Intent.createChooser(send, a.getString(R.string.share_offline_send));
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[] {
                new ComponentName(a, ShareToGuestActivity.class),
                new ComponentName(a, InstallActivity.class)
        });
        a.startActivity(chooser);
    }

    // ---- Sending Android -> iOS ----

    static SendResult sendToGuest(Context c, Device device, List<Uri> uris) throws IOException {
        if (uris == null || uris.isEmpty()) return new SendResult(0, 0);
        if (!device.ios() && device != Device.MAC) {
            throw new IOException(c.getString(R.string.share_no_target_os));
        }
        File userBase = GuestFileProvider.guestUserBase(c, device);
        if (!userBase.isDirectory() && !userBase.mkdirs()) {
            throw new IOException("Target OS storage is not prepared yet");
        }

        if (device == Device.MAC) {
            int saved = 0;
            File downloads = new File(userBase, "Downloads");
            File pictures = new File(userBase, "Pictures/" + ANDROID_FOLDER_NAME);
            downloads.mkdirs();
            pictures.mkdirs();
            for (Uri u : uris) {
                String rawName = resolveDisplayName(c, u);
                String mime = resolveMimeType(c, u, rawName);
                boolean media = mime.startsWith("image/") || mime.startsWith("video/");
                File dir = media ? pictures : downloads;
                writeAtomicFromUri(c, u, uniqueTarget(dir, sanitizeFileName(rawName, mime)));
                saved++;
            }
            return new SendResult(saved, 0);
        }

        File downloadsDir = new File(userBase, "Media/Downloads");
        File filesAppDir = findFilesAppTarget(userBase);
        File mediaInboxDir = new File(userBase, MEDIA_INBOX_REL);
        downloadsDir.mkdirs();
        if (filesAppDir != null) filesAppDir.mkdirs();
        mediaInboxDir.mkdirs();

        int saved = 0;
        int mediaQueued = 0;
        for (Uri u : uris) {
            String rawName = resolveDisplayName(c, u);
            String mime = resolveMimeType(c, u, rawName);
            String cleanName = sanitizeFileName(rawName, mime);

            File primaryDst = uniqueTarget(downloadsDir, cleanName);
            writeAtomicFromUri(c, u, primaryDst);
            saved++;

            if (filesAppDir != null) {
                File filesDst = uniqueTarget(filesAppDir, cleanName);
                linkOrCopy(primaryDst, filesDst);
            }
            if (mime.startsWith("image/") || mime.startsWith("video/")) {
                File inboxDst = uniqueTarget(mediaInboxDir, cleanName);
                linkOrCopy(primaryDst, inboxDst);
                mediaQueued++;
            }
        }
        if (mediaQueued > 0) {
            File wakeFifo = new File(new InstallJobs(device.home(c)).inbox, ".wake");
            Installer.signalWake(wakeFifo, (byte) 'M');
        }
        return new SendResult(saved, mediaQueued);
    }

    private static File findFilesAppTarget(File userBase) {
        File appGroups = new File(userBase, "Containers/Shared/AppGroup");
        File[] groups = appGroups.listFiles();
        if (groups == null) return null;
        File best = null;
        for (File g : groups) {
            File fp = new File(g, "File Provider Storage");
            if (fp.isDirectory()) {
                // LocalStorage FileProvider contains "From Android" or non-empty files
                if (new File(fp, "Downloads").isDirectory() || best == null) best = fp;
            }
        }
        return best != null ? new File(best, ANDROID_FOLDER_NAME) : null;
    }

    private static void writeAtomicFromUri(Context c, Uri src, File dst) throws IOException {
        File part = new File(dst.getParentFile(), "." + dst.getName() + ".part");
        try (InputStream in = c.getContentResolver().openInputStream(src)) {
            if (in == null) throw new IOException("Cannot read " + src);
            try (FileOutputStream out = new FileOutputStream(part)) {
                copyStream(in, out);
                out.getFD().sync();
            }
            part.setReadable(true, false);
            if (!part.renameTo(dst)) throw new IOException("Cannot save " + dst.getName());
        } catch (IOException | RuntimeException e) {
            part.delete();
            throw e;
        }
    }

    private static void linkOrCopy(File src, File dst) throws IOException {
        try {
            Os.link(src.getPath(), dst.getPath());
            return;
        } catch (ErrnoException ignored) { }
        File part = new File(dst.getParentFile(), "." + dst.getName() + ".part");
        try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(part)) {
            copyStream(in, out);
            out.getFD().sync();
        } catch (IOException e) {
            part.delete();
            throw e;
        }
        part.setReadable(true, false);
        if (!part.renameTo(dst)) {
            part.delete();
            throw new IOException("Cannot publish " + dst.getName());
        }
    }

    static String resolveDisplayName(Context c, Uri u) {
        if ("file".equals(u.getScheme())) {
            String last = u.getLastPathSegment();
            if (last != null && !last.isEmpty()) return last;
        }
        try (Cursor cur = c.getContentResolver().query(u, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst() && !cur.isNull(0)) {
                String n = cur.getString(0);
                if (n != null && !n.trim().isEmpty()) return n;
            }
        } catch (RuntimeException ignored) { }
        String last = u.getLastPathSegment();
        return last != null && !last.isEmpty() ? last : ("file_" + System.currentTimeMillis());
    }

    static String resolveMimeType(Context c, Uri u, String name) {
        String m = c.getContentResolver().getType(u);
        if (m != null && !m.isEmpty() && !"application/octet-stream".equals(m)) return m;
        return GuestFileProvider.mimeTypeForName(name);
    }

    static String sanitizeFileName(String raw, String mime) {
        String s = raw == null ? "" : raw.replace('/', '_').replace('\\', '_').replace('\0', '_').trim();
        while (s.startsWith(".")) s = s.substring(1);
        if (s.isEmpty() || ".".equals(s) || "..".equals(s)) {
            s = "shared_" + System.currentTimeMillis();
        }
        if (!s.contains(".") && mime != null) {
            String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            if (ext != null && !ext.isEmpty()) s = s + "." + ext;
        }
        if (s.length() > 140) {
            int dot = s.lastIndexOf('.');
            String ext = (dot > 0 && s.length() - dot <= 12) ? s.substring(dot) : "";
            s = s.substring(0, Math.max(1, 140 - ext.length())) + ext;
        }
        return s;
    }

    static File uniqueTarget(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 10000; i++) {
            File cand = new File(dir, base + " (" + i + ")" + ext);
            if (!cand.exists()) return cand;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[256 << 10];
        for (int n; (n = in.read(buf)) > 0; ) {
            out.write(buf, 0, n);
        }
        out.flush();
    }

    // ---- Zero-permission device photo folder sync (Storage Access Framework) ----

    static Intent connectPhotosFolderIntent() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if (Build.VERSION.SDK_INT >= 26) {
            i.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADCIM"));
        }
        return i;
    }

    static boolean addLinkedFolder(Context c, Uri treeUri) {
        if (treeUri == null) return false;
        try {
            c.getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException e) {
            Log.w(TAG, "Cannot persist folder permission for " + treeUri, e);
        }
        android.content.SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Set<String> set = new HashSet<>(prefs.getStringSet(KEY_TREE_URIS, Collections.emptySet()));
        set.add(treeUri.toString());
        prefs.edit().putStringSet(KEY_TREE_URIS, set).apply();
        return true;
    }

    static List<Uri> linkedFolders(Context c) {
        Set<String> raw = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_TREE_URIS, Collections.emptySet());
        List<Uri> out = new ArrayList<>(raw.size());
        for (String s : raw) {
            if (s != null && !s.isEmpty()) out.add(Uri.parse(s));
        }
        return out;
    }

    static void clearLinkedFolders(Context c) {
        for (Uri u : linkedFolders(c)) {
            try {
                c.getContentResolver().releasePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) { }
        }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(KEY_TREE_URIS)
                .remove(KEY_SYNCED_MEDIA)
                .apply();
    }

    static String folderLabel(Uri treeUri) {
        if (treeUri == null) return "Storage";
        String raw = treeUri.getLastPathSegment();
        if (raw == null || raw.isEmpty()) return "Storage";
        int colon = raw.indexOf(':');
        String sub = colon >= 0 && colon + 1 < raw.length() ? raw.substring(colon + 1) : raw;
        return sub.isEmpty() ? "Storage" : sub;
    }

    static boolean isSupportedGalleryMedia(String name, String mime) {
        String resolved = (mime != null && !mime.isEmpty() && !"application/octet-stream".equals(mime))
                ? mime : GuestFileProvider.mimeTypeForName(name);
        return resolved.startsWith("image/") || resolved.startsWith("video/");
    }

    static boolean isHiddenOrCacheDir(String name) {
        return name == null || name.isEmpty() || name.startsWith(".")
                || "Android".equalsIgnoreCase(name)
                || "Thumbnails".equalsIgnoreCase(name);
    }

    static String mediaSyncKey(String authority, String docId, long size, long modified) {
        return (authority == null ? "" : authority) + "|" + (docId == null ? "" : docId) + "|" + size + "|" + modified;
    }

    static void syncLinkedFoldersAsync(Context c, Device device) {
        Context app = c.getApplicationContext();
        if (linkedFolders(app).isEmpty()) return;
        new Thread(() -> {
            try {
                syncLinkedFolders(app, device);
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Folder media sync failed", e);
            }
        }, "guest-photo-sync").start();
    }

    static SendResult syncLinkedFolders(Context c, Device device) throws IOException {
        if (!device.ios() && device != Device.MAC) return new SendResult(0, 0);
        List<Uri> roots = linkedFolders(c);
        if (roots.isEmpty()) return new SendResult(0, 0);
        synchronized (SYNC_LOCK) {
            File userBase = GuestFileProvider.guestUserBase(c, device);
            if (!userBase.isDirectory() && !userBase.mkdirs()) return new SendResult(0, 0);

            android.content.SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            Set<String> synced = new HashSet<>(prefs.getStringSet(KEY_SYNCED_MEDIA, Collections.emptySet()));

            File downloadsDir = device == Device.MAC ? new File(userBase, "Pictures/" + ANDROID_FOLDER_NAME)
                    : new File(userBase, "Media/Downloads");
            File filesAppDir = device == Device.MAC ? null : findFilesAppTarget(userBase);
            File mediaInboxDir = device == Device.MAC ? null : new File(userBase, MEDIA_INBOX_REL);
            downloadsDir.mkdirs();
            if (filesAppDir != null) filesAppDir.mkdirs();
            if (mediaInboxDir != null) mediaInboxDir.mkdirs();

            int saved = 0;
            int mediaQueued = 0;
            for (Uri treeUri : roots) {
                if (saved >= MAX_SYNC_PER_RUN) break;
                String rootDocId;
                try {
                    rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                int[] counts = new int[] {saved, mediaQueued};
                syncTreeDir(c, treeUri, rootDocId, 0, synced, downloadsDir, filesAppDir, mediaInboxDir, counts);
                saved = counts[0];
                mediaQueued = counts[1];
            }

            if (synced.size() > 5000) {
                Set<String> trimmed = new HashSet<>();
                int keep = 0;
                for (String s : synced) {
                    trimmed.add(s);
                    if (++keep >= 4000) break;
                }
                synced = trimmed;
            }
            prefs.edit().putStringSet(KEY_SYNCED_MEDIA, synced).apply();
            if (mediaQueued > 0 && device.ios()) {
                File wakeFifo = new File(new InstallJobs(device.home(c)).inbox, ".wake");
                Installer.signalWake(wakeFifo, (byte) 'M');
            }
            return new SendResult(saved, mediaQueued);
        }
    }

    private static void syncTreeDir(Context c, Uri treeUri, String docId, int depth,
                                    Set<String> synced, File downloadsDir, File filesAppDir,
                                    File mediaInboxDir, int[] counts) {
        if (depth > MAX_TREE_DEPTH || counts[0] >= MAX_SYNC_PER_RUN) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        String[] proj = new String[] {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        try (Cursor cur = c.getContentResolver().query(childrenUri, proj, null, null, null)) {
            if (cur == null) return;
            while (cur.moveToNext() && counts[0] < MAX_SYNC_PER_RUN) {
                String childId = cur.getString(0);
                String name = cur.getString(1);
                String mime = cur.getString(2);
                long size = cur.isNull(3) ? -1L : cur.getLong(3);
                long mod = cur.isNull(4) ? 0L : cur.getLong(4);
                if (childId == null || name == null) continue;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    if (!isHiddenOrCacheDir(name)) {
                        syncTreeDir(c, treeUri, childId, depth + 1, synced, downloadsDir, filesAppDir, mediaInboxDir, counts);
                    }
                    continue;
                }
                if (name.startsWith(".") || size == 0 || !isSupportedGalleryMedia(name, mime)) continue;
                String key = mediaSyncKey(treeUri.getAuthority(), childId, size, mod);
                if (synced.contains(key)) continue;

                Uri itemUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId);
                String resolvedMime = resolveMimeType(c, itemUri, name);
                String cleanName = sanitizeFileName(name, resolvedMime);
                try {
                    File primaryDst = uniqueTarget(downloadsDir, cleanName);
                    writeAtomicFromUri(c, itemUri, primaryDst);
                    counts[0]++;
                    if (filesAppDir != null) {
                        linkOrCopy(primaryDst, uniqueTarget(filesAppDir, cleanName));
                    }
                    if (mediaInboxDir != null) {
                        linkOrCopy(primaryDst, uniqueTarget(mediaInboxDir, cleanName));
                        counts[1]++;
                    }
                    synced.add(key);
                } catch (IOException | SecurityException e) {
                    Log.w(TAG, "Skipped syncing " + name, e);
                }
            }
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "Cannot read linked folder " + treeUri, e);
        }
    }
}
