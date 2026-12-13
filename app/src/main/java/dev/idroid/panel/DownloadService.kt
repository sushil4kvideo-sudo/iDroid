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
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * The firmware's download, archive export/import, and install in a foreground service.
 */
class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    private val update: Runnable = object : Runnable {
        override fun run() {
            if (running == null) return
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION, notification())
            main.postDelayed(this, 1000)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (PAUSE == action) {
            if (localRun || importRun || exportRun) {
                cancelled = true
                installing?.stop()
                running?.stop()
                return START_NOT_STICKY
            }
            if (installing != null) return START_NOT_STICKY
            val r = running
            if (r != null) r.stop() else stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION, notification())
        if (running != null) return START_NOT_STICKY

        val d = FirmwareDownload(this)
        val device = Device.current(this)
        val uri = intent?.data
        val installAfter = intent != null && intent.getBooleanExtra(EXTRA_INSTALL_AFTER, true)
        val forceReinstall = intent != null && intent.getBooleanExtra(EXTRA_FORCE_REINSTALL, false)

        running = d
        cancelled = false
        FirmwareArchive.exportStatus.error = null
        FirmwareArchive.importStatus.error = null
        if (ACTION_EXPORT != action) FirmwareArchive.exportStatus.ok = false

        val isImport = ACTION_IMPORT == action || (START == action && uri != null)
        val isExport = ACTION_EXPORT == action
        val isDownloadAndExport = ACTION_DOWNLOAD_AND_EXPORT == action

        localRun = false
        importRun = isImport
        exportRun = isExport

        wake = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:download")
            ?.also { it.acquire() }
        @Suppress("DEPRECATION")
        wifi = getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iDroid:download")
            ?.also { if (!isImport && !isExport) it.acquire() }

        Thread({
            try {
                when {
                    isImport && uri != null -> runImport(device, uri, installAfter, forceReinstall)
                    isExport && uri != null -> runExport(device, uri)
                    isDownloadAndExport && uri != null -> runDownloadAndExport(d, device, uri)
                    else -> {
                        if (!FirmwareDownload.downloaded(this)) d.run()
                        else FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE
                        if (!cancelled &&
                            FirmwareDownload.status.phase == FirmwareDownload.Phase.DONE &&
                            (forceReinstall || !Kernel.hasFirmware(this))
                        ) {
                            installing = FirmwareInstall(this).also { it.run() }
                        }
                    }
                }
            } finally {
                main.post {
                    running = null
                    installing = null
                    localRun = false
                    importRun = false
                    exportRun = false
                    FirmwareArchive.exportStatus.running = false
                    FirmwareArchive.importStatus.running = false
                    wake?.let { if (it.isHeld) it.release() }
                    wifi?.let { if (it.isHeld) it.release() }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }, "firmware download").start()
        main.postDelayed(update, 1000)
        return START_NOT_STICKY
    }

    private fun runImport(device: Device, uri: Uri, installAfter: Boolean, forceReinstall: Boolean) {
        FirmwareArchive.importStatus.running = true
        FirmwareArchive.importStatus.done = 0L
        FirmwareArchive.importStatus.total = device.downloadTotal()
        FirmwareArchive.importStatus.error = null
        try {
            val fileSize = queryStatSize(uri)
            if (fileSize == device.ipswSize && (installAfter || forceReinstall)) {
                importRun = false
                localRun = true
                FirmwareArchive.importStatus.running = false
                val inst = FirmwareInstall(this, uri).also { installing = it }
                if (!cancelled && (forceReinstall || !Kernel.hasFirmware(this))) inst.run()
                return
            }
            val spec = FirmwareArchive.inspectUri(this, device, uri)
            if (spec.fullOriginalIpsw && (installAfter || forceReinstall) && !Setup.storageOk(this)) {
                importRun = false
                localRun = true
                FirmwareArchive.importStatus.running = false
                val inst = FirmwareInstall(this, uri).also { installing = it }
                if (!cancelled && (forceReinstall || !Kernel.hasFirmware(this))) inst.run()
                return
            }
            val free = Setup.freeStorage(this)
            val needed = maxOf(0L, spec.totalBytes - FirmwareDownload.have(this)) + (256L shl 20)
            if (!File(Kernel.home(this), "setup-ignore-space").exists() && free < needed) {
                throw IOException(getString(R.string.firmware_no_space))
            }
            FirmwareArchive.importFromUri(this, device, uri) { cancelled }
            if (!cancelled) {
                FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE
                FirmwareDownload.status.done = FirmwareDownload.total(this)
                FirmwareArchive.importStatus.running = false
                importRun = false
                if (forceReinstall || (installAfter && !Kernel.hasFirmware(this))) {
                    installing = FirmwareInstall(this).also { it.run() }
                } else {
                    toast(getString(R.string.firmware_import_done))
                }
            }
        } catch (_: FirmwareArchive.CancelledException) {
            FirmwareArchive.importStatus.running = false
        } catch (e: IOException) {
            Log.e(TAG, "OS import failed", e)
            FirmwareArchive.importStatus.error = e.message
            FirmwareInstall.status.error = e.message
            toast(getString(R.string.firmware_import_failed, e.message ?: ""))
        } catch (e: RuntimeException) {
            Log.e(TAG, "OS import failed", e)
            FirmwareArchive.importStatus.error = e.message
            FirmwareInstall.status.error = e.message
            toast(getString(R.string.firmware_import_failed, e.message ?: ""))
        } finally {
            FirmwareArchive.importStatus.running = false
        }
    }

    private fun runExport(device: Device, dst: Uri) {
        FirmwareArchive.exportStatus.running = true
        FirmwareArchive.exportStatus.ok = false
        FirmwareArchive.exportStatus.error = null
        try {
            FirmwareArchive.exportToUri(this, device, dst) { cancelled }
            FirmwareArchive.exportStatus.ok = true
            toast(getString(R.string.firmware_export_done))
        } catch (_: FirmwareArchive.CancelledException) {
            deleteQuietly(dst)
        } catch (e: IOException) {
            Log.e(TAG, "OS export failed", e)
            deleteQuietly(dst)
            FirmwareArchive.exportStatus.error = e.message
            toast(getString(R.string.firmware_export_failed, e.message ?: ""))
        } catch (e: RuntimeException) {
            Log.e(TAG, "OS export failed", e)
            deleteQuietly(dst)
            FirmwareArchive.exportStatus.error = e.message
            toast(getString(R.string.firmware_export_failed, e.message ?: ""))
        } finally {
            FirmwareArchive.exportStatus.running = false
        }
    }

    private fun runDownloadAndExport(d: FirmwareDownload, device: Device, dst: Uri) {
        val cleanupAfter = Kernel.hasFirmware(this) && !PerformanceProfile.keepDownloadedOs(this)
        if (!FirmwareArchive.hasCompleteImages(this, device)) {
            d.run()
            if (cancelled || FirmwareDownload.status.phase != FirmwareDownload.Phase.DONE) {
                if (FirmwareDownload.status.phase == FirmwareDownload.Phase.FAILED) {
                    FirmwareArchive.exportStatus.error = FirmwareDownload.status.error
                    toast(getString(R.string.firmware_export_failed, FirmwareDownload.status.error ?: ""))
                }
                deleteQuietly(dst)
                return
            }
        }
        exportRun = true
        runExport(device, dst)
        if (cleanupAfter && FirmwareArchive.exportStatus.ok) {
            val dir = File(device.home(this), "firmware")
            for (i in 1 until device.members.size) {
                val name = device.members[i]
                val f = File(dir, name.substring(name.lastIndexOf('/') + 1))
                f.delete()
                File("${f.path}.key").delete()
            }
        }
    }

    private fun queryStatSize(uri: Uri): Long = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
    } catch (_: IOException) {
        -1L
    } catch (_: SecurityException) {
        -1L
    }

    private fun deleteQuietly(uri: Uri) {
        try {
            DocumentsContract.deleteDocument(contentResolver, uri)
        } catch (_: RuntimeException) {
        } catch (_: FileNotFoundException) {
        }
    }

    private fun toast(msg: String) {
        main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val s = FirmwareDownload.status
        val install = installing != null
        val title: String
        var text: String
        val permille: Int
        when {
            exportRun -> {
                val ex = FirmwareArchive.exportStatus
                val total = maxOf(1L, if (ex.total > 0) ex.total else FirmwareArchive.exportTotalBytes(this, Device.current(this)))
                permille = minOf(1000L, ex.done * 1000L / total).toInt()
                title = getString(R.string.firmware_export_running)
                text = getString(R.string.firmware_progress, Setup.bytes(ex.done), Setup.bytes(total))
            }
            importRun -> {
                val im = FirmwareArchive.importStatus
                val total = maxOf(1L, if (im.total > 0) im.total else FirmwareDownload.total(this))
                permille = minOf(1000L, im.done * 1000L / total).toInt()
                title = getString(R.string.firmware_import_running)
                text = getString(R.string.firmware_progress, Setup.bytes(im.done), Setup.bytes(total))
            }
            install -> {
                val i = FirmwareInstall.status
                permille = (i.done * 1000 / FirmwareInstall.total()).toInt()
                title = Device.current(this).words(getString(R.string.notification_title_install)).toString()
                text = "${SetupActivity.installStep(this)} · ${permille / 10} %"
                if (i.rate > 0) {
                    text += " · ${getString(R.string.time_left, Setup.duration(this, ((FirmwareInstall.total() - i.done) / i.rate).toLong()))}"
                }
            }
            else -> {
                permille = (s.done * 1000 / FirmwareDownload.total(this)).toInt()
                title = Device.current(this).words(getString(R.string.notification_title)).toString()
                text = getString(R.string.firmware_progress, Setup.bytes(s.done), Setup.bytes(FirmwareDownload.total(this)))
                if (s.phase == FirmwareDownload.Phase.DOWNLOADING && s.speed > 0) {
                    text += " · ${getString(
                        R.string.firmware_speed,
                        Setup.bytes(s.speed.toLong()),
                        Setup.duration(this, ((FirmwareDownload.total(this) - s.done) / s.speed).toLong())
                    )}"
                }
            }
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val pause = PendingIntent.getService(
            this, 1,
            Intent(this, DownloadService::class.java).setAction(PAUSE),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(1000, permille, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (!install || localRun) {
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                    getString(if (importRun || exportRun || localRun) R.string.local_cancel else R.string.firmware_pause),
                    pause
                ).build()
            )
        }
        return b.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "iDroid"
        const val START = "dev.idroid.panel.download.START"
        const val PAUSE = "dev.idroid.panel.download.PAUSE"
        const val ACTION_IMPORT = "dev.idroid.panel.download.IMPORT"
        const val ACTION_EXPORT = "dev.idroid.panel.download.EXPORT"
        const val ACTION_DOWNLOAD_AND_EXPORT = "dev.idroid.panel.download.DOWNLOAD_AND_EXPORT"

        private const val EXTRA_INSTALL_AFTER = "install_after"
        private const val EXTRA_FORCE_REINSTALL = "force_reinstall"
        private const val CHANNEL = "download"
        private const val NOTIFICATION = 1

        @Volatile
        private var running: FirmwareDownload? = null
        @Volatile
        private var installing: FirmwareInstall? = null
        @Volatile
        private var localRun = false
        @Volatile
        private var importRun = false
        @Volatile
        private var exportRun = false
        @Volatile
        private var cancelled = false

        @JvmStatic
        fun localRunning(): Boolean = localRun

        @JvmStatic
        fun importing(): Boolean = importRun

        @JvmStatic
        fun exporting(): Boolean = exportRun

        @JvmStatic
        fun startLocal(c: Context, uri: Uri) = startImport(c, uri, installAfter = true, forceReinstall = false)

        @JvmStatic
        fun startImport(c: Context, uri: Uri, installAfter: Boolean, forceReinstall: Boolean) {
            c.startForegroundService(
                Intent(c, DownloadService::class.java)
                    .setAction(ACTION_IMPORT)
                    .setData(uri)
                    .putExtra(EXTRA_INSTALL_AFTER, installAfter)
                    .putExtra(EXTRA_FORCE_REINSTALL, forceReinstall)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        }

        @JvmStatic
        fun startExport(c: Context, dst: Uri) {
            c.startForegroundService(
                Intent(c, DownloadService::class.java)
                    .setAction(ACTION_EXPORT)
                    .setData(dst)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            )
        }

        @JvmStatic
        fun startDownloadAndExport(c: Context, dst: Uri) {
            c.startForegroundService(
                Intent(c, DownloadService::class.java)
                    .setAction(ACTION_DOWNLOAD_AND_EXPORT)
                    .setData(dst)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            )
        }

        @JvmStatic
        fun start(c: Context) {
            c.startForegroundService(Intent(c, DownloadService::class.java).setAction(START))
        }

        @JvmStatic
        fun pause(c: Context) {
            c.startService(Intent(c, DownloadService::class.java).setAction(PAUSE))
        }

        @JvmStatic
        fun running(): Boolean = running != null

        @JvmStatic
        fun installing(): Boolean = installing != null
    }
}
