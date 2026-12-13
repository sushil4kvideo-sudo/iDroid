// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Suppress("DEPRECATION")
open class Haptics(c: Context) : HapticDetector.Sink {
    private val vibrator: Vibrator = c.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    private val amplitude: Boolean = vibrator.hasAmplitudeControl()
    private val primitives: Boolean = Build.VERSION.SDK_INT >= 30 && vibrator.areAllPrimitivesSupported(
        VibrationEffect.Composition.PRIMITIVE_CLICK, VibrationEffect.Composition.PRIMITIVE_TICK
    )
    private val tapSupport: IntArray? = if (Build.VERSION.SDK_INT >= 30 && amplitude && !primitives) {
        vibrator.areEffectsSupported(*TAP_EFFECTS)
    } else null

    private var until = 0L
    private var amplitudeNow = 0

    private fun play(e: VibrationEffect) {
        try {
            vibrator.vibrate(e, ATTRIBUTES)
        } catch (x: RuntimeException) {
            Log.w(TAG, "vibrate", x)
        }
    }

    override fun tap(strength: Float, hz: Float) {
        val sharp = hz >= SHARP_HZ
        if (primitives) {
            play(
                VibrationEffect.startComposition().addPrimitive(
                    if (sharp && strength < 0.5f) VibrationEffect.Composition.PRIMITIVE_TICK
                    else VibrationEffect.Composition.PRIMITIVE_CLICK,
                    felt(strength)
                ).compose()
            )
            return
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val tap = when {
                strength < 0.45f -> 0
                strength < 0.85f -> 1
                else -> 2
            }
            if (!amplitude || (tapSupport != null && tapSupport[tap] == Vibrator.VIBRATION_EFFECT_SUPPORT_YES)) {
                play(VibrationEffect.createPredefined(TAP_EFFECTS[tap]))
                return
            }
        }
        if (amplitude) {
            play(VibrationEffect.createOneShot(if (sharp) 8 else 12, amplitude(strength)))
        } else {
            play(VibrationEffect.createOneShot((8 + 14 * strength).roundToInt().toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    override fun sustain(strength: Float, hz: Float) {
        val now = SystemClock.uptimeMillis()
        val a = if (amplitude) amplitude(strength) else VibrationEffect.DEFAULT_AMPLITUDE
        if (a == amplitudeNow && until - now > 2L * HapticDetector.AGAIN_MS) return
        play(VibrationEffect.createOneShot(LONG_MS.toLong(), a))
        amplitudeNow = a
        until = now + LONG_MS
    }

    override fun sustainEnd() {
        if (until != 0L) vibrator.cancel()
        until = 0L
    }

    companion object {
        const val TAG = "iDroidHaptic"
        private const val SHARP_HZ = 180f
        private val TAP_EFFECTS = intArrayOf(
            VibrationEffect.EFFECT_TICK, VibrationEffect.EFFECT_CLICK, VibrationEffect.EFFECT_HEAVY_CLICK
        )
        private const val LONG_MS = 10_000
        private val ATTRIBUTES = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        @JvmStatic
        fun of(c: Context): Haptics {
            var h = Haptics(c)
            if (h.vibrator.hasVibrator() && !h.primitives) {
                val makers: Haptics? = LinearMotorHaptics.create(c) ?: RichTapHaptics.create(c)
                if (makers != null) h = makers
            }
            Log.i(TAG, "played by ${h.javaClass.simpleName}")
            return h
        }

        private fun amplitude(strength: Float): Int =
            (255 * felt(strength)).roundToInt().coerceIn(1, 255)

        @JvmStatic
        fun felt(strength: Float): Float {
            val s = strength.coerceIn(0f, 1f)
            return 0.3f + 0.7f * sqrt(s)
        }
    }
}
