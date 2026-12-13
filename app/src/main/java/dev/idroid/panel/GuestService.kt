// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Keeps the iDroid app process, Kernel/GPU host children, and host bridges alive while the user
 * switches apps or closes MainActivity.
 */
class GuestService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (ACTION_STOP == action) {
            releaseWakeLock()
            Thread({ Kernel.shutdown() }, "guest-stop").start()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!PerformanceProfile.keepAlive(this)) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        updateWakeLock()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateWakeLock() {
        val wantFullPower = PerformanceProfile.current(this) == PerformanceProfile.Mode.FULL_POWER
        if (!wantFullPower) {
            releaseWakeLock()
            return
        }
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:guest").apply {
                    setReferenceCounted(false)
                }
            }
        }
        wakeLock?.let { if (!it.isHeld) it.acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun buildNotification(): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.guest_service_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val openHome = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            ),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GuestService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.guest_service_title))
            .setContentText(getString(R.string.guest_service_body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openHome)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                    getString(R.string.guest_service_stop),
                    stopIntent
                ).build()
            )
            .build()
    }

    companion object {
        private const val TAG = "iDroid"
        private const val CHANNEL = "guest"
        private const val NOTIFICATION_ID = 2

        const val ACTION_START = "dev.idroid.panel.guest.START"
        const val ACTION_REFRESH = "dev.idroid.panel.guest.REFRESH"
        const val ACTION_STOP = "dev.idroid.panel.guest.STOP"

        @JvmStatic
        fun startIfEnabled(c: Context) {
            if (!PerformanceProfile.keepAlive(c)) {
                stop(c)
                return
            }
            try {
                c.startForegroundService(Intent(c, GuestService::class.java).setAction(ACTION_START))
            } catch (e: RuntimeException) {
                Log.w(TAG, "Cannot start background keep-alive service", e)
            }
        }

        @JvmStatic
        fun refreshPower(c: Context) {
            if (!PerformanceProfile.keepAlive(c)) {
                stop(c)
                return
            }
            if (!Kernel.hasRunningKernel()) return
            try {
                c.startService(Intent(c, GuestService::class.java).setAction(ACTION_REFRESH))
            } catch (_: RuntimeException) {
            }
        }

        @JvmStatic
        fun stop(c: Context) {
            try {
                c.stopService(Intent(c, GuestService::class.java))
            } catch (_: RuntimeException) {
            }
        }
    }
}
