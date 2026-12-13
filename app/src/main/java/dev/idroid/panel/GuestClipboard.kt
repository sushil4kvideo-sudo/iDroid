// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.widget.Toast
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.SecureRandom
import java.util.zip.ZipFile

/** User-initiated text transfers only. Never reads a URI, listens or runs in the background. */
object GuestClipboard {
    private val ui = Handler(Looper.getMainLooper())
    private var busy = false
    private var expiresAt = 0L
    private var pending: ((MainActivity) -> Unit)? = null
    private val expire = Runnable {
        pending = null
        busy = false
    }
    private const val HEADER = 9
    private const val LIMIT = 4096

    @JvmStatic
    fun hasHelper(c: Context): Boolean {
        val base = "assets/clip/Payload/Clip.app/"
        return try {
            ZipFile(c.applicationInfo.sourceDir).use { apk ->
                for (file in arrayOf("Clip", "Info.plist")) {
                    val entry = apk.getEntry(base + file)
                    if (entry == null || entry.size <= 0) return false
                }
                true
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun whenFocused(action: (MainActivity) -> Unit) {
        expiresAt = SystemClock.elapsedRealtime() + 15000
        pending = action
        ui.postDelayed(expire, 15000)
    }

    @JvmStatic
    fun onPanelFocus(panel: MainActivity) {
        val action = pending ?: return
        if (panel.isFinishing || panel.isDestroyed) return
        pending = null
        ui.removeCallbacks(expire)
        if (SystemClock.elapsedRealtime() >= expiresAt) {
            busy = false
            return
        }
        action(panel)
    }

    @JvmStatic
    fun copy(a: Activity, toGuest: Boolean) {
        if (busy) return
        busy = true
        if (toGuest) {
            transfer(a, true)
            return
        }
        whenFocused { panel -> transfer(panel, false) }
        if (a is MainActivity) {
            if (a.hasWindowFocus()) onPanelFocus(a)
        } else {
            a.startActivity(
                Intent(a, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            )
        }
    }

    private fun transfer(a: Activity, toGuest: Boolean) {
        val manager = a.getSystemService(ClipboardManager::class.java)
        var content: CharSequence? = null
        if (toGuest) {
            val clip = manager?.primaryClip
            if (clip != null && clip.itemCount > 0) content = clip.getItemAt(0).text
            if (content.isNullOrEmpty()) {
                busy = false
                Toast.makeText(a, R.string.clip_failed, Toast.LENGTH_SHORT).show()
                return
            }
        }
        val text = content?.toString() ?: ""
        Thread({
            val reply = ByteArray(LIMIT)
            val count = try {
                launch(a, text, reply)
            } catch (_: IOException) {
                0
            } catch (_: ErrnoException) {
                0
            }
            ui.post {
                if (!toGuest && count > HEADER) {
                    whenFocused { panel ->
                        panel.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText("iOS", String(reply, HEADER, count - HEADER, StandardCharsets.UTF_8))
                        )
                        busy = false
                        Toast.makeText(panel, R.string.clip_ok, Toast.LENGTH_SHORT).show()
                    }
                    if (a.hasWindowFocus() && a is MainActivity) onPanelFocus(a)
                    return@post
                }
                busy = false
                if (a.isDestroyed || a.isFinishing || !a.hasWindowFocus()) return@post
                Toast.makeText(
                    a,
                    when {
                        count < 0 -> R.string.clip_long
                        count == 0 -> R.string.clip_failed
                        else -> R.string.clip_ok
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
        }, "Clipboard transfer").start()
    }

    @Throws(IOException::class, ErrnoException::class)
    private fun launch(a: Activity, text: String, reply: ByteArray): Int {
        if (text.toByteArray(StandardCharsets.UTF_8).size > LIMIT - HEADER) return -1
        val home = Device.PHONE.home(a)
        val inbox = InstallJobs(home).inbox
        val wake = pipe(inbox, ".wake", OsConstants.O_WRONLY)
        try {
            Os.write(wake, byteArrayOf('C'.code.toByte()), 0, 1)
        } finally {
            Os.close(wake)
        }
        val apps = File(home, "root/private/var/mobile/Containers/Data/Application").canonicalFile
        val end = SystemClock.elapsedRealtime() + 12000
        while (SystemClock.elapsedRealtime() < end) {
            SystemClock.sleep(240)
            if (a.isDestroyed || a.isFinishing) return 0
            val containers = apps.listFiles() ?: return 0
            for (container in containers) {
                val dir = File(container, "Library/Caches")
                if (!File(dir, "idroid-clip-in").exists()) continue
                if (dir != dir.canonicalFile) continue
                val metadata = File(container, ".com.apple.mobile_container_manager.metadata.plist")
                if (!metadata.isFile || metadata.length() > 65536 || metadata != metadata.canonicalFile) continue
                if (!String(Files.readAllBytes(metadata.toPath()), StandardCharsets.ISO_8859_1).contains("dev.idroid.clip")) {
                    continue
                }
                try {
                    val n = exchange(dir, text, reply)
                    if (n != -2) return n
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.ENXIO && e.errno != OsConstants.ENOENT) throw e
                }
            }
        }
        return 0
    }

    @Throws(ErrnoException::class, IOException::class)
    private fun pipe(dir: File, name: String, mode: Int): FileDescriptor {
        val fd = Os.open(
            File(dir, name).path,
            mode or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,
            0
        )
        if (OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) return fd
        Os.close(fd)
        throw IOException()
    }

    @Throws(IOException::class, ErrnoException::class)
    private fun exchange(dir: File, text: String, reply: ByteArray): Int {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > LIMIT - HEADER) return -1
        val token = SecureRandom().nextLong()
        val packet = ByteBuffer.allocate(HEADER + bytes.size)
            .put((if (bytes.isEmpty()) 'R' else 'W').code.toByte())
            .putLong(token)
            .put(bytes)
            .array()
        val input = pipe(dir, "idroid-clip-out", OsConstants.O_RDONLY)
        try {
            val output = pipe(dir, "idroid-clip-in", OsConstants.O_WRONLY)
            try {
                if (Os.write(output, packet, 0, packet.size) != packet.size) return 0
            } finally {
                Os.close(output)
            }
            val deadline = SystemClock.elapsedRealtime() + 15000
            while (SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(40)
                try {
                    val n = Os.read(input, reply, 0, reply.size)
                    if (n >= HEADER && ByteBuffer.wrap(reply).getLong(1) == token) {
                        return when (reply[0].toInt()) {
                            1 -> n
                            2 -> -1
                            3 -> -2
                            else -> 0
                        }
                    }
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.EAGAIN) throw e
                }
            }
            return 0
        } finally {
            Os.close(input)
        }
    }
}
