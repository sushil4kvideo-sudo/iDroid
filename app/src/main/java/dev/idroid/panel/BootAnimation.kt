// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * What the panel shows while iOS is not there yet, and what this project is: iOS inside
 * Android. An Android robot stands there and holds up a hand; a white apple drops into
 * it; the robot tips its head open like a lid and throws the apple in, the lid shuts,
 * and the apple shows on the robot's belly, where it stays.
 */
class BootAnimation {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = ANTENNA_WIDTH
    }
    private val body = Path()
    private val apple = Path()

    init {
        body.addRoundRect(
            -HALF, BODY_TOP, HALF, BOTTOM,
            floatArrayOf(0f, 0f, 0f, 0f, CORNER, CORNER, CORNER, CORNER),
            Path.Direction.CW
        )
        val whole = Path().apply {
            moveTo(0f, -58f)
            cubicTo(14f, -58f, 22f, -84f, 48f, -84f)
            cubicTo(80f, -84f, 100f, -52f, 100f, -10f)
            cubicTo(100f, 38f, 72f, 96f, 40f, 96f)
            cubicTo(26f, 96f, 14f, 88f, 0f, 88f)
            cubicTo(-14f, 88f, -26f, 96f, -40f, 96f)
            cubicTo(-72f, 96f, -100f, 38f, -100f, -10f)
            cubicTo(-100f, -52f, -80f, -84f, -48f, -84f)
            cubicTo(-22f, -84f, -14f, -58f, 0f, -58f)
            close()
        }
        val bite = Path().apply {
            addCircle(-116f, -8f, 38f, Path.Direction.CW)
        }
        apple.op(whole, bite, Path.Op.DIFFERENCE)
        apple.moveTo(-4f, -52f)
        apple.cubicTo(-5f, -80f, -11f, -98f, -21f, -110f)
        apple.lineTo(-10f, -117f)
        apple.cubicTo(0f, -100f, 5f, -80f, 5f, -52f)
        apple.close()
        apple.moveTo(-1f, -86f)
        apple.cubicTo(8f, -106f, 32f, -117f, 50f, -113f)
        apple.cubicTo(43f, -96f, 23f, -80f, -1f, -86f)
        apple.close()
    }

    /** Draws the picture at `t` seconds, its origin at (cx, cy), `unit` pixels to a unit. */
    fun draw(c: Canvas, cx: Float, cy: Float, unit: Float, t: Float) {
        c.save()
        c.translate(cx, cy)
        c.scale(unit, unit)

        if (t >= APPLE_IN && t < SWALLOWED) drawApproach(c, t)
        val incoming = cubicOut(seg(t, 0f, ROBOT_IN))
        val grow = 0.94f + 0.06f * incoming
        val gulp = ring(t - SHUT_END, 7f, 16f)
        c.scale(grow * (1f + 0.035f * gulp), grow * (1f - 0.05f * gulp), 0f, BOTTOM)
        val green = (255 * incoming).toInt()
        drawHead(c, t, green)
        fill.color = GREEN
        fill.alpha = green
        c.drawPath(body, fill)

        val up = ARMS_UP * backOut(seg(t, OPEN, OPENED)) * (1f - smooth(seg(t, SHUT, SHUT_END + 0.25f)))
        var side = -1
        while (side <= 1) {
            c.save()
            c.rotate(if (side < 0) leftArm(t) else -up, side * ARM_X, BODY_TOP + ARM / 2f)
            c.drawRoundRect(
                side * ARM_X - ARM / 2f,
                BODY_TOP,
                side * ARM_X + ARM / 2f,
                ARM_BOTTOM,
                ARM / 2f,
                ARM / 2f,
                fill
            )
            c.restore()
            side += 2
        }
        if (t >= SHOW) {
            val breath = if (t < INTRO) 0f else 0.5f - 0.5f * fcos(TAU * (t - INTRO) / BREATH)
            drawApple(
                c, BELLY_X, BELLY_Y,
                lerp(0.7f, 1f, backOut(seg(t, SHOW, SHOWN))),
                0f,
                smooth(seg(t, SHOW, SHOW + 0.3f)) * (1f - 0.22f * breath)
            )
        }
        c.restore()
    }

    private fun drawApproach(c: Canvas, t: Float) {
        val x: Float
        val y: Float
        var turn = 0f
        if (t < CATCH) {
            x = handX(CATCH)
            val f = seg(t, APPLE_IN, CATCH)
            y = lerp(DROP_Y, handY(CATCH), f * f)
        } else if (t < HOP) {
            x = handX(t)
            y = handY(t)
        } else {
            val u = seg(t, HOP, SWALLOWED)
            val v = 1f - u
            val x0 = handX(HOP)
            val y0 = handY(HOP)
            x = v * v * x0 + 2f * u * v * OVER_X + u * u * BELLY_X
            y = v * v * y0 + 2f * u * v * OVER_Y + u * u * BELLY_Y
            turn = -24f * fsin(TAU / 2f * u)
        }
        drawApple(c, x, y, 1f, turn, smooth(seg(t, APPLE_IN, APPLE_IN + 0.2f)))
    }

    private fun drawApple(c: Canvas, x: Float, y: Float, scale: Float, turn: Float, opacity: Float) {
        c.save()
        c.translate(x, y)
        c.rotate(turn)
        c.scale(APPLE_SCALE * scale, APPLE_SCALE * scale)
        fill.color = WHITE
        fill.alpha = (255 * opacity).toInt()
        c.drawPath(apple, fill)
        c.restore()
    }

    private fun drawHead(c: Canvas, t: Float, alpha: Int) {
        var lid = LID_OPEN * backOut(seg(t, OPEN, OPENED))
        if (t >= SHUT) {
            val u = seg(t, SHUT, SHUT_END)
            val dt = t - SHUT_END
            lid = LID_OPEN * (1f - u * u)
            if (dt > 0f && dt < 0.5f) {
                lid = 5f * exp(-9f * dt) * abs(fsin(17f * dt))
            }
        }
        val look = smooth(seg(t, LOOK, LOOK + 0.2f)) * (1f - smooth(seg(t, HOP + 0.2f, SWALLOWED)))
        var blink = if (t < INTRO) 1f else abs((t - INTRO) % BLINK_EVERY - BLINK_EVERY / 2f)
        for (at in BLINKS) blink = min(blink, abs(t - at))
        val open = if (blink < 0.08f) smooth(blink / 0.08f) else 1f

        c.save()
        c.rotate(lid, HALF, HEAD_Y)
        fill.color = GREEN
        fill.alpha = alpha
        c.drawArc(-HALF, HEAD_Y - HALF, HALF, HEAD_Y + HALF, 180f, 180f, true, fill)
        stroke.color = GREEN
        stroke.alpha = alpha
        c.drawLine(-ANTENNA_X, ANTENNA_Y, -ANTENNA_TIP_X, ANTENNA_TIP_Y, stroke)
        c.drawLine(ANTENNA_X, ANTENNA_Y, ANTENNA_TIP_X, ANTENNA_TIP_Y, stroke)
        fill.color = WHITE
        fill.alpha = alpha
        var side = -1
        while (side <= 1) {
            val x = side * EYE_X - 4f * look
            val y = EYE_Y - 3f * look
            c.drawOval(x - EYE, y - EYE * open, x + EYE, y + EYE * open, fill)
            side += 2
        }
        c.restore()
    }

    companion object {
        const val INTRO = 4.3f
        const val WIDTH = 232f
        const val TOP = -150f
        const val BOTTOM = 74f

        private const val WHITE = 0xFFF5F5F7.toInt()
        private const val GREEN = 0xFF3DDC84.toInt()

        private const val ROBOT_IN = 0.5f
        private const val RAISE = 0.5f
        private const val RAISED = 0.95f
        private const val APPLE_IN = 0.65f
        private const val CATCH = 1.05f
        private const val LOOK = 0.8f
        private const val OPEN = 1.5f
        private const val OPENED = 1.9f
        private const val WIND = 1.72f
        private const val FLICK = 1.87f
        private const val HOP = 1.95f
        private const val SWALLOWED = 2.5f
        private const val SHUT = 2.5f
        private const val SHUT_END = 2.7f
        private const val SHOW = 3.1f
        private const val SHOWN = 3.7f
        private val BLINKS = floatArrayOf(1.3f, 3.95f)
        private const val BLINK_EVERY = 4.2f
        private const val BREATH = 2.8f

        private const val HALF = 84f
        private const val BODY_TOP = -44f
        private const val CORNER = 34f
        private const val HEAD_Y = -52f
        private const val ARM_X = 104f
        private const val ARM = 24f
        private const val ARM_BOTTOM = 40f
        private const val ARMS_UP = 26f
        private const val HOLD = 135f
        private const val THROWN = 160f
        private const val ARM_LENGTH = 60f
        private const val ON_HAND_X = 10f
        private const val ON_HAND_Y = -53f
        private const val EYE_X = 37f
        private const val EYE_Y = -90f
        private const val EYE = 8.8f
        private const val ANTENNA_X = 40f
        private const val ANTENNA_Y = -119f
        private const val ANTENNA_TIP_X = 56.4f
        private const val ANTENNA_TIP_Y = -149.9f
        private const val ANTENNA_WIDTH = 8.4f
        private const val LID_OPEN = 62f
        private const val APPLE_SCALE = 0.47f
        private const val DROP_Y = -330f
        private const val OVER_X = -50f
        private const val OVER_Y = -330f
        private const val BELLY_X = 0f
        private const val BELLY_Y = 22f
        private const val TAU = (2.0 * Math.PI).toFloat()

        private fun fsin(a: Float): Float = sin(a.toDouble()).toFloat()
        private fun fcos(a: Float): Float = cos(a.toDouble()).toFloat()
        private fun lerp(a: Float, b: Float, u: Float): Float = a + (b - a) * u
        private fun seg(t: Float, from: Float, to: Float): Float = max(0f, min(1f, (t - from) / (to - from)))
        private fun smooth(u: Float): Float = u * u * (3f - 2f * u)
        private fun cubicOut(u: Float): Float = 1f - (1f - u) * (1f - u) * (1f - u)

        private fun backOut(u: Float): Float {
            val v = u - 1f
            return 1f + v * v * (2.7f * v + 1.7f)
        }

        private fun ring(dt: Float, damping: Float, speed: Float): Float =
            if (dt < 0f || dt > 0.8f) 0f else exp(-damping * dt) * fcos(speed * dt)

        private fun leftArm(t: Float): Float {
            if (t < WIND) {
                val dt = t - CATCH
                val knock = if (dt in 0f..0.6f) -14f * exp(-6f * dt) * fsin(14f * dt) else 0f
                return HOLD * backOut(seg(t, RAISE, RAISED)) + knock
            }
            if (t < FLICK) return HOLD - 12f * smooth(seg(t, WIND, FLICK))
            if (t < HOP) return lerp(HOLD - 12f, THROWN, smooth(seg(t, FLICK, HOP)))
            return THROWN * (1f - smooth(seg(t, HOP, SHUT_END)))
        }

        private fun handX(t: Float): Float =
            -ARM_X - ARM_LENGTH * fsin(leftArm(t) * TAU / 360f) + ON_HAND_X

        private fun handY(t: Float): Float =
            BODY_TOP + ARM / 2f + ARM_LENGTH * fcos(leftArm(t) * TAU / 360f) + ON_HAND_Y
    }
}
