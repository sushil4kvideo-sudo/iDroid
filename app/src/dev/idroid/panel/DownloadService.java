// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;

/**
 * The firmware's download (FirmwareDownload), archive export/import (FirmwareArchive),
 * and install (FirmwareInstall), in the foreground with a notification, so that they
 * go on while the user is elsewhere and the screen is off: they take a while.
 */
public final class DownloadService extends Service {
    private static final String TAG = "iDroid";
    static final String START = "dev.idroid.panel.download.START";
    static final String PAUSE = "dev.idroid.panel.download.PAUSE";
    static final String ACTION_IMPORT = "dev.idroid.panel.download.IMPORT";
    static final String ACTION_EXPORT = "dev.idroid.panel.download.EXPORT";
    static final String ACTION_DOWNLOAD_AND_EXPORT = "dev.idroid.panel.download.DOWNLOAD_AND_EXPORT";

    private static final String EXTRA_INSTALL_AFTER = "install_after";
    private static final String EXTRA_FORCE_REINSTALL = "force_reinstall";
    private static final String CHANNEL = "download";
    private static final int NOTIFICATION = 1;

    private static FirmwareDownload running;  // main thread; non-null for any background firmware job
    private static volatile FirmwareInstall installing;
    private static volatile boolean localRun;
    private static volatile boolean importRun;
    private static volatile boolean exportRun;
    private static volatile boolean cancelled;

    static boolean localRunning() { return localRun; }
    static boolean importing() { return importRun; }
    static boolean exporting() { return exportRun; }

    static void startLocal(Context c, Uri uri) {
        startImport(c, uri, true, false);
    }

    static void startImport(Context c, Uri uri, boolean installAfter, boolean forceReinstall) {
        c.startForegroundService(new Intent(c, DownloadService.class)
                .setAction(ACTION_IMPORT)
                .setData(uri)
                .putExtra(EXTRA_INSTALL_AFTER, installAfter)
                .putExtra(EXTRA_FORCE_REINSTALL, forceReinstall)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    static void startExport(Context c, Uri dst) {
        c.startForegroundService(new Intent(c, DownloadService.class)
                .setAction(ACTION_EXPORT)
                .setData(dst)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
    }

    static void startDownloadAndExport(Context c, Uri dst) {
        c.startForegroundService(new Intent(c, DownloadService.class)
                .setAction(ACTION_DOWNLOAD_AND_EXPORT)
                .setData(dst)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, DownloadService.class).setAction(START));
    }

    static void pause(Context c) {
        c.startService(new Intent(c, DownloadService.class).setAction(PAUSE));
    }

    static boolean running() {
        return running != null;
    }

    static boolean installing() {
        return installing != null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (PAUSE.equals(action)) {
            if (localRun || importRun || exportRun) {
                cancelled = true;
                if (installing != null) installing.stop();
                if (running != null) running.stop();
                return START_NOT_STICKY;
            }
            if (installing != null) return START_NOT_STICKY;  // it would start over: it goes on
            if (running != null) running.stop();
            else stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION, notification());
        if (running != null) return START_NOT_STICKY;

        final FirmwareDownload d = new FirmwareDownload(this);
        final Device device = Device.current(this);
        final Uri uri = intent == null ? null : intent.getData();
        final boolean installAfter = intent != null && intent.getBooleanExtra(EXTRA_INSTALL_AFTER, true);
        final boolean forceReinstall = intent != null && intent.getBooleanExtra(EXTRA_FORCE_REINSTALL, false);

        running = d;
        cancelled = false;
        FirmwareArchive.exportStatus.error = null;
        FirmwareArchive.importStatus.error = null;
        if (!ACTION_EXPORT.equals(action)) FirmwareArchive.exportStatus.ok = false;

        boolean isImport = ACTION_IMPORT.equals(action) || (START.equals(action) && uri != null);
        boolean isExport = ACTION_EXPORT.equals(action);
        boolean isDownloadAndExport = ACTION_DOWNLOAD_AND_EXPORT.equals(action);

        localRun = false;
        importRun = isImport;
        exportRun = isExport;

        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:download");
        wake.acquire();
        wifi = getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iDroid:download");
        if (!isImport && !isExport) wifi.acquire();

        new Thread(() -> {
            try {
                if (isImport && uri != null) {
                    runImport(d, device, uri, installAfter, forceReinstall);
                } else if (isExport && uri != null) {
                    runExport(device, uri);
                } else if (isDownloadAndExport && uri != null) {
                    runDownloadAndExport(d, device, uri);
                } else {
                    if (!FirmwareDownload.downloaded(this)) d.run();
                    else FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE;
                    if (!cancelled && FirmwareDownload.status.phase == FirmwareDownload.Phase.DONE
                            && (forceReinstall || !Kernel.hasFirmware(this))) {
                        installing = new FirmwareInstall(this);
                        installing.run();
                    }
                }
            } finally {
                main.post(() -> {
                    running = null;
                    installing = null;
                    localRun = false;
                    importRun = false;
                    exportRun = false;
                    FirmwareArchive.exportStatus.running = false;
                    FirmwareArchive.importStatus.running = false;
                    if (wake.isHeld()) wake.release();
                    if (wifi.isHeld()) wifi.release();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                });
            }
        }, "firmware download").start();
        main.postDelayed(update, 1000);
        return START_NOT_STICKY;
    }

    private void runImport(FirmwareDownload d, Device device, Uri uri, boolean installAfter, boolean forceReinstall) {
        FirmwareArchive.importStatus.running = true;
        FirmwareArchive.importStatus.done = 0;
        FirmwareArchive.importStatus.total = device.downloadTotal();
        FirmwareArchive.importStatus.error = null;
        try {
            long fileSize = queryStatSize(uri);
            if (fileSize == device.ipswSize && (installAfter || forceReinstall)) {
                importRun = false;
                localRun = true;
                FirmwareArchive.importStatus.running = false;
                installing = new FirmwareInstall(this, uri);
                if (!cancelled && (forceReinstall || !Kernel.hasFirmware(this))) installing.run();
                return;
            }
            FirmwareArchive.Spec spec = FirmwareArchive.inspectUri(this, device, uri);
            if (spec.fullOriginalIpsw && (installAfter || forceReinstall) && !Setup.storageOk(this)) {
                importRun = false;
                localRun = true;
                FirmwareArchive.importStatus.running = false;
                installing = new FirmwareInstall(this, uri);
                if (!cancelled && (forceReinstall || !Kernel.hasFirmware(this))) installing.run();
                return;
            }
            long free = Setup.freeStorage(this);
            long needed = Math.max(0L, spec.totalBytes - FirmwareDownload.have(this)) + (256L << 20);
            if (!new File(Kernel.home(this), "setup-ignore-space").exists() && free < needed) {
                throw new IOException(getString(R.string.firmware_no_space));
            }
            FirmwareArchive.importFromUri(this, device, uri, () -> cancelled);
            if (!cancelled) {
                FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE;
                FirmwareDownload.status.done = FirmwareDownload.total(this);
                FirmwareArchive.importStatus.running = false;
                importRun = false;
                if (forceReinstall || (installAfter && !Kernel.hasFirmware(this))) {
                    installing = new FirmwareInstall(this);
                    installing.run();
                } else {
                    toast(getString(R.string.firmware_import_done));
                }
            }
        } catch (FirmwareArchive.CancelledException ignored) {
            FirmwareArchive.importStatus.running = false;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "OS import failed", e);
            FirmwareArchive.importStatus.error = e.getMessage();
            FirmwareInstall.status.error = e.getMessage();
            toast(getString(R.string.firmware_import_failed, e.getMessage()));
        } finally {
            FirmwareArchive.importStatus.running = false;
        }
    }

    private void runExport(Device device, Uri dst) {
        FirmwareArchive.exportStatus.running = true;
        FirmwareArchive.exportStatus.ok = false;
        FirmwareArchive.exportStatus.error = null;
        try {
            FirmwareArchive.exportToUri(this, device, dst, () -> cancelled);
            FirmwareArchive.exportStatus.ok = true;
            toast(getString(R.string.firmware_export_done));
        } catch (FirmwareArchive.CancelledException ignored) {
            deleteQuietly(dst);
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "OS export failed", e);
            deleteQuietly(dst);
            FirmwareArchive.exportStatus.error = e.getMessage();
            toast(getString(R.string.firmware_export_failed, e.getMessage()));
        } finally {
            FirmwareArchive.exportStatus.running = false;
        }
    }

    private void runDownloadAndExport(FirmwareDownload d, Device device, Uri dst) {
        boolean cleanupAfter = Kernel.hasFirmware(this) && !PerformanceProfile.keepDownloadedOs(this);
        if (!FirmwareArchive.hasCompleteImages(this, device)) {
            d.run();
            if (cancelled || FirmwareDownload.status.phase != FirmwareDownload.Phase.DONE) {
                if (FirmwareDownload.status.phase == FirmwareDownload.Phase.FAILED) {
                    FirmwareArchive.exportStatus.error = FirmwareDownload.status.error;
                    toast(getString(R.string.firmware_export_failed, FirmwareDownload.status.error));
                }
                deleteQuietly(dst);
                return;
            }
        }
        exportRun = true;
        runExport(device, dst);
        if (cleanupAfter && FirmwareArchive.exportStatus.ok) {
            File dir = new File(device.home(this), "firmware");
            for (int i = 1; i < device.members.length; i++) {
                String name = device.members[i];
                File f = new File(dir, name.substring(name.lastIndexOf('/') + 1));
                f.delete();
                new File(f.getPath() + ".key").delete();
            }
        }
    }

    private long queryStatSize(Uri uri) {
        try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
            return pfd != null ? pfd.getStatSize() : -1L;
        } catch (IOException | SecurityException e) {
            return -1L;
        }
    }

    private void deleteQuietly(Uri uri) {
        try {
            android.provider.DocumentsContract.deleteDocument(getContentResolver(), uri);
        } catch (RuntimeException | java.io.FileNotFoundException ignored) { }
    }

    private void toast(String msg) {
        main.post(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }

    private final Runnable update = new Runnable() {
        @Override
        public void run() {
            if (running == null) return;
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification());
            main.postDelayed(this, 1000);
        }
    };

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW));
        FirmwareDownload.Status s = FirmwareDownload.status;
        boolean install = installing != null;
        String title;
        String text;
        int permille;
        if (exportRun) {
            FirmwareArchive.ExportStatus ex = FirmwareArchive.exportStatus;
            long total = Math.max(1L, ex.total > 0 ? ex.total : FirmwareArchive.exportTotalBytes(this, Device.current(this)));
            permille = (int) Math.min(1000L, ex.done * 1000L / total);
            title = getString(R.string.firmware_export_running);
            text = getString(R.string.firmware_progress, Setup.bytes(ex.done), Setup.bytes(total));
        } else if (importRun) {
            FirmwareArchive.ImportStatus im = FirmwareArchive.importStatus;
            long total = Math.max(1L, im.total > 0 ? im.total : FirmwareDownload.total(this));
            permille = (int) Math.min(1000L, im.done * 1000L / total);
            title = getString(R.string.firmware_import_running);
            text = getString(R.string.firmware_progress, Setup.bytes(im.done), Setup.bytes(total));
        } else if (install) {
            FirmwareInstall.Status i = FirmwareInstall.status;
            permille = (int) (i.done * 1000 / FirmwareInstall.total());
            title = Device.current(this).words(getString(R.string.notification_title_install)).toString();
            text = SetupActivity.installStep(this) + " · " + permille / 10 + " %";
            if (i.rate > 0)
                text += " · " + getString(R.string.time_left, Setup.duration(this, (long) ((FirmwareInstall.total() - i.done) / i.rate)));
        } else {
            permille = (int) (s.done * 1000 / FirmwareDownload.total(this));
            title = Device.current(this).words(getString(R.string.notification_title)).toString();
            text = getString(R.string.firmware_progress, Setup.bytes(s.done), Setup.bytes(FirmwareDownload.total(this)));
            if (s.phase == FirmwareDownload.Phase.DOWNLOADING && s.speed > 0)
                text += " · " + getString(R.string.firmware_speed, Setup.bytes((long) s.speed),
                        Setup.duration(this, (long) ((FirmwareDownload.total(this) - s.done) / s.speed)));
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, SetupActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pause = PendingIntent.getService(this, 1,
                new Intent(this, DownloadService.class).setAction(PAUSE), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(text)
                .setProgress(1000, permille, false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open);
        if (!install || localRun)
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                    getString((importRun || exportRun || localRun) ? R.string.local_cancel : R.string.firmware_pause),
                    pause).build());
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
