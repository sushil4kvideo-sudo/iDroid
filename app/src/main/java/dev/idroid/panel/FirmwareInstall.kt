// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process as AndroidProcess
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStreamReader
import java.nio.file.Files
import java.util.UUID

/**
 * The downloaded firmware made into the root iOS boots: libfwprep.so decrypts,
 * unpacks, prepares the shared cache, writes the IOKit registry and makes the Data
 * volume in files/root.new; that becomes files/root when complete.
 */
class FirmwareInstall @JvmOverloads constructor(
    c: Context,
    private val local: Uri? = null
) {
    enum class Phase { IDLE, RUNNING, DONE, FAILED }

    class Status {
        @Volatile @JvmField var phase = Phase.IDLE
        @Volatile @JvmField var step = -1
        @Volatile @JvmField var done = 0L
        @Volatile @JvmField var rate = 0.0
        @Volatile @JvmField var error: String? = null
    }

    private val context: Context = c.applicationContext
    @Volatile
    private var process: Process? = null
    @Volatile
    private var stopped = false

    fun stop() {
        stopped = true
        process?.destroyForcibly()
    }

    /** Runs the install to its end; returns whether the root is in place. */
    fun run(): Boolean {
        val device = Device.current(context)
        val curWeights = device.installWeights
        weights = curWeights
        status.phase = Phase.RUNNING
        status.step = -1
        status.done = 0L
        status.rate = 0.0
        status.error = null
        val home = Kernel.home(context)
        val root = File(home, "root")
        val staging = staging(context)
        val libs = context.applicationInfo.nativeLibraryDir
        var lastError: String? = null
        val socketPath = if (local == null) null else File(home, "ipsw-${UUID.randomUUID().toString().substring(0, 12)}.sock")
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = if (local == null) null else context.contentResolver.openFileDescriptor(local, "r")
            if (local != null && pfd == null) throw IOException("Cannot open local IPSW")
            val cmd = mutableListOf(
                "$libs/libfwprep.so", "install",
                "-firmware", FirmwareDownload.dir(context).path,
                "-root", staging.path,
                "-ikernel", "$libs/libikernel.so",
                "-device", device.model
            )
            if (pfd != null) {
                try {
                    Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_SET)
                } catch (e: ErrnoException) {
                    throw IOException("Select a local, seekable IPSW file", e)
                }
                cmd.add("-local-ipsw")
                cmd.add("-local-ipsw-socket")
                cmd.add(socketPath!!.absolutePath)
            } else if (PerformanceProfile.keepDownloadedOs(context)) {
                cmd.add("-keep")
            }
            val started = ProcessBuilder(cmd)
                .directory(home)
                .redirectError(File(home, "fwprep.log"))
                .start()
            process = started
            if (stopped) started.destroyForcibly()
            if (pfd != null && !stopped) sendFirmwareFd(socketPath!!, pfd, started)
            var base = 0L
            var sampleAt = System.nanoTime()
            var sampleDone = 0L
            var finished = false
            BufferedReader(InputStreamReader(started.inputStream)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    val w = line.split(" ", limit = 3)
                    if (w[0] == "step" && w.size > 1) {
                        if (status.step >= 0) base += curWeights[status.step]
                        status.step = indexOf(w[1])
                        if (w[1] == "done") finished = true
                        status.done = base
                    } else if (w[0] == "progress" && w.size > 2 && status.step >= 0) {
                        val a = w[1].toLong()
                        val t = w[2].split(" ")[0].toLong()
                        val weight = curWeights[status.step]
                        val part = if (status.step <= 1) minOf(a, weight)
                        else if (t > 0) (weight * (a.toDouble() / t)).toLong() else 0L
                        status.done = base + part
                    } else if (w[0] == "error") {
                        lastError = line.substring(6)
                    }
                    val now = System.nanoTime()
                    if (now - sampleAt >= 2_000_000_000L) {
                        val rate = (status.done - sampleDone) * 1e9 / (now - sampleAt)
                        status.rate = if (status.rate == 0.0) rate else 0.7 * status.rate + 0.3 * rate
                        sampleAt = now
                        sampleDone = status.done
                    }
                }
            }
            val exit = started.waitFor()
            if (stopped) {
                status.phase = Phase.IDLE
                return false
            }
            if (exit != 0 || !finished) throw IOException(lastError ?: "fwprep exited with $exit")
            if (root.exists() && !deleteTree(root)) throw IOException("cannot remove the old $root")
            if (!staging.renameTo(root)) throw IOException("cannot rename $staging")
            status.done = total()
            status.phase = Phase.DONE
            Log.i(TAG, "firmware installed")
            return true
        } catch (e: IOException) {
            return fail(e)
        } catch (e: InterruptedException) {
            return fail(e)
        } catch (e: RuntimeException) {
            return fail(e)
        } finally {
            try { pfd?.close() } catch (_: IOException) {}
            val p = process
            if (p != null && p.isAlive) {
                p.destroyForcibly()
                try {
                    p.waitFor()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            process = null
            socketPath?.delete()
            if (local != null) {
                File(FirmwareDownload.dir(context), "${device.deviceTree()}.local").delete()
                if (status.phase != Phase.DONE) deleteTree(staging)
            }
        }
    }

    private fun fail(e: Exception): Boolean {
        Log.e(TAG, "firmware install failed (files/fwprep.log)", e)
        status.error = e.message
        status.phase = if (stopped) Phase.IDLE else Phase.FAILED
        return false
    }

    @Throws(IOException::class, InterruptedException::class)
    private fun sendFirmwareFd(path: File, fd: ParcelFileDescriptor, proc: Process) {
        val deadline = System.nanoTime() + 15_000_000_000L
        var last: IOException? = null
        while (!stopped && proc.isAlive && System.nanoTime() < deadline) {
            LocalSocket().use { socket ->
                try {
                    socket.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                } catch (e: IOException) {
                    last = e
                    Thread.sleep(50)
                    return@use
                }
                if (socket.peerCredentials.uid != AndroidProcess.myUid()) {
                    throw IOException("Unexpected firmware socket peer")
                }
                socket.setFileDescriptorsForSend(arrayOf<FileDescriptor>(fd.fileDescriptor))
                socket.outputStream.write(1)
                socket.outputStream.flush()
                return
            }
        }
        throw IOException("Firmware descriptor handoff failed", last)
    }

    companion object {
        private const val TAG = "iDroid"
        private val STEPS = arrayOf("system", "cryptex", "cache", "registry", "data")

        @Volatile
        private var weights = Device.PHONE.installWeights

        @JvmField
        val status = Status()

        @JvmStatic
        fun total(): Long {
            var t = 0L
            for (w in weights) t += w
            return t
        }

        @JvmStatic
        fun staging(c: Context): File = File(Kernel.home(c), "root.new")

        @JvmStatic
        fun stepName(): String? {
            val s = status.step
            return if (s in STEPS.indices) STEPS[s] else null
        }

        private fun indexOf(step: String): Int {
            for (i in STEPS.indices) if (STEPS[i] == step) return i
            return -1
        }

        private fun deleteTree(f: File): Boolean {
            if (f.isDirectory && !Files.isSymbolicLink(f.toPath())) {
                f.listFiles()?.forEach { deleteTree(it) }
            }
            return f.delete() || !f.exists()
        }
    }
}
