// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first.
 */
object Kernel {
    private const val TAG = "iDroid"
    private const val PANEL_GONE_MS = 5000L
    private const val HOST_EXIT_MS = 3000L

    @JvmField
    @Volatile
    var panelPort: Int = PanelLink.PORT

    @JvmField
    @Volatile
    var stats: BootStats? = null

    private var process: Process? = null

    @Volatile
    private var gen: Int = 0

    private val bootLock = Any()

    enum class State { NO_FIRMWARE, RUNNING, FAILED }

    @JvmStatic
    fun home(c: Context): File = Device.current(c).home(c)

    @JvmStatic
    fun hasFirmware(c: Context): Boolean = File(home(c), "root/sbin/launchd").exists()

    @JvmStatic
    @Synchronized
    fun boot(c: Context): State {
        if (!hasFirmware(c)) return State.NO_FIRMWARE
        NetworkLink.start(c, home(c))
        if (process != null && process!!.isAlive) {
            GuestService.startIfEnabled(c)
            return State.RUNNING
        }
        ExitReport.finish()
        panelPort = savedPort(c)
        if (panelAnswers()) {
            GuestService.startIfEnabled(c)
            return State.RUNNING
        }
        synchronized(bootLock) {
            killAll()
            ++gen
        }
        val boot = BootStats(SystemClock.elapsedRealtime(), DisplayLink.frames())
        stats = boot
        BootDiagnostics.current = boot
        val home = home(c)
        val extra = lines(File(home, "ikernel.args"))
        val override = overridePort(extra)
        val port = override ?: freePorts()
        HomeReady.forget(c)
        val ikernel = "${c.applicationInfo.nativeLibraryDir}/libikernel.so"
        val cmd = mutableListOf<String>()
        cmd.add(ikernel)
        cmd.add("--root")
        cmd.add(File(home, "root").path)
        cmd.add("--battery-socket")
        cmd.add(BatteryLink.socketPath(c).path)
        cmd.add("--torch-socket")
        cmd.add(TorchLink.socketPath(c).path)
        GuestFiles.install(c, File(home, "root"))
        val device = Device.current(c)
        var display: PhoneDisplay? = null
        if (device == Device.PHONE) {
            val prefs = c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE)
            try {
                display = PhoneDisplay(
                    prefs.getInt(PhoneDisplay.WIDTH, 390),
                    PerformanceProfile.displayScale(c)
                ).effective(extra)
            } catch (e: IllegalArgumentException) {
                return launchFailed(c, boot, "Invalid phone display option", e)
            }
            if (display != null && !extra.contains("--phone-display")) {
                cmd.add("--phone-display")
                cmd.add(display.spec())
            }
        } else if (device == Device.MAC) {
            val geom = Device.macPanelGeometry(c)
            cmd.add("--panel")
            cmd.add("${geom[0]}x${geom[1]}@${geom[2]}")
            cmd.add("--touch-rotate")
            cmd.add("0")
        }
        val gpu = Gpu.start(c, home, display)
        cmd.addAll(gpu)
        if (device.ios() && gpu.isEmpty()) {
            cmd.add("--guest-env")
            cmd.add("CA_DISABLE_ASYNCHRONOUS=1")
        }
        if (override == null && port != PanelLink.PORT) {
            cmd.add("--panel-port")
            cmd.add(port.toString())
        }
        cmd.addAll(extra)
        val requestsGpu = BootStats.requestsGpu(cmd)
        val program = lines(File(home, "ikernel.run"))
        if (program.isEmpty()) cmd.add("/sbin/launchd") else cmd.addAll(program)
        return try {
            val p = ProcessBuilder(cmd)
                .directory(home)
                .redirectErrorStream(true)
                .redirectOutput(File(home, "ikernel.log"))
                .start()
            process = p
            synchronized(boot) {
                boot.launched = SystemClock.elapsedRealtime()
                boot.child = p
                boot.gpu = requestsGpu
            }
            ExitReport.watch(c, p)
            panelPort = port
            savePort(c, port)
            GuestService.startIfEnabled(c)
            Log.i(TAG, "booted: $ikernel")
            State.RUNNING
        } catch (e: IOException) {
            launchFailed(c, boot, "cannot start ikernel", e)
        }
    }

    private fun launchFailed(c: Context, boot: BootStats, reason: String, e: Exception): State {
        synchronized(boot) { boot.failed = true }
        ExitReport.save(c, 0, 0, 0)
        Log.e(TAG, reason, e)
        return State.FAILED
    }

    @JvmStatic
    fun started(): Boolean = process != null

    @JvmStatic
    fun generation(): Int = gen

    @JvmStatic
    fun report(boot: Int, report: Runnable) {
        synchronized(bootLock) {
            if (boot == gen) report.run()
        }
    }

    @JvmStatic
    fun ended(): Boolean {
        val p = process
        return p != null && !p.isAlive
    }

    @JvmStatic
    fun why(c: Context): String? {
        val log = File(home(c), "ikernel.log")
        val tail = 64 * 1024
        try {
            RandomAccessFile(log, "r").use { f ->
                val from = maxOf(0L, f.length() - tail)
                f.seek(from)
                val b = ByteArray((f.length() - from).toInt())
                f.readFully(b)
                val lines = String(b, StandardCharsets.UTF_8).split('\n')
                var recent: String? = null
                for (i in lines.indices.reversed()) {
                    val line = lines[i].trim()
                    if (line.isEmpty()) continue
                    if (!(line.contains("guest breakpoint") || line.contains("exits, status") ||
                            line.contains("panic") || line.contains("abort"))
                    ) continue
                    if (line.contains("launchd") || line.contains("pid 1 ")) return shorten(line)
                    if (recent == null) recent = line
                }
                return recent?.let { shorten("last log: $it") }
            }
        } catch (e: IOException) {
            Log.w(TAG, "cannot read the end of $log", e)
        }
        return null
    }

    private fun shorten(line: String): String =
        if (line.length > 200) line.substring(0, 200) else line

    @JvmStatic
    fun lines(f: File): List<String> {
        val args = mutableListOf<String>()
        if (!f.exists()) return args
        try {
            BufferedReader(FileReader(f)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.trim().isNotEmpty()) args.add(line.trim())
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "cannot read $f", e)
        }
        return args
    }

    @JvmStatic
    fun hasRunningKernel(): Boolean {
        val p = process
        if (p != null && p.isAlive) return true
        return hasKernelProc()
    }

    @JvmStatic
    @Synchronized
    fun switchTo(c: Context, d: Device) {
        GuestService.stop(c)
        if (process == null) panelPort = savedPort(c)
        ExitReport.finish()
        killAll()
        stats = null
        BootDiagnostics.current = null
        process = null
        val deadline = SystemClock.uptimeMillis() + PANEL_GONE_MS
        while (panelAnswersOnce(300, 1000) && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
        Device.select(c, d)
    }

    @JvmStatic
    @Synchronized
    fun restartPhone(c: Context) {
        if (Device.current(c) != Device.PHONE || !hasFirmware(c)) return
        switchTo(c, Device.PHONE)
        boot(c)
    }

    @JvmStatic
    @Synchronized
    fun shutdown() {
        ExitReport.finish()
        TorchLink.turnOff()
        killAll()
        stats = null
        BootDiagnostics.current = null
        process = null
    }

    private fun hasKernelProc(): Boolean {
        val entries = File("/proc").listFiles() ?: return false
        val self = AndroidProcess.myPid()
        val uid = AndroidProcess.myUid()
        for (e in entries) {
            val pid = e.name.toIntOrNull() ?: continue
            if (pid == self) continue
            try {
                if (Os.stat(e.path).st_uid != uid) continue
                val exe = Os.readlink("/proc/$pid/exe")
                if (exe.endsWith("/libikernel.so")) return true
            } catch (_: ErrnoException) {
            }
        }
        return false
    }

    private fun panelAnswers(): Boolean {
        if (panelAnswersOnce(500, 1500)) return true
        if (!hasKernelProc()) return false
        for (attempt in 0 until 4) {
            SystemClock.sleep(250)
            if (panelAnswersOnce(500, 1500)) return true
        }
        return false
    }

    private fun panelAnswersOnce(connectMs: Int, readMs: Int): Boolean {
        val port = panelPort
        if (port <= 0) return false
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), connectMs)
                s.soTimeout = readMs
                val magic = ByteArray(4)
                DataInputStream(s.getInputStream()).readFully(magic)
                ByteBuffer.wrap(magic).order(ByteOrder.LITTLE_ENDIAN).int == PanelLink.POWER
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun overridePort(args: List<String>): Int? {
        var port: Int? = null
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (!arg.startsWith("-")) break
            if (arg == "--panel-port" && i + 1 < args.size) {
                port = try {
                    val p = args[++i].toInt()
                    if (p in 1..65534) p else 0
                } catch (_: NumberFormatException) {
                    0
                }
            } else if (i + 1 < args.size) {
                i++
            }
            i++
        }
        return port
    }

    private fun freePorts(): Int {
        val deadline = SystemClock.uptimeMillis() + 1000
        while (!canBind(PanelLink.PORT) || !canBind(PanelLink.PORT + 1)) {
            if (SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(50)
                continue
            }
            var port = PanelLink.PORT + 2
            while (port < PanelLink.PORT + 34) {
                if (canBind(port) && canBind(port + 1)) {
                    Log.w(TAG, "another program has port ${PanelLink.PORT}: the panel link on $port")
                    return port
                }
                port += 2
            }
            break
        }
        return PanelLink.PORT
    }

    private fun canBind(port: Int): Boolean {
        return try {
            ServerSocket().use { s ->
                s.reuseAddress = true
                s.bind(InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun portFile(c: Context): File = File(home(c), "panel.port")

    private fun savedPort(c: Context): Int {
        val saved = lines(portFile(c))
        return try {
            val port = if (saved.isEmpty()) PanelLink.PORT else saved[0].toInt()
            if (port in 0..65534) port else PanelLink.PORT
        } catch (_: NumberFormatException) {
            PanelLink.PORT
        }
    }

    private fun savePort(c: Context, port: Int) {
        val f = portFile(c)
        if (port == PanelLink.PORT) {
            f.delete()
            return
        }
        try {
            FileWriter(f).use { w -> w.write("$port\n") }
        } catch (e: IOException) {
            Log.w(TAG, "cannot keep the panel link's port", e)
        }
    }

    private fun killAll() {
        val began = SystemClock.uptimeMillis()
        val entries = File("/proc").listFiles() ?: return
        val self = AndroidProcess.myPid()
        val uid = AndroidProcess.myUid()
        var mine = 0
        val hosts = mutableListOf<Int>()
        for (e in entries) {
            val pid = e.name.toIntOrNull() ?: continue
            if (pid == self) continue
            try {
                if (Os.stat(e.path).st_uid != uid) continue
            } catch (_: ErrnoException) {
                continue
            }
            ++mine
            try {
                val exe = Os.readlink("/proc/$pid/exe")
                if (exe.endsWith("/libikernel.so")) {
                    AndroidProcess.killProcess(pid)
                } else if (exe.endsWith("/${Gpu.HOST}")) {
                    hosts.add(pid)
                } else {
                    for (program in Gpu.PROGRAMS) {
                        if (exe.endsWith("/$program")) AndroidProcess.killProcess(pid)
                    }
                }
            } catch (_: ErrnoException) {
            }
        }
        Log.i(TAG, "killAll: ${entries.size} entries, $mine ours, ${SystemClock.uptimeMillis() - began} ms")
        for (pid in hosts) {
            try {
                Os.kill(pid, OsConstants.SIGTERM)
            } catch (_: ErrnoException) {
            }
        }
        val deadline = SystemClock.uptimeMillis() + HOST_EXIT_MS
        for (pid in hosts) {
            while (File("/proc/$pid").exists() && SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (File("/proc/$pid").exists()) AndroidProcess.killProcess(pid)
        }
    }
}
