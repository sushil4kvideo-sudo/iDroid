// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Device-aware performance tuning, Motorola/weak-device optimization, and session retention
 * preferences. Motorola Moto G-series devices and <= 8 GiB phones default to [Mode.WEAK_OPTIMIZED]
 * until the user picks another mode in Settings.
 */
object PerformanceProfile {
    private const val PREFS = "panel"
    private const val KEY_MODE = "perf_mode"
    private const val KEY_KEEP_ALIVE = "keep_alive"
    private const val KEY_HOME_REOPEN = "home_on_reopen"
    private const val KEY_AVOID_CUTOUT = "avoid_cutout"
    private const val KEY_KEEP_FIRMWARE = "keep_downloaded_os"

    enum class Mode(
        @JvmField val nativeValue: Int,
        @JvmField val label: Int,
        @JvmField val detail: Int
    ) {
        BALANCED(0, R.string.settings_perf_balanced, R.string.settings_perf_balanced_detail),
        WEAK_OPTIMIZED(1, R.string.settings_perf_weak, R.string.settings_perf_weak_detail),
        FULL_POWER(2, R.string.settings_perf_full, R.string.settings_perf_full_detail)
    }

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @JvmStatic
    fun isMotorola(): Boolean =
        isMotorolaBuild(Build.MANUFACTURER, Build.BRAND, Build.MODEL)

    @JvmStatic
    fun isMotorolaBuild(manufacturer: String?, brand: String?, model: String?): Boolean {
        val m = manufacturer?.lowercase(Locale.ROOT) ?: ""
        val b = brand?.lowercase(Locale.ROOT) ?: ""
        val md = model?.lowercase(Locale.ROOT) ?: ""
        return m.contains("motorola") || b.contains("motorola") ||
            md.startsWith("moto ") || md.contains("motorola")
    }

    @JvmStatic
    fun isWeakOrMidRange(c: Context): Boolean {
        val mem = Setup.totalMemory(c)
        return mem <= 8600L * 1024L * 1024L || isMotorola()
    }

    @JvmStatic
    fun defaultModeFor(
        totalMemoryBytes: Long,
        manufacturer: String?,
        brand: String?,
        model: String?
    ): Mode {
        return if (totalMemoryBytes <= 8600L * 1024L * 1024L ||
            isMotorolaBuild(manufacturer, brand, model)
        ) Mode.WEAK_OPTIMIZED else Mode.BALANCED
    }

    @JvmStatic
    fun current(c: Context): Mode {
        val saved = prefs(c).getString(KEY_MODE, null)
        if (saved != null) {
            try {
                return Mode.valueOf(saved)
            } catch (_: IllegalArgumentException) {
            }
        }
        return defaultModeFor(Setup.totalMemory(c), Build.MANUFACTURER, Build.BRAND, Build.MODEL)
    }

    @JvmStatic
    fun save(c: Context, mode: Mode) {
        prefs(c).edit().putString(KEY_MODE, mode.name).apply()
    }

    @JvmStatic
    fun keepAlive(c: Context): Boolean = prefs(c).getBoolean(KEY_KEEP_ALIVE, true)

    @JvmStatic
    fun setKeepAlive(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean(KEY_KEEP_ALIVE, enabled).apply()
    }

    @JvmStatic
    fun homeOnReopen(c: Context): Boolean = prefs(c).getBoolean(KEY_HOME_REOPEN, true)

    @JvmStatic
    fun setHomeOnReopen(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean(KEY_HOME_REOPEN, enabled).apply()
    }

    @JvmStatic
    fun avoidCutout(c: Context): Boolean = prefs(c).getBoolean(KEY_AVOID_CUTOUT, isMotorola())

    @JvmStatic
    fun setAvoidCutout(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean(KEY_AVOID_CUTOUT, enabled).apply()
    }

    @JvmStatic
    fun keepDownloadedOs(c: Context): Boolean = prefs(c).getBoolean(KEY_KEEP_FIRMWARE, false)

    @JvmStatic
    fun setKeepDownloadedOs(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean(KEY_KEEP_FIRMWARE, enabled).apply()
    }

    /** Effective display backing scale (2x or 3x): weak/Moto mode defaults to 2x unless overridden. */
    @JvmStatic
    fun displayScale(c: Context): Int {
        val displayPrefs = c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE)
        if (displayPrefs.contains(PhoneDisplay.SCALE)) {
            return displayPrefs.getInt(PhoneDisplay.SCALE, 3)
        }
        return if (current(c) == Mode.WEAK_OPTIMIZED) 2 else 3
    }

    /** Surface RAM allocation passed via --surface-ram to gpu-host. */
    @JvmStatic
    fun surfaceRamMib(c: Context, mode: Mode): Int =
        surfaceRamFor(Setup.totalMemory(c), mode)

    @JvmStatic
    fun surfaceRamFor(totalMemoryBytes: Long, mode: Mode): Int = when (mode) {
        Mode.WEAK_OPTIMIZED -> if (totalMemoryBytes < 6500L * 1024L * 1024L) 384 else 512
        Mode.FULL_POWER -> if (totalMemoryBytes < 6500L * 1024L * 1024L) 768 else 1024
        Mode.BALANCED -> if (totalMemoryBytes < 8500L * 1024L * 1024L) 768 else 1024
    }

    /** Target guest cadence passed via --refresh at boot; 0 keeps caller fallback. */
    @JvmStatic
    fun bootRefreshHz(c: Context, mode: Mode, allowedDisplayHz: Float): Int =
        bootRefreshFor(Setup.totalMemory(c), mode, allowedDisplayHz)

    @JvmStatic
    fun bootRefreshFor(totalMemoryBytes: Long, mode: Mode, allowedDisplayHz: Float): Int {
        if (allowedDisplayHz < 10f) return 0
        val hz = allowedDisplayHz.roundToInt()
        if (mode == Mode.FULL_POWER) return hz
        if (mode == Mode.WEAK_OPTIMIZED) {
            val cap = if (totalMemoryBytes < 6500L * 1024L * 1024L) 60 else 90
            return min(hz, cap)
        }
        return hz
    }
}
