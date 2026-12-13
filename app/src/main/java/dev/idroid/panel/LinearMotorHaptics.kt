// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import kotlin.math.roundToInt

class LinearMotorHaptics private constructor(c: Context) : Haptics(c) {
    private val motor: Any = c.getSystemService("linearmotor") ?: throw ReflectiveOperationException("no linear motor")
    private val builder: Constructor<*>
    private val type: Method
    private val strength: Method
    private val setting: Method
    private val async: Method
    private val build: Method
    private val vibrate: Method
    private var failed = false

    init {
        val effect = Class.forName("com.oplus.os.WaveformEffect")
        val b = Class.forName("com.oplus.os.WaveformEffect\$Builder")
        builder = b.getConstructor()
        type = b.getMethod("setEffectType", Int::class.javaPrimitiveType)
        strength = b.getMethod("setEffectStrength", Int::class.javaPrimitiveType)
        setting = b.getMethod("setStrengthSettingEnabled", Boolean::class.javaPrimitiveType)
        async = b.getMethod("setAsynchronous", Boolean::class.javaPrimitiveType)
        build = b.getMethod("build")
        vibrate = motor.javaClass.getMethod("vibrate", effect)
    }

    override fun tap(strength: Float, hz: Float) {
        if (failed) {
            super.tap(strength, hz)
            return
        }
        try {
            val b = builder.newInstance()
            type.invoke(b, CLICK)
            this.strength.invoke(b, strengthFor(strength))
            setting.invoke(b, false)
            async.invoke(b, true)
            vibrate.invoke(motor, build.invoke(b))
        } catch (e: Throwable) {
            if (e is ReflectiveOperationException || e is RuntimeException || e is LinkageError) {
                Log.w(TAG, "linear motor", e)
                failed = true
                super.tap(strength, hz)
            } else throw e
        }
    }

    companion object {
        private const val CLICK = 1
        private const val WEAKEST = 800
        private const val STRONGEST = 2400

        @JvmStatic
        fun create(c: Context): LinearMotorHaptics? = try {
            val features = Class.forName("com.oplus.content.OplusFeatureConfigManager")
            val manager = features.getMethod("getInstance").invoke(null)
            if (features.getMethod("hasFeature", String::class.java)
                    .invoke(manager, "oplus.software.vibrator_lmvibrator") != true
            ) null else LinearMotorHaptics(c)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }

        private fun strengthFor(s: Float): Int =
            minOf(800f + 4000f * s, 1250f + 1250f * s).roundToInt().coerceIn(WEAKEST, STRONGEST)
    }
}
