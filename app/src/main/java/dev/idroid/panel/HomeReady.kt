// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.os.FileObserver
import java.io.File

/**
 * Watches /private/var/idroid/home-ready to notify PanelView when SpringBoard is up.
 */
class HomeReady(c: Context, private val onReadyChanged: (Boolean) -> Unit) {
    private val app: Context = c.applicationContext
    private val dir: File = dir(c)
    private var observer: FileObserver? = null
    private var mediaSynced = false

    @Suppress("DEPRECATION")
    @Synchronized
    fun start() {
        stop()
        dir.mkdirs()
        observer = object : FileObserver(dir.path, MOVED_TO or CLOSE_WRITE or CREATE) {
            override fun onEvent(event: Int, path: String?) {
                if (NAME == path) check()
            }
        }.also { it.startWatching() }
        check()
    }

    @Synchronized
    fun stop() {
        observer?.stopWatching()
        observer = null
    }

    private fun check() {
        val ready = File(dir, NAME).exists()
        onReadyChanged(ready)
        if (ready && !mediaSynced) {
            mediaSynced = true
            val d = Device.current(app)
            GuestShare.syncLinkedFoldersAsync(app, d)
            if (d.ios()) {
                val mediaInbox = File(GuestFileProvider.guestUserBase(app, d), "Media/iDroidMediaInbox")
                val queued = mediaInbox.list()
                if (queued != null && queued.isNotEmpty()) {
                    Installer.signalWake(File(InstallJobs(d.home(app)).inbox, ".wake"), 'M'.code.toByte())
                }
            }
        }
    }

    companion object {
        private const val NAME = "home-ready"

        private fun dir(c: Context): File = File(Kernel.home(c), "root/private/var/idroid")

        @JvmStatic
        fun forget(c: Context) {
            File(dir(c), NAME).delete()
        }

        @JvmStatic
        fun isSince(c: Context, ms: Long): Boolean {
            val at = File(dir(c), NAME).lastModified()
            val age = System.currentTimeMillis() - at
            return at != 0L && (age >= ms || age < 0)
        }
    }
}
