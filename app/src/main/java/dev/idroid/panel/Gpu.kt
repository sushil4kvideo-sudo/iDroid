// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min

/**
 * Hardware rendering (gpu/README.md): the GPU's host, a process of this app beside iOS's.
 */
object Gpu {
    private const val TAG = "iDroid"
    private const val BUNDLE = "assets/gpu/reims-graphics.bundle/"
    private const val WATCH_BUNDLE = "assets/gpu-watch/reims-graphics.bundle/"
    private const val MAC_BUNDLE = "assets/gpu-mac/reims-graphics.bundle/"

    const val HOST = "libgpuhost.so"
    @JvmField
    val PROGRAMS = arrayOf(HOST, "libreims_vgpu_compile.so", "libidroidrelay.so")
    const val TURNIP = "libvulkan_freedreno.so"
    private const val SHIM = "libidroid_vulkan.so"
    private const val DRIVER = "gpu-driver"

    private fun socket(c: Context): String = "@${c.packageName}.gpu"

    enum class TurnipMode(@JvmField val label: Int, vararg val env: String) {
        SAFE(R.string.settings_turnip_safe, "TU_DEBUG=noubwc"),
        UBWC_HINT(R.string.settings_turnip_ubwc_hint, "TU_DEBUG=", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1"),
        UBWC(R.string.settings_turnip_ubwc, "TU_DEBUG="),
        SYSMEM(R.string.settings_turnip_sysmem, "TU_DEBUG=sysmem,noubwc");

        fun save(c: Context) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name).apply()
        }

        companion object {
            private const val PREF = "turnip_mode"

            @JvmStatic
            fun current(c: Context): TurnipMode {
                val saved = c.getSharedPreferences("panel", Context.MODE_PRIVATE)
                    .getString(PREF, SAFE.name) ?: SAFE.name
                return try {
                    valueOf(saved)
                } catch (_: IllegalArgumentException) {
                    SAFE
                }
            }
        }
    }

    enum class Probe { YES, APPS, NO_HOST, REFUSED }

    @JvmStatic
    fun start(c: Context, home: File, display: PhoneDisplay?): List<String> {
        val libs = c.applicationInfo.nativeLibraryDir
        val host = File(libs, HOST)
        if (!host.exists() || File(home, "no-gpu").exists()) return emptyList()
        val dir = File(home, "gpu")
        val log = File(home, "gpu-host.log")
        File(dir, "tmp").mkdirs()
        try {
            val device = Device.current(c)
            val bundleDst = File(home, "root/System/Library/Extensions/reims-graphics.bundle")
            val bundleAsset = when (device) {
                Device.WATCH -> WATCH_BUNDLE
                Device.MAC -> MAC_BUNDLE
                else -> BUNDLE
            }
            if (!installBundle(c, bundleAsset, bundleDst)) {
                val hasMacBundle = device == Device.MAC &&
                    File(bundleDst, "Contents/MacOS/reims-graphics").exists()
                if (!hasMacBundle) return emptyList()
            }
            log.delete()
            val watch = Device.current(c) == Device.WATCH
            var stuck = false
            val passes = if (watch) 2 else 1
            for (pass in 0 until passes) {
                if (stuck) break
                for (turnip in drivers(c, home)) {
                    val small = pass == 1
                    val cmd = mutableListOf<String>()
                    cmd.add(host.path)
                    cmd.addAll(driver(c, turnip))
                    val flags = Kernel.lines(File(home, "gpu-host.args"))
                    if (flags.isEmpty()) cmd.add("-v") else cmd.addAll(flags)
                    val perfMode = PerformanceProfile.current(c)
                    if (!flags.contains("--surface-ram")) {
                        cmd.add("--surface-ram")
                        cmd.add(PerformanceProfile.surfaceRamMib(c, perfMode).toString())
                    }
                    if (!flags.contains("--perf-mode")) {
                        cmd.add("--perf-mode")
                        cmd.add(perfMode.nativeValue.toString())
                    }
                    if (device == Device.MAC) {
                        val geom = Device.macPanelGeometry(c)
                        cmd.add("--mode")
                        cmd.add("${geom[0]}x${geom[1]}")
                    } else if (display != null) {
                        cmd.add("--mode")
                        cmd.add(display.mode())
                    } else if (device != Device.WATCH) {
                        val panel = panel(home)
                        if (panel != null) {
                            cmd.add("--mode")
                            cmd.add("${panel[0]}x${panel[1]}")
                        }
                    }
                    val sock = socket(c)
                    cmd.add("--display")
                    cmd.add("$libs/libidroidrelay.so")
                    cmd.add(sock)
                    val from = log.length()
                    val p = launch(cmd, dir, log, small)
                    if (listens(p, log, from, sock)) {
                        Log.i(
                            TAG,
                            "the GPU's host is up (" + (if (turnip) "Turnip" else "the device's driver") +
                                (if (small) ", for the apps alone" else "") + ")"
                        )
                        remember(c, home, turnip)
                        val o = options(c, home)
                        if (small) {
                            o.add("--gpu-not")
                            o.add("backboardd")
                        }
                        return o
                    }
                    val ended = end(p)
                    Log.w(TAG, "the GPU's host did not start with ${if (turnip) "Turnip" else "the device's driver"}")
                    if (!ended) {
                        stuck = true
                        break
                    }
                }
            }
            Log.w(TAG, "no GPU's host (files/gpu-host.log): drawing on the CPU")
        } catch (e: IOException) {
            Log.w(TAG, "no GPU's host: drawing on the CPU", e)
        } catch (e: InterruptedException) {
            Log.w(TAG, "no GPU's host: drawing on the CPU", e)
        }
        return emptyList()
    }

    @JvmStatic
    fun probe(c: Context): Probe {
        val host = File(c.applicationInfo.nativeLibraryDir, HOST)
        if (!host.exists()) return Probe.NO_HOST
        val home = Kernel.home(c)
        val dir = File(home, "gpu")
        val log = File(home, "gpu-probe.log")
        File(dir, "tmp").mkdirs()
        log.delete()
        try {
            val watch = Device.current(c) == Device.WATCH
            var stuck = false
            val passes = if (watch) 2 else 1
            for (pass in 0 until passes) {
                if (stuck) break
                for (turnip in drivers(c, null)) {
                    val cmd = mutableListOf<String>()
                    cmd.add(host.path)
                    cmd.addAll(driver(c, turnip))
                    val probeSock = "${socket(c)}-probe"
                    cmd.add("-v")
                    cmd.add(probeSock)
                    val from = log.length()
                    val p = launch(cmd, dir, log, pass == 1)
                    val up = listens(p, log, from, probeSock)
                    val ended = end(p)
                    if (up) {
                        remember(c, home, turnip)
                        return if (pass == 1) Probe.APPS else Probe.YES
                    }
                    if (!ended) {
                        stuck = true
                        break
                    }
                }
            }
            Log.w(TAG, "the GPU's host did not start (files/gpu-probe.log)")
        } catch (e: IOException) {
            Log.w(TAG, "the GPU's host did not start", e)
        } catch (e: InterruptedException) {
            Log.w(TAG, "the GPU's host did not start", e)
        }
        return Probe.REFUSED
    }

    private fun drivers(c: Context, home: File?): List<Boolean> {
        val carried = carriesTurnip(c)
        val last = carried && home != null &&
            Kernel.lines(File(home, DRIVER)) == listOf("turnip", stamp(c))
        val order = mutableListOf<Boolean>()
        order.add(last)
        if (carried) order.add(!last)
        return order
    }

    @JvmStatic
    fun carriesTurnip(c: Context): Boolean {
        val libs = File(c.applicationInfo.nativeLibraryDir)
        return File(libs, TURNIP).exists() && File(libs, SHIM).exists()
    }

    private fun driver(c: Context, turnip: Boolean): List<String> {
        val o = mutableListOf<String>()
        if (!turnip) return o
        for (env in TurnipMode.current(c).env) {
            o.add("--env")
            o.add(env)
        }
        o.add("--driver")
        o.add(c.applicationInfo.nativeLibraryDir)
        return o
    }

    private fun remember(c: Context, home: File?, turnip: Boolean) {
        if (home == null) return
        val record = (if (turnip) "turnip" else "system") + "\n" + stamp(c) + "\n"
        try {
            FileOutputStream(File(home, DRIVER)).use { out ->
                out.write(record.toByteArray(StandardCharsets.UTF_8))
            }
        } catch (e: IOException) {
            Log.w(TAG, "cannot record the GPU's driver", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun stamp(c: Context): String {
        var installed = 0L
        try {
            installed = c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "no package info", e)
        }
        return "$installed ${Build.FINGERPRINT}"
    }

    @Throws(InterruptedException::class)
    private fun end(p: Process): Boolean {
        p.destroy()
        if (p.waitFor(3, TimeUnit.SECONDS)) return true
        p.destroyForcibly()
        return p.waitFor(3, TimeUnit.SECONDS)
    }

    @Throws(IOException::class)
    private fun launch(cmd: List<String>, dir: File, log: File, small: Boolean): Process {
        val b = ProcessBuilder(cmd)
            .directory(dir)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        b.environment()["HOME"] = dir.path
        if (small) b.environment()["M2V_SMALL_FLOOR"] = "1"
        b.environment()["TMPDIR"] = File(dir, "tmp").path
        return b.start()
    }

    @Throws(InterruptedException::class)
    private fun listens(p: Process, log: File, from: Long, socket: String): Boolean {
        val ready = "gpu-host: listening on $socket\n"
        for (i in 0 until 150) {
            val said = says(log, from, ready)
            if (!p.isAlive) return false
            if (said) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun panel(home: File): IntArray? {
        var w = 0
        var h = 0
        for (line in Kernel.lines(File(home, "root/System/Library/Caches/idroid/identity"))) {
            try {
                if (line.startsWith("panel_width=")) w = line.substring(12).trim().toInt()
                else if (line.startsWith("panel_height=")) h = line.substring(13).trim().toInt()
            } catch (_: NumberFormatException) {
                return null
            }
        }
        return if (w > 0 && h > 0) intArrayOf(w, h) else null
    }

    @JvmStatic
    fun probeDetail(c: Context, outcome: Probe): String {
        val detail = StringBuilder()
        if (outcome != Probe.NO_HOST) {
            val log = File(Kernel.home(c), "gpu-probe.log")
            try {
                RandomAccessFile(log, "r").use { r ->
                    val b = ByteArray(min(r.length(), 65536L).toInt())
                    r.readFully(b)
                    for (rawLine in String(b, StandardCharsets.UTF_8).split('\n')) {
                        val line = rawLine.trim()
                        if (!line.contains("the device is below the runtime floor: it lacks") &&
                            !line.contains("the device is below the runtime's floor: it lacks") &&
                            !line.startsWith("gpu-host:")
                        ) continue
                        val sep = if (detail.isNotEmpty()) 1 else 0
                        val limit = min(1024, 4096 - detail.length - sep)
                        if (limit < 2) break
                        if (detail.isNotEmpty()) detail.append('\n')
                        detail.append(if (line.length > limit) line.substring(0, limit - 1) + "\u2026" else line)
                        if (detail.length >= 4096) break
                    }
                }
            } catch (_: IOException) {
            }
        }
        return outcome.name + "\n" + if (detail.isEmpty()) c.getString(R.string.gpu_detail_missing) else detail.toString()
    }

    private fun options(c: Context, home: File): MutableList<String> {
        val o = mutableListOf<String>()
        o.add("--gpu")
        o.add(socket(c))
        val cameraProvider = File(home, "root/System/Library/MediaCapture/ISP.mediacapture")
        if (!cameraProvider.isFile) {
            o.add("--gpu-not")
            o.add("cameracaptured")
        }
        if (Device.current(c) != Device.MAC) {
            o.add("--guest-env")
            o.add("CA_DISABLE_PRECOMPILED_PIPELINES=1")
            o.add("--guest-env")
            o.add("CA_DISABLE_COMPRESSED_CG_IMAGES=1")
        }
        o.add("--guest-env")
        o.add("RB_DISABLE_GPU=1")
        o.add("--guest-env")
        o.add("CA_DISABLE_COMPUTE_BLUR=1")
        o.add("--guest-env")
        o.add("CA_DISABLE_BACKDROP_COMPUTE=1")
        val perfMode = PerformanceProfile.current(c)
        val refresh = PerformanceProfile.bootRefreshHz(c, perfMode, allowedRate(c, false))
        if (refresh >= 10) {
            o.add("--refresh")
            o.add(refresh.toString())
        }
        return o
    }

    @JvmStatic
    @Suppress("DEPRECATION")
    fun allowedRate(c: Context, saver: Boolean): Float {
        var useSaver = saver
        var allowed = 0f
        val d = c.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return 0f
        if (PerformanceProfile.current(c) == PerformanceProfile.Mode.FULL_POWER) useSaver = false
        var peak = Settings.System.getFloat(c.contentResolver, "peak_refresh_rate", 0f)
        if (useSaver) peak = min(if (peak == 0f) 60f else peak, 60f)
        val active = d.mode.refreshRate
        for (m in d.supportedModes) {
            if (m.physicalWidth == d.mode.physicalWidth &&
                m.physicalHeight == d.mode.physicalHeight &&
                (peak == 0f || m.refreshRate <= peak + 1)
            ) {
                allowed = max(allowed, m.refreshRate)
            }
        }
        if (allowed == 0f) allowed = if (peak == 0f) active else min(active, peak)
        return allowed
    }

    @Throws(IOException::class)
    private fun installBundle(c: Context, from: String, to: File): Boolean {
        var any = false
        ZipFile(c.applicationInfo.sourceDir).use { apk ->
            val all = apk.entries()
            while (all.hasMoreElements()) {
                val e = all.nextElement()
                if (e.isDirectory || !e.name.startsWith(from)) continue
                any = true
                val f = File(to, e.name.substring(from.length))
                if (!f.canonicalPath.startsWith(to.canonicalPath + File.separator)) continue
                f.parentFile?.mkdirs()
                apk.getInputStream(e).use { input ->
                    val bytes = readAll(input)
                    if (f.exists() && f.length() == bytes.size.toLong() && bytes.contentEquals(readAll(f))) {
                        continue
                    }
                    val fresh = File("${f.path}.new")
                    FileOutputStream(fresh).use { out -> out.write(bytes) }
                    if (!fresh.renameTo(f)) throw IOException("cannot put $f in place")
                }
            }
        }
        return any
    }

    @Throws(IOException::class)
    private fun readAll(input: InputStream): ByteArray {
        val all = ByteArrayOutputStream()
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            all.write(buf, 0, n)
        }
        return all.toByteArray()
    }

    @Throws(IOException::class)
    private fun readAll(f: File): ByteArray = FileInputStream(f).use { readAll(it) }

    private fun says(log: File, from: Long, what: String): Boolean {
        return try {
            RandomAccessFile(log, "r").use { r ->
                r.seek(min(from, r.length()))
                val b = ByteArray(min(r.length() - r.filePointer, 65536L).toInt())
                r.readFully(b)
                String(b, StandardCharsets.ISO_8859_1).contains(what)
            }
        } catch (_: IOException) {
            false
        }
    }
}
