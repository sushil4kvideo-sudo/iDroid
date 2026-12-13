// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import kotlin.math.abs

class HapticDetector(private val rate: Int, private val sink: Sink) {
    interface Sink {
        fun tap(strength: Float, hz: Float)
        fun sustain(strength: Float, hz: Float)
        fun sustainEnd()
    }

    private var now: Long = 0
    private var started: Long = -1
    private var lastLoud: Long = 0
    private var lastTap: Long = 0
    private var lobeStart: Long = 0
    private var lobeTop: Long = 0
    private var lobePeak = 0
    private var lobeSign = 0
    private var previousPeak = 0
    private var tapPeak = 0
    private var sustained = false
    private var windowPeak = 0
    private var windowStart: Long = 0
    private var toldAt: Long = 0
    private var told = 0f
    private var pitch = 0f

    fun feed(pcm: ByteArray, length: Int) {
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xff
            val hi = pcm[i + 1].toInt() shl 8
            sample((lo or hi).toShort().toInt())
            i += 2
        }
    }

    fun active(): Boolean = started >= 0

    fun end() {
        if (started >= 0 && sustained) sink.sustainEnd()
        started = -1
    }

    private fun ms(n: Int): Long = n.toLong() * rate / 1000L

    private fun sample(v: Int) {
        val t = now++
        val level = abs(v)
        if (level >= FLOOR) lastLoud = t
        if (started < 0) {
            if (level < FLOOR) return
            started = t
            lobeStart = t
            lastTap = t
            windowStart = t
            lobePeak = 0
            previousPeak = 0
            tapPeak = 0
            windowPeak = 0
            lobeSign = if (v < 0) -1 else 1
            sustained = false
            pitch = 0f
        } else if (t - lastLoud > ms(QUIET_MS)) {
            if (tapPeak == 0 && previousPeak > FAINT / 2) tap(previousPeak, pitch)
            end()
            return
        }
        if (tapPeak == 0 && previousPeak >= FAINT && t - started >= ms(RATTLE_MS)) tap(previousPeak, pitch)
        val sign = if (level < FLOOR) 0 else if (v < 0) -1 else 1
        if (sign != lobeSign && lobeSign != 0) endLobe(t)
        if (sign != lobeSign) {
            lobeSign = sign
            lobeStart = t
            lobePeak = 0
        }
        if (level > lobePeak) {
            lobePeak = level
            lobeTop = t
        }
        windowPeak = maxOf(windowPeak, level)
        if (tapPeak != 0 && t - windowStart >= ms(UPDATE_MS)) {
            val latest = maxOf(previousPeak, lobePeak)
            if (sustained) {
                sustain(t, windowPeak)
            } else if (t - lastLoud <= ms(SWING_MS) && latest >= STEADY * windowPeak) {
                sustain(t, latest)
            } else {
                windowPeak = 0
                windowStart = t
            }
        }
    }

    private fun tap(peak: Int, hz: Float) {
        sink.tap(minOf(1f, peak / FULL), hz)
        lastTap = lobeStart
        tapPeak = peak
        windowPeak = 0
        windowStart = now
    }

    private fun sustain(t: Long, peak: Int) {
        val strength = minOf(1f, peak / FULL)
        if (!sustained || abs(strength - told) > 0.08f || t - toldAt >= ms(AGAIN_MS)) {
            sink.sustain(strength, pitch)
            told = strength
            toldAt = t
        }
        sustained = true
        windowPeak = 0
        windowStart = t
    }

    private fun endLobe(t: Long) {
        val hz = (rate / 4f / maxOf(1L, t - lobeTop)).coerceIn(LOWEST_HZ, HIGHEST_HZ)
        pitch = if (pitch == 0f) hz else pitch + (hz - pitch) / 8f
        val first = tapPeak == 0
        val highest = if (first) maxOf(lobePeak, previousPeak) else lobePeak
        if (first && ((highest < FAINT && t - started < ms(LEAD_MS)) || (hz >= HIGHEST_HZ && t - started < ms(RATTLE_MS)))) {
            previousPeak = highest
            return
        }
        if (first || (t - lastTap >= ms(ATTACK_MS) && lobePeak > 2 * previousPeak && !sustained)) {
            tap(highest, hz)
        } else if (!sustained && t - lastTap >= ms(STEADY_MS) && lobePeak >= 0.75f * maxOf(tapPeak, previousPeak)) {
            sustain(t, lobePeak)
        }
        previousPeak = lobePeak
    }

    companion object {
        const val AGAIN_MS = 1000
        private const val FLOOR = 250
        private const val FULL = 24000f
        private const val FAINT = 1500
        private const val LEAD_MS = 12
        private const val RATTLE_MS = 4
        private const val QUIET_MS = 8
        private const val STEADY_MS = 24
        private const val ATTACK_MS = 15
        private const val UPDATE_MS = 30
        private const val STEADY = 0.7f
        private const val SWING_MS = 2
        private const val LOWEST_HZ = 60f
        private const val HIGHEST_HZ = 400f
    }
}
