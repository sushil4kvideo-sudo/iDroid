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
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * Keeps the iDroid app process, Kernel/GPU host children, and host bridges alive while the user
 * switches apps or closes MainActivity, preventing OS restarts and allowing instant reopen to the
 * iOS Home Screen.
 */
public final class GuestService extends Service {
    private static final String TAG = "iDroid";
    private static final String CHANNEL = "guest";
    private static final int NOTIFICATION_ID = 2;

    static final String ACTION_START = "dev.idroid.panel.guest.START";
    static final String ACTION_REFRESH = "dev.idroid.panel.guest.REFRESH";
    static final String ACTION_STOP = "dev.idroid.panel.guest.STOP";

    private PowerManager.WakeLock wakeLock;

    static void startIfEnabled(Context c) {
        if (!PerformanceProfile.keepAlive(c)) {
            stop(c);
            return;
        }
        try {
            c.startForegroundService(new Intent(c, GuestService.class).setAction(ACTION_START));
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot start background keep-alive service", e);
        }
    }

    static void refreshPower(Context c) {
        if (!PerformanceProfile.keepAlive(c)) {
            stop(c);
            return;
        }
        if (!Kernel.hasRunningKernel()) return;
        try {
            c.startService(new Intent(c, GuestService.class).setAction(ACTION_REFRESH));
        } catch (RuntimeException ignored) { }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, GuestService.class));
        } catch (RuntimeException ignored) { }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            releaseWakeLock();
            new Thread(Kernel::shutdown, "guest-stop").start();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!PerformanceProfile.keepAlive(this)) {
            releaseWakeLock();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID, buildNotification());
        updateWakeLock();
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Keep the guest running when the user closes MainActivity from Recents.
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void updateWakeLock() {
        boolean wantFullPower = PerformanceProfile.current(this) == PerformanceProfile.Mode.FULL_POWER;
        if (!wantFullPower) {
            releaseWakeLock();
            return;
        }
        if (wakeLock == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:guest");
                wakeLock.setReferenceCounted(false);
            }
        }
        if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, getString(R.string.guest_service_channel), NotificationManager.IMPORTANCE_LOW));
        }
        PendingIntent openHome = PendingIntent.getActivity(
                this, 0,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                                | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopIntent = PendingIntent.getService(
                this, 1,
                new Intent(this, GuestService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(getString(R.string.guest_service_title))
                .setContentText(getString(R.string.guest_service_body))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openHome)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                        getString(R.string.guest_service_stop), stopIntent).build())
                .build();
    }
}
