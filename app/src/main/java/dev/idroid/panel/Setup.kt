// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.ActivityManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * What the first-run guide (SetupActivity) checks, and what it remembers: whether this
 * device can run iOS at all, whether Android would stop iOS's processes, and whether the
 * guide has been gone through.
 */
object Setup {
    private const val PREFS = "setup"
    private const val DONE = "done"
    private const val PHANTOM_ADB = "phantom-adb"

    /**
     * Less memory than an 8 GB device reports (part of it is the kernel's and the GPU's):
     * some 8 GB phones report ~6.91 GiB usable to Android, while 6 GB phones stay below 6 GiB.
     */
    const val MEMORY_RECOMMENDED: Long = (6L shl 30) + 1

    /** The processor's features ikernel needs (README): LSE atomics. */
    private val CPU_REQUIRED = arrayOf("atomics")

    /** Those it can do without: rewritten in the shared cache, the rest done in software. */
    private val CPU_EMULATED = arrayOf("lrcpc", "jscvt", "paca", "pacg")

    /** What the user runs on a computer to lift the limit (scripts/demo.sh does the same). */
    const val PHANTOM_ADB_COMMANDS: String =
        "adb shell device_config set_sync_disabled_for_tests persistent\n" +
            "adb shell device_config put activity_manager max_phantom_processes 2147483647\n" +
            "adb shell settings put global settings_enable_monitor_phantom_procs false"

    class CpuCheck(
        @JvmField val missingRequired: String?,
        @JvmField val emulated: String?,
        @JvmField val pauth: Boolean?
    )

    enum class Phantom {
        NONE,
        OFF,
        ADB,
        ON
    }

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun macGuideSeenFile(c: Context): File = File(Kernel.home(c), "mac-guide-seen")

    /** Free storage the whole installation needs, measured where the firmware goes. */
    @JvmStatic
    fun storageNeededWhole(c: Context): Long = Device.current(c).storageNeeded

    /** From an IPSW already on the phone: the same, less the download, which is read in place. */
    @JvmStatic
    fun storageNeededLocal(c: Context): Long = storageNeededWhole(c) - FirmwareDownload.total(c)

    /** True on the first launch of a newly installed macOS root until its login instructions are shown. */
    @JvmStatic
    fun needsMacGuide(c: Context): Boolean =
        Device.current(c) == Device.MAC && Kernel.hasFirmware(c) && !macGuideSeenFile(c).exists()

    @JvmStatic
    fun needed(c: Context): Boolean {
        if (!Kernel.hasFirmware(c)) return true
        if (File(Kernel.home(c), "setup-by-script").exists()) return false
        if (needsMacGuide(c)) return true
        return !prefs(c).getBoolean(DONE, false) || phantom(c) == Phantom.ON
    }

    @JvmStatic
    fun markDone(c: Context) {
        prefs(c).edit().putBoolean(DONE, true).apply()
        if (Device.current(c) == Device.MAC) {
            try {
                macGuideSeenFile(c).createNewFile()
            } catch (_: IOException) {
            }
        }
    }

    /**
     * The first boot of a Data volume builds the LaunchServices database and Home Screen
     * layout. SpringBoard writes IconState.plist once it reaches the Home Screen.
     */
    @JvmStatic
    fun firstBoot(c: Context): Boolean {
        if (!Device.current(c).ios()) return false
        return !File(Kernel.home(c), "root/private/var/mobile/Library/SpringBoard/IconState.plist").exists()
    }

    @JvmStatic
    fun checkCpu(): CpuCheck {
        var arm64 = false
        for (abi in Build.SUPPORTED_64_BIT_ABIS) {
            if (abi == "arm64-v8a") arm64 = true
        }
        if (!arm64) return CpuCheck("", null, true)
        val have = mutableListOf<String>()
        try {
            BufferedReader(FileReader("/proc/cpuinfo")).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (!line.startsWith("Features")) continue
                    val rest = line.substring(line.indexOf(':') + 1).trim()
                    if (rest.isNotEmpty()) have.addAll(rest.split(Regex("\\s+")))
                    break
                }
            }
        } catch (_: IOException) {
            return CpuCheck(null, null, null)
        }
        if (have.isEmpty()) return CpuCheck(null, null, null)
        return CpuCheck(
            missingFeatures(have, CPU_REQUIRED),
            missingFeatures(have, CPU_EMULATED),
            have.contains("paca")
        )
    }

    private fun missingFeatures(have: List<String>, features: Array<String>): String? {
        val missing = StringBuilder()
        for (f in features) {
            if (!have.contains(f)) {
                if (missing.isNotEmpty()) missing.append(", ")
                missing.append(f)
            }
        }
        return if (missing.isNotEmpty()) missing.toString() else null
    }

    @JvmStatic
    fun kernelRelease(): String = Os.uname().release

    @JvmStatic
    fun kernelMinor(pauth: Boolean?): Int = if (pauth == false) 10 else 13

    @JvmStatic
    fun kernelOk(pauth: Boolean?): Boolean {
        if (pauth == false) return kernelVersionOk(kernelMinor(false))
        return try {
            Os.prctl(60 /* PR_PAC_SET_ENABLED_KEYS */, 0, 0, 0, 0)
            true
        } catch (_: ErrnoException) {
            pauth == null && kernelVersionOk(kernelMinor(true))
        } catch (_: LinkageError) {
            kernelVersionOk(kernelMinor(pauth))
        }
    }

    private fun kernelVersionOk(minor: Int): Boolean {
        val v = kernelRelease().split('.', '-')
        return try {
            val major = v[0].toInt()
            val vminor = v[1].toInt()
            major > 5 || (major == 5 && vminor >= minor)
        } catch (_: RuntimeException) {
            true
        }
    }

    @JvmStatic
    fun totalMemory(c: Context): Long {
        val m = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java)?.getMemoryInfo(m)
        return m.totalMem
    }

    @JvmStatic
    fun freeStorage(c: Context): Long = StatFs(Kernel.home(c).path).availableBytes

    /**
     * Free storage still needed to download and install the firmware: storageNeededWhole less
     * what is already in the firmware directory.
     */
    @JvmStatic
    fun storageNeeded(c: Context): Long {
        val have = max(0L, min(FirmwareDownload.have(c), FirmwareDownload.total(c)))
        return storageNeededWhole(c) - have
    }

    @JvmStatic
    fun storageOk(c: Context): Boolean = storageOk(c, storageNeeded(c))

    @JvmStatic
    fun storageOkLocal(c: Context): Boolean = storageOk(c, storageNeededLocal(c))

    private fun storageOk(c: Context, needed: Long): Boolean =
        Kernel.hasFirmware(c) || freeStorage(c) >= needed ||
            File(Kernel.home(c), "setup-ignore-space").exists()

    @JvmStatic
    fun phantom(c: Context): Phantom {
        if (Build.VERSION.SDK_INT < 31) return Phantom.NONE
        val flag = "settings_enable_monitor_phantom_procs"
        var v: String? = null
        try {
            v = Settings.Global.getString(c.contentResolver, flag)
        } catch (_: RuntimeException) {
            // not readable by this app
        }
        if (v.isNullOrEmpty()) v = property("persist.sys.fflag.override.$flag")
        if (!flagOn(v)) return Phantom.OFF
        return if (prefs(c).getBoolean(PHANTOM_ADB, false)) Phantom.ADB else Phantom.ON
    }

    private fun flagOn(v: String?): Boolean = v.isNullOrEmpty() || v.toBoolean()

    @JvmStatic
    fun phantomLiftedWithAdb(c: Context) {
        prefs(c).edit().putBoolean(PHANTOM_ADB, true).apply()
    }

    @JvmStatic
    fun developerOptions(c: Context): Boolean =
        Settings.Global.getInt(c.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0

    @JvmStatic
    fun batteryUnrestricted(c: Context): Boolean =
        c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) ?: true

    private fun property(name: String): String? {
        return try {
            val p = ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start()
            try {
                BufferedReader(InputStreamReader(p.inputStream)).use { r ->
                    r.readLine()?.trim()
                }
            } finally {
                p.destroy()
            }
        } catch (_: IOException) {
            null
        }
    }

    @JvmStatic
    fun bytes(n: Long): String = when {
        n >= 1_000_000_000L -> String.format(Locale.ROOT, "%.1f GB", n / 1e9)
        n >= 1_000_000L -> String.format(Locale.ROOT, "%.0f MB", n / 1e6)
        else -> String.format(Locale.ROOT, "%.0f KB", n / 1e3)
    }

    @JvmStatic
    fun duration(c: Context, seconds: Long): String {
        if (seconds < 60) return c.getString(R.string.seconds)
        val minutes = (seconds + 59) / 60
        if (minutes < 60) return c.getString(R.string.minutes, minutes.toInt())
        return c.getString(R.string.hours_minutes, (minutes / 60).toInt(), (minutes % 60).toInt())
    }
}
