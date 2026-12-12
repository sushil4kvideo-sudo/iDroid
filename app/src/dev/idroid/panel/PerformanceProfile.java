// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Locale;

/**
 * Device-aware performance tuning, Motorola/weak-device optimization, and session retention
 * preferences. Motorola Moto G-series devices and <= 8 GiB phones default to {@link Mode#WEAK_OPTIMIZED}
 * until the user picks another mode in Settings.
 */
final class PerformanceProfile {
    private static final String PREFS = "panel";
    private static final String KEY_MODE = "perf_mode";
    private static final String KEY_KEEP_ALIVE = "keep_alive";
    private static final String KEY_HOME_REOPEN = "home_on_reopen";
    private static final String KEY_AVOID_CUTOUT = "avoid_cutout";
    private static final String KEY_KEEP_FIRMWARE = "keep_downloaded_os";

    enum Mode {
        BALANCED(0, R.string.settings_perf_balanced, R.string.settings_perf_balanced_detail),
        WEAK_OPTIMIZED(1, R.string.settings_perf_weak, R.string.settings_perf_weak_detail),
        FULL_POWER(2, R.string.settings_perf_full, R.string.settings_perf_full_detail);

        final int nativeValue;
        final int label;
        final int detail;

        Mode(int nativeValue, int label, int detail) {
            this.nativeValue = nativeValue;
            this.label = label;
            this.detail = detail;
        }
    }

    private PerformanceProfile() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isMotorola() {
        return isMotorolaBuild(Build.MANUFACTURER, Build.BRAND, Build.MODEL);
    }

    static boolean isMotorolaBuild(String manufacturer, String brand, String model) {
        String m = manufacturer != null ? manufacturer.toLowerCase(Locale.ROOT) : "";
        String b = brand != null ? brand.toLowerCase(Locale.ROOT) : "";
        String md = model != null ? model.toLowerCase(Locale.ROOT) : "";
        return m.contains("motorola") || b.contains("motorola")
                || md.startsWith("moto ") || md.contains("motorola");
    }

    static boolean isWeakOrMidRange(Context c) {
        long mem = Setup.totalMemory(c);
        return mem <= (8600L * 1024L * 1024L) || isMotorola();
    }

    static Mode defaultModeFor(long totalMemoryBytes, String manufacturer, String brand, String model) {
        return (totalMemoryBytes <= (8600L * 1024L * 1024L) || isMotorolaBuild(manufacturer, brand, model))
                ? Mode.WEAK_OPTIMIZED : Mode.BALANCED;
    }

    static Mode current(Context c) {
        String saved = prefs(c).getString(KEY_MODE, null);
        if (saved != null) {
            try {
                return Mode.valueOf(saved);
            } catch (IllegalArgumentException ignored) { }
        }
        return defaultModeFor(Setup.totalMemory(c), Build.MANUFACTURER, Build.BRAND, Build.MODEL);
    }

    static void save(Context c, Mode mode) {
        prefs(c).edit().putString(KEY_MODE, mode.name()).apply();
    }

    static boolean keepAlive(Context c) {
        return prefs(c).getBoolean(KEY_KEEP_ALIVE, true);
    }

    static void setKeepAlive(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_KEEP_ALIVE, enabled).apply();
    }

    static boolean homeOnReopen(Context c) {
        return prefs(c).getBoolean(KEY_HOME_REOPEN, true);
    }

    static void setHomeOnReopen(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_HOME_REOPEN, enabled).apply();
    }

    static boolean avoidCutout(Context c) {
        return prefs(c).getBoolean(KEY_AVOID_CUTOUT, isMotorola());
    }

    static void setAvoidCutout(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_AVOID_CUTOUT, enabled).apply();
    }

    static boolean keepDownloadedOs(Context c) {
        return prefs(c).getBoolean(KEY_KEEP_FIRMWARE, false);
    }

    static void setKeepDownloadedOs(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_KEEP_FIRMWARE, enabled).apply();
    }

    /** Effective display backing scale (2x or 3x): weak/Moto G96 mode defaults to 2x unless overridden. */
    static int displayScale(Context c) {
        SharedPreferences displayPrefs = c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE);
        if (displayPrefs.contains(PhoneDisplay.SCALE)) {
            return displayPrefs.getInt(PhoneDisplay.SCALE, 3);
        }
        return current(c) == Mode.WEAK_OPTIMIZED ? 2 : 3;
    }

    /** Surface RAM allocation passed via --surface-ram to gpu-host. */
    static int surfaceRamMib(Context c, Mode mode) {
        return surfaceRamFor(Setup.totalMemory(c), mode);
    }

    static int surfaceRamFor(long totalMemoryBytes, Mode mode) {
        switch (mode) {
            case WEAK_OPTIMIZED:
                return totalMemoryBytes < (6500L * 1024L * 1024L) ? 384 : 512;
            case FULL_POWER:
                return totalMemoryBytes < (6500L * 1024L * 1024L) ? 768 : 1024;
            case BALANCED:
            default:
                return totalMemoryBytes < (8500L * 1024L * 1024L) ? 768 : 1024;
        }
    }

    /** Target guest cadence passed via --refresh at boot; 0 keeps caller fallback. */
    static int bootRefreshHz(Context c, Mode mode, float allowedDisplayHz) {
        return bootRefreshFor(Setup.totalMemory(c), mode, allowedDisplayHz);
    }

    static int bootRefreshFor(long totalMemoryBytes, Mode mode, float allowedDisplayHz) {
        if (allowedDisplayHz < 10f) return 0;
        int hz = Math.round(allowedDisplayHz);
        if (mode == Mode.FULL_POWER) return hz;
        if (mode == Mode.WEAK_OPTIMIZED) {
            int cap = totalMemoryBytes < (6500L * 1024L * 1024L) ? 60 : 90;
            return Math.min(hz, cap);
        }
        return hz;
    }
}
