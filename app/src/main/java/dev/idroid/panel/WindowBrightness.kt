// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.view.Window
import android.view.WindowManager

/** Overrides only the panel's own window. No WRITE_SETTINGS or global changes. */
object WindowBrightness {
    private const val KEY = "windowBrightness"
    private const val FOLLOW = "windowBrightnessFollowSystem"

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("panel", Context.MODE_PRIVATE)

    fun setWindowBrightness(w: Window, value: Int) {
        val p = w.attributes
        val level = if (value < 0) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        else maxOf(0.04f, value / 100f)
        if (p.screenBrightness == level) return
        p.screenBrightness = level
        w.attributes = p
    }

    fun followsSystem(c: Context): Boolean {
        val p = prefs(c)
        return p.getBoolean(FOLLOW, !p.contains(KEY))
    }

    fun customBrightness(c: Context): Int = prefs(c).getInt(KEY, 50).coerceIn(0, 100)

    fun setFollowsSystem(c: Context, follow: Boolean) {
        prefs(c).edit().putBoolean(FOLLOW, follow).apply()
    }

    fun setCustomBrightness(c: Context, value: Int) {
        prefs(c).edit().putInt(KEY, value.coerceIn(0, 100)).apply()
    }

    @JvmStatic
    fun apply(a: Activity) {
        val value = if (followsSystem(a)) -1 else customBrightness(a)
        setWindowBrightness(a.window, value)
    }
}
