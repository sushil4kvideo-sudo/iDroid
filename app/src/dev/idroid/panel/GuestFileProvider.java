// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Read-only ContentProvider exposing user photos, videos, downloads, and documents inside
 * the guest root to Android's offline share sheet (Bluetooth, Quick Share, Gallery, Files)
 * without requiring broad Android storage permissions. Not exported; URI grants are scoped
 * per shared item.
 */
public final class GuestFileProvider extends ContentProvider {
    static String authority(Context c) {
        return c.getPackageName() + ".files";
    }

    static Uri uriFor(Context c, Device device, File guestFile, File guestUserBase) throws IOException {
        String baseCanon = guestUserBase.getCanonicalPath();
        String fileCanon = guestFile.getCanonicalPath();
        if (!fileCanon.startsWith(baseCanon + File.separator)) {
            throw new SecurityException("Outside guest user directory");
        }
        String rel = fileCanon.substring(baseCanon.length() + 1);
        Uri.Builder b = new Uri.Builder().scheme("content").authority(authority(c))
                .appendPath(device.name());
        for (String seg : rel.split("/")) {
            if (!seg.isEmpty()) b.appendPath(seg);
        }
        return b.build();
    }

    static File guestUserBase(Context c, Device d) {
        File root = new File(d.home(c), "root");
        return d == Device.MAC ? new File(root, "Users/darwin") : new File(root, "private/var/mobile");
    }

    static String mimeTypeForName(String name) {
        if (name == null) return "application/octet-stream";
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 && dot + 1 < name.length()
                ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        if (ext.isEmpty()) return "application/octet-stream";
        switch (ext) {
            case "heic": return "image/heic";
            case "heif": return "image/heif";
            case "jpg":
            case "jpeg": return "image/jpeg";
            case "png": return "image/png";
            case "webp": return "image/webp";
            case "gif": return "image/gif";
            case "dng": return "image/x-adobe-dng";
            case "mov": return "video/quicktime";
            case "mp4":
            case "m4v": return "video/mp4";
            case "3gp": return "video/3gpp";
            case "m4a": return "audio/mp4";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "pdf": return "application/pdf";
            case "txt":
            case "log":
            case "md": return "text/plain";
            case "json": return "application/json";
            case "zip": return "application/zip";
            default:
                String detected = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                return detected != null ? detected : "application/octet-stream";
        }
    }

    private File resolveFile(Uri uri) throws FileNotFoundException {
        Context c = getContext();
        if (c == null) throw new FileNotFoundException("No context");
        List<String> segs = uri.getPathSegments();
        if (segs == null || segs.size() < 2) throw new FileNotFoundException(String.valueOf(uri));
        Device d;
        try {
            d = Device.valueOf(segs.get(0));
        } catch (IllegalArgumentException e) {
            throw new FileNotFoundException("Unknown device");
        }
        File base = guestUserBase(c, d);
        File cur = base;
        for (int i = 1; i < segs.size(); i++) {
            String s = segs.get(i);
            if (s.isEmpty() || ".".equals(s) || "..".equals(s) || s.contains("/") || s.contains("\\")) {
                throw new FileNotFoundException("Invalid segment");
            }
            cur = new File(cur, s);
        }
        try {
            if (Files.isSymbolicLink(cur.toPath())) throw new FileNotFoundException("Symlink refused");
            String baseCanon = base.getCanonicalPath();
            String targetCanon = cur.getCanonicalPath();
            if (!targetCanon.startsWith(baseCanon + File.separator) || !cur.isFile()) {
                throw new FileNotFoundException(String.valueOf(uri));
            }
            return cur;
        } catch (IOException e) {
            throw new FileNotFoundException(String.valueOf(uri));
        }
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        try {
            return mimeTypeForName(resolveFile(uri).getName());
        } catch (FileNotFoundException e) {
            return "application/octet-stream";
        }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("Read-only access: " + uri);
        return ParcelFileDescriptor.open(resolveFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        File f;
        try {
            f = resolveFile(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        if (projection == null) {
            projection = new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, MediaStore.MediaColumns.MIME_TYPE};
        }
        List<String> cols = new ArrayList<>();
        List<Object> vals = new ArrayList<>();
        for (String col : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) {
                cols.add(col);
                vals.add(f.getName());
            } else if (OpenableColumns.SIZE.equals(col)) {
                cols.add(col);
                vals.add(f.length());
            } else if (MediaStore.MediaColumns.MIME_TYPE.equals(col)) {
                cols.add(col);
                vals.add(mimeTypeForName(f.getName()));
            }
        }
        MatrixCursor mc = new MatrixCursor(cols.toArray(new String[0]), 1);
        mc.addRow(vals.toArray());
        return mc;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
