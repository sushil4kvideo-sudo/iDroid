// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Unpacks IPA Payload/ entries into the iOS inbox and signals idroid-installd via .wake FIFO.
 */
object Installer {
    private const val TAG = "iDroid"
    const val ACTION = "dev.idroid.panel.INSTALL"
    private val worker = Executors.newSingleThreadExecutor()

    @JvmStatic
    fun displayName(c: Context, u: Uri): String? {
        if ("file" == u.scheme) return u.lastPathSegment
        try {
            c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
                if (cur.moveToFirst() && !cur.isNull(0)) return cur.getString(0)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "no name for $u", e)
        }
        return null
    }

    @JvmStatic
    fun recover(c: Context) {
        val device = Device.current(c)
        if (!device.ios()) return
        val home = device.home(c)
        worker.execute {
            try {
                InstallJobs(home).recover()
            } catch (e: IOException) {
                Log.w(TAG, "Cannot recover IPA jobs", e)
            }
        }
    }

    @JvmStatic
    fun handle(activity: Activity, intent: Intent?) {
        val clip = intent?.clipData
        if (intent == null || ACTION != intent.action || clip == null) return
        val app = activity.applicationContext
        val device = Device.current(app)
        if (!device.ios()) return
        val home = device.home(app)
        worker.execute {
            try {
                val store = InstallJobs(home)
                try {
                    store.recover()
                } catch (e: IOException) {
                    Log.w(TAG, "Cannot recover earlier IPA jobs", e)
                }
                val queue = LinkedHashMap<InstallJobs.Job, Uri>()
                for (i in 0 until clip.itemCount) {
                    val u = clip.getItemAt(i).uri ?: continue
                    val name = displayName(app, u)
                    val j = InstallJobs.Job(InstallJobs.newId(), name ?: u.lastPathSegment.toString())
                    try {
                        store.save(j, "queued", "")
                        queue[j] = u
                    } catch (e: IOException) {
                        Log.e(TAG, "Cannot queue IPA", e)
                        toast(app, app.getString(R.string.ipa_status_error))
                    } catch (e: RuntimeException) {
                        Log.e(TAG, "Cannot queue IPA", e)
                        toast(app, app.getString(R.string.ipa_status_error))
                    }
                }
                for ((job, uri) in queue) {
                    try {
                        install(app, store, job, uri)
                    } catch (e: IOException) {
                        Log.e(TAG, "Cannot save IPA result", e)
                        toast(app, app.getString(R.string.ipa_status_error))
                    } catch (e: RuntimeException) {
                        Log.e(TAG, "Cannot save IPA result", e)
                        toast(app, app.getString(R.string.ipa_status_error))
                    }
                }
                store.recover()
            } catch (e: IOException) {
                Log.e(TAG, "IPA queue unavailable", e)
                toast(app, app.getString(R.string.ipa_status_error))
            } catch (e: RuntimeException) {
                Log.e(TAG, "IPA queue unavailable", e)
                toast(app, app.getString(R.string.ipa_status_error))
            }
        }
        InstallHistory.show()
    }

    @Throws(IOException::class)
    private fun install(c: Context, store: InstallJobs, job: InstallJobs.Job, uri: Uri) {
        val inbox = store.inbox
        val part = File(inbox, "${job.id}.part")
        var staging: File? = null
        var failure: String? = null
        try {
            if (!inbox.isDirectory && !inbox.mkdirs()) throw IOException("Cannot create inbox")
            val size = size(c, uri)
            val free = StatFs(inbox.path).availableBytes
            if (size > free / 2) {
                val need = if (size > Long.MAX_VALUE / 2) Long.MAX_VALUE else size * 2
                failure = c.getString(R.string.ipa_no_space, Setup.bytes(need), Setup.bytes(free))
            } else {
                store.save(job, "unpacking", "")
                if (!part.mkdir()) throw IOException("Cannot create staging directory")
                staging = part
                val found = unpack(c, uri, part, store, job)
                if (found != 0) {
                    failure = c.getString(if (found < 0) R.string.ipa_not_zip else R.string.ipa_no_payload, job.name)
                } else {
                    store.save(job, "waiting", "")
                    if (!part.renameTo(File(inbox, job.id))) throw IOException("Cannot publish IPA")
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Cannot unpack IPA", e)
            failure = c.getString(R.string.ipa_read_failed, job.name) +
                if (e.message != null) " ${e.message}" else ""
        } catch (e: RuntimeException) {
            Log.e(TAG, "Cannot unpack IPA", e)
            failure = c.getString(R.string.ipa_read_failed, job.name) +
                if (e.message != null) " ${e.message}" else ""
        }
        if (failure != null) store.fail(job, staging, failure)
        else wake(File(inbox, ".wake"))
    }

    @JvmStatic
    fun installClip(context: Context) {
        val c = context.applicationContext
        worker.execute {
            val inbox = InstallJobs(Device.PHONE.home(c)).inbox
            val entry = File(inbox, InstallJobs.newId())
            val stage = File("${entry.path}.part")
            try {
                if (GuestFiles.copy(c, "assets/clip/", stage) < 2 || !stage.renameTo(entry)) {
                    throw IOException("Could not stage Clip")
                }
                wake(File(inbox, ".wake"))
                toast(c, c.getString(R.string.clip_pending))
            } catch (_: IOException) {
                InstallJobs.deletePart(stage)
                toast(c, c.getString(R.string.clip_failed))
            }
        }
    }

    @Throws(IOException::class)
    private fun unpack(c: Context, uri: Uri, to: File, store: InstallJobs, job: InstallJobs.Job): Int {
        val raw = c.contentResolver.openInputStream(uri) ?: throw IOException("no stream")
        raw.use { input ->
            val zip = ZipInputStream(BufferedInputStream(input, 1 shl 16))
            var any = false
            var payload = false
            var last = SystemClock.elapsedRealtime()
            val buf = ByteArray(1 shl 16)
            while (true) {
                val e: ZipEntry = zip.nextEntry ?: break
                any = true
                val f = InstallJobs.payloadFile(to, e.name) ?: continue
                payload = true
                if (e.isDirectory) {
                    f.mkdirs()
                    continue
                }
                f.parentFile?.mkdirs()
                FileOutputStream(f).use { out ->
                    while (true) {
                        val n = zip.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        job.bytes += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= 350) {
                            store.save(job, "unpacking", "")
                            last = now
                        }
                    }
                }
            }
            return if (!any) -1 else if (payload) 0 else 1
        }
    }

    private fun size(c: Context, u: Uri): Long {
        try {
            c.contentResolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cur ->
                if (cur.moveToFirst() && !cur.isNull(0)) return cur.getLong(0)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "no size for $u", e)
        }
        return -1L
    }

    private fun wake(fifo: File) {
        signal(fifo, '\n'.code.toByte())
    }

    @JvmStatic
    fun signalWake(fifo: File, command: Byte): Boolean = signal(fifo, command)

    @JvmStatic
    fun quickAction(c: Context, command: Byte): Boolean =
        signal(File(Device.PHONE.home(c), "quick-actions.fifo"), command)

    private fun signal(fifo: File, command: Byte): Boolean = try {
        val fd = Os.open(fifo.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW, 0)
        try {
            OsConstants.S_ISFIFO(Os.fstat(fd).st_mode) && Os.write(fd, byteArrayOf(command), 0, 1) == 1
        } finally {
            Os.close(fd)
        }
    } catch (e: ErrnoException) {
        Log.i(TAG, "Guest FIFO unavailable: ${e.message}")
        false
    } catch (e: IOException) {
        Log.i(TAG, "Guest FIFO unavailable: ${e.message}")
        false
    }

    private fun toast(c: Context, text: String) {
        Log.w(TAG, text)
        Handler(Looper.getMainLooper()).post { Toast.makeText(c, text, Toast.LENGTH_LONG).show() }
    }
}
