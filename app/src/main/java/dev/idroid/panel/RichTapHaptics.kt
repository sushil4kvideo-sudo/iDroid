// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.os.Build
import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

class RichTapHaptics private constructor(c: Context) : Haptics(c) {
    private val create: Method
    private val start: Method
    private val stop: Method
    private val player: Constructor<*>
    private var tapPlayer: Any? = null
    private var failed = false

    init {
        val effect = Class.forName("android.os.DynamicEffect")
        val p = Class.forName("android.os.HapticPlayer")
        if (p.getMethod("isAvailable").invoke(null) != true || !supportsHe1(p)) {
            throw ReflectiveOperationException("HE 1 not available")
        }
        create = effect.getMethod("create", String::class.java)
        player = p.getConstructor(effect)
        start = p.getMethod("start", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        stop = p.getMethod("stop")
    }

    private fun newPlayer(event: String): Any =
        player.newInstance(create.invoke(null, "{\"Metadata\":{\"Version\":1},\"Pattern\":[{\"Event\":$event}]}"))

    override fun tap(strength: Float, hz: Float) {
        if (failed) {
            super.tap(strength, hz)
            return
        }
        try {
            tapPlayer = newPlayer(
                String.format(
                    Locale.ROOT,
                    "{\"Type\":\"transient\",\"RelativeTime\":0,\"Parameters\":{\"Intensity\":%d,\"Frequency\":%d}}",
                    maxOf(1, (100f * sqrt(strength)).roundToInt()),
                    frequency(hz)
                )
            )
            start.invoke(tapPlayer, 1, 0, 255)
        } catch (e: Throwable) {
            if (e is ReflectiveOperationException || e is RuntimeException || e is LinkageError) {
                Log.w(TAG, "RichTap tap", e)
                failed = true
                stopTap()
                super.tap(strength, hz)
            } else throw e
        }
    }

    override fun sustain(strength: Float, hz: Float) {
        stopTap()
        super.sustain(strength, hz)
    }

    private fun stopTap() {
        val p = tapPlayer ?: return
        try {
            stop.invoke(p)
        } catch (e: Throwable) {
            if (e is ReflectiveOperationException || e is RuntimeException || e is LinkageError) {
                Log.w(TAG, "RichTap stop tap", e)
                failed = true
            } else throw e
        } finally {
            tapPlayer = null
        }
    }

    companion object {
        private const val HE_1_MIN_MAJOR = 0x16

        @JvmStatic
        fun create(c: Context): RichTapHaptics? = try {
            RichTapHaptics(c)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }

        private fun supportsHe1(player: Class<*>): Boolean = try {
            val major = player.getMethod("getMajorVersion").invoke(null) as Int
            major in HE_1_MIN_MAJOR..0xff
        } catch (_: NoSuchMethodException) {
            "Xiaomi".equals(Build.MANUFACTURER, ignoreCase = true) &&
                "2.0" == player.getMethod("getVersion").invoke(null)
        }

        private fun frequency(hz: Float): Int =
            (40 + (hz - 80) * 13 / 120).roundToInt().coerceIn(40, 53)
    }
}
