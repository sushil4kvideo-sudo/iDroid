// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import kotlin.math.roundToInt

/** The phone's logical size and the pixels drawn per point, fixed for one boot. */
class PhoneDisplay(requested: Int, quality: Int) {
    @JvmField
    val points: Int
    @JvmField
    val scale: Int
    @JvmField
    val width: Int
    @JvmField
    val height: Int

    init {
        var valid = 390
        for (w in WIDTHS) {
            if (w == requested) valid = w
        }
        points = valid
        scale = if (quality == 2) 2 else 3
        width = points * scale
        // Round in points first so both backing scales have the same layout and even pixels.
        height = 2 * (points * 422f / 390f).roundToInt() * scale
    }

    fun spec(): String = "${mode()}@$scale"

    fun effective(args: List<String>): PhoneDisplay? {
        val i = args.lastIndexOf("--phone-display")
        if (i < 0) return if (standard()) null else this
        if (i + 1 < args.size) {
            val target = args[i + 1]
            for (w in WIDTHS) {
                for (s in 2..3) {
                    val candidate = PhoneDisplay(w, s)
                    if (candidate.spec() == target) return candidate
                }
            }
        }
        throw IllegalArgumentException("Invalid --phone-display")
    }

    fun standard(): Boolean = points == 390 && scale == 3

    fun mode(): String = "${width}x${height}"

    companion object {
        const val PREFS = "phone-display"
        const val WIDTH = "points"
        const val SCALE = "scale"
        @JvmField
        val WIDTHS = intArrayOf(320, 346, 390, 460, 520)
    }
}
