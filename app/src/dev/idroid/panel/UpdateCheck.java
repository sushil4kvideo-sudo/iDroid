// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class UpdateCheck {
    static final String REPO = "sushil4kvideo-sudo/iDroid";
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases?per_page=100";
    private static final String PREFIX = "apk-build-";
    private static final String APK_ASSET = "idroid.apk";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final String PREFS = "update", SKIPPED = "skipped", LATER = "later-version", LATER_UNTIL = "later-until";
    private static final long LATER_FOR = 24 * 3600 * 1000L;
    private static boolean launched;
    private static Release pending;
    private static java.lang.ref.WeakReference<Activity> showOn = new java.lang.ref.WeakReference<>(null);

    static final class Release {
        final long code;
        final String version, notes, download, page;
        Release(long code, String notes, String download, String page) {
            this.code = code;
            this.version = Long.toString(code);
            this.notes = notes;
            this.download = download;
            this.page = page;
        }
        String fileName() { return "iDroid-build-" + code + ".apk"; }
    }

    interface Result { void done(Release newer, String error); }
    private UpdateCheck() {}

    static void onLaunch(Activity a) {
        showOn = new java.lang.ref.WeakReference<>(a);
        if (launched) { showPending(); return; }
        launched = true;
        Context app = a.getApplicationContext();
        check(app, (newer, error) -> {
            if (newer == null) return;
            SharedPreferences p = prefs(app);
            if (newer.version.equals(p.getString(SKIPPED, null))) return;
            if (newer.version.equals(p.getString(LATER, null))
                    && System.currentTimeMillis() < p.getLong(LATER_UNTIL, 0)) return;
            pending = newer;
            showPending();
        });
    }

    private static void showPending() {
        Activity a = showOn.get();
        if (pending != null && a != null && !a.isFinishing() && !a.isDestroyed()) offer(a, pending, true);
    }

    static void check(Context c, Result result) {
        long installed = currentVersionCode(c);
        boolean chinese = Locale.getDefault().getLanguage().equals("zh");
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Release newer = null;
            String error = null;
            try {
                Release latest = fetch(chinese);
                if (latest != null && latest.code > installed) newer = latest;
            } catch (Exception e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            final Release r = newer;
            final String err = error;
            main.post(() -> result.done(r, err));
        }, "update-check").start();
    }

    static void offer(Activity a, Release r, boolean atLaunch) {
        TextView notes = new TextView(a);
        notes.setText(r.notes.isEmpty() ? a.getString(R.string.update_no_notes) : r.notes);
        notes.setTextSize(14);
        notes.setTextIsSelectable(true);
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        notes.setPadding(pad, pad / 2, pad, 0);
        ScrollView scroll = new ScrollView(a);
        scroll.addView(notes);
        AlertDialog.Builder b = new AlertDialog.Builder(a, R.style.Idroid_Dialog)
                .setTitle(a.getString(R.string.update_title, r.version, currentVersion(a)))
                .setView(scroll)
                .setPositiveButton(R.string.update_download, (d, w) -> {
                    if (atLaunch) pending = null;
                    downloadAndInstall(a, r);
                });
        if (atLaunch) {
            b.setOnCancelListener(d -> pending = null);
            b.setNegativeButton(R.string.update_later, (d, w) -> {
                pending = null;
                prefs(a).edit().putString(LATER, r.version)
                        .putLong(LATER_UNTIL, System.currentTimeMillis() + LATER_FOR).apply();
            });
            b.setNeutralButton(R.string.update_skip, (d, w) -> {
                pending = null;
                prefs(a).edit().putString(SKIPPED, r.version).apply();
            });
        } else {
            b.setNegativeButton(R.string.update_later, null);
            b.setNeutralButton(R.string.update_page, (d, w) -> open(a, r.page));
        }
        b.show();
    }

    static String currentVersion(Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return v == null ? "0" : v;
        } catch (PackageManager.NameNotFoundException e) { return "0"; }
    }

    private static long currentVersionCode(Context c) {
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return android.os.Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
        } catch (PackageManager.NameNotFoundException e) { return 0; }
    }

    static void open(Context c, String url) {
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Toast.makeText(c, url, Toast.LENGTH_LONG).show();
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static Release fetch(boolean chinese) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(API).openConnection();
        h.setConnectTimeout(15000);
        h.setReadTimeout(20000);
        h.setRequestProperty("Accept", "application/vnd.github+json");
        h.setRequestProperty("User-Agent", "iDroid-Updater");
        try {
            int status = h.getResponseCode();
            if (status != 200) throw new java.io.IOException("GitHub release check failed: HTTP " + status);
            JSONArray list = new JSONArray(read(h.getInputStream()));
            Release latest = null;
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null || item.optBoolean("draft", false)) continue;
                String tag = item.optString("tag_name", "");
                if (!tag.startsWith(PREFIX)) continue;
                long code;
                try { code = Long.parseLong(tag.substring(PREFIX.length())); }
                catch (NumberFormatException e) { continue; }
                String url = "";
                JSONArray assets = item.optJSONArray("assets");
                for (int j = 0; assets != null && j < assets.length(); j++) {
                    JSONObject asset = assets.optJSONObject(j);
                    if (asset != null && APK_ASSET.equalsIgnoreCase(asset.optString("name", ""))) {
                        url = asset.optString("browser_download_url", "");
                        break;
                    }
                }
                if (url.isEmpty() || (latest != null && code <= latest.code)) continue;
                String page = item.optString("html_url", "https://github.com/" + REPO + "/releases");
                latest = new Release(code, notes(item.optString("body", ""), chinese), url, page);
            }
            return latest;
        } finally { h.disconnect(); }
    }

    private static void downloadAndInstall(Activity activity, Release release) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Context app = activity.getApplicationContext();
        ProgressDialog progress = new ProgressDialog(activity);
        progress.setMessage(activity.getString(R.string.update_downloading));
        progress.setIndeterminate(true);
        progress.setCancelable(false);
        progress.show();
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            File apk = null;
            String error = null;
            try {
                apk = findCached(app, release);
                if (apk == null) {
                    File target = apkFile(app, release);
                    if (target.exists() && !target.delete()) throw new java.io.IOException("Cannot remove invalid cached APK");
                    download(release.download, target);
                    if (!validForInstall(app, release, target))
                        throw new java.io.IOException("APK package, version or signing certificate does not match this installation");
                    apk = target;
                }
            } catch (Exception e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            final File ready = apk;
            final String failure = error;
            main.post(() -> {
                if (progress.isShowing()) progress.dismiss();
                if (failure != null || ready == null) {
                    Toast.makeText(app, app.getString(R.string.update_download_failed,
                            failure == null ? "Unknown error" : failure), Toast.LENGTH_LONG).show();
                } else {
                    install(app, ready);
                }
            });
        }, "update-download").start();
    }

    private static File apkFile(Context c, Release r) {
        File root = c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (root == null) root = new File(c.getFilesDir(), "downloads");
        File dir = new File(root, "updates");
        if (!dir.isDirectory()) dir.mkdirs();
        return new File(dir, r.fileName());
    }

    private static File findCached(Context c, Release r) {
        File f = apkFile(c, r);
        return validForInstall(c, r, f) ? f : null;
    }

    private static void download(String url, File target) throws Exception {
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs()))
            throw new java.io.IOException("Cannot create update download directory");
        File part = new File(target.getAbsolutePath() + ".part");
        long have = part.isFile() ? part.length() : 0;
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        try {
            h.setInstanceFollowRedirects(true);
            h.setConnectTimeout(20000);
            h.setReadTimeout(60000);
            h.setRequestProperty("Accept", APK_MIME);
            h.setRequestProperty("User-Agent", "iDroid-Updater");
            if (have > 0) h.setRequestProperty("Range", "bytes=" + have + "-");
            int status = h.getResponseCode();
            boolean append = have > 0 && status == HttpURLConnection.HTTP_PARTIAL;
            if (status != HttpURLConnection.HTTP_OK && status != HttpURLConnection.HTTP_PARTIAL)
                throw new java.io.IOException("APK download failed: HTTP " + status);
            try (InputStream in = h.getInputStream(); FileOutputStream out = new FileOutputStream(part, append)) {
                byte[] buf = new byte[32768];
                for (int n; (n = in.read(buf)) != -1;) if (n > 0) out.write(buf, 0, n);
                out.getFD().sync();
            }
            if (!isApk(part)) throw new java.io.IOException("Downloaded file is not a complete APK");
            move(part, target);
        } finally { h.disconnect(); }
    }

    private static void move(File from, File to) throws java.io.IOException {
        if (to.exists() && !to.delete()) throw new java.io.IOException("Cannot replace cached APK");
        if (!from.renameTo(to)) {
            try (FileInputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
                byte[] buf = new byte[32768];
                for (int n; (n = in.read(buf)) != -1;) if (n > 0) out.write(buf, 0, n);
                out.getFD().sync();
            }
            from.delete();
        }
    }

    private static boolean isApk(File f) {
        if (f == null || !f.isFile() || f.length() < 2) return false;
        try (InputStream in = new FileInputStream(f)) { return in.read() == 'P' && in.read() == 'K'; }
        catch (Exception e) { return false; }
    }

    @SuppressWarnings("deprecation")
    private static boolean validForInstall(Context c, Release r, File f) {
        if (!isApk(f)) return false;
        PackageManager pm = c.getPackageManager();
        PackageInfo apk = pm.getPackageArchiveInfo(f.getAbsolutePath(), PackageManager.GET_SIGNATURES);
        if (apk == null || !c.getPackageName().equals(apk.packageName) || (long) apk.versionCode != r.code)
            return false;
        if (r.code <= currentVersionCode(c)) return false;
        try {
            PackageInfo installed = pm.getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES);
            return sameSignatures(installed.signatures, apk.signatures);
        } catch (PackageManager.NameNotFoundException e) { return false; }
    }

    private static boolean sameSignatures(Signature[] a, Signature[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return false;
        Set<String> x = new HashSet<>(), y = new HashSet<>();
        for (Signature s : a) if (s != null) x.add(s.toCharsString());
        for (Signature s : b) if (s != null) y.add(s.toCharsString());
        return !x.isEmpty() && x.equals(y);
    }

    private static void install(Context c, File apk) {
        if (android.os.Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
            try {
                c.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + c.getPackageName())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                Toast.makeText(c, R.string.update_permission_hint, Toast.LENGTH_LONG).show();
            } catch (RuntimeException e) {
                Toast.makeText(c, c.getString(R.string.update_download_failed, e.getMessage()), Toast.LENGTH_LONG).show();
            }
            return;
        }
        Uri uri = Uri.parse("content://" + c.getPackageName() + ".updateprovider/apk/" + Uri.encode(apk.getName()));
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, APK_MIME);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("iDroid update", uri));
        try { c.startActivity(intent); }
        catch (RuntimeException e) {
            Toast.makeText(c, c.getString(R.string.update_download_failed,
                    e.getMessage() == null ? "Installer could not be opened" : e.getMessage()), Toast.LENGTH_LONG).show();
        }
    }

    private static String read(InputStream input) throws java.io.IOException {
        try (InputStream in = input) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0;) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    static String notes(String body, boolean chinese) {
        body = body.replace("\r\n", "\n");
        String[] halves = body.split("\n---+\n");
        String part = halves[0];
        if (halves.length > 1) for (String h : halves) if (hasHan(h) == chinese) { part = h; break; }
        StringBuilder out = new StringBuilder();
        for (String line : part.split("\n")) {
            String s = line.trim();
            if (s.matches("> ?\\[![A-Z]+\\]")) continue;
            s = s.replaceFirst("^>\\s?", "").replaceFirst("^#{1,6}\\s+", "")
                    .replaceFirst("^[-*]\\s+", "• ")
                    .replaceAll("\\[([^\\]]+)\\]\\([^)]+\\)", "$1")
                    .replace("**", "").replaceAll("\\x60", "");
            if (s.isEmpty() && (out.length() == 0 || out.toString().endsWith("\n\n"))) continue;
            out.append(s).append('\n');
        }
        return out.toString().trim();
    }

    private static boolean hasHan(String s) {
        for (int i = 0; i < s.length(); i++)
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) return true;
        return false;
    }
}
