// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ContentResolver
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

class MotionSensors(context: Context, private val link: PanelLink) : SensorEventListener {
    private val resolver: ContentResolver = context.contentResolver
    private val manager: SensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensors = arrayOfNulls<Sensor>(4)
    private val micros = IntArray(6)
    private val thread = HandlerThread("motion-sensors").apply { start() }
    private val handler = Handler(thread.looper)

    private val rotation: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val rate: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val userAcceleration: Sensor? = manager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val gravity: Sensor?
    private val lastRate = FloatArray(3)
    private val lastAcceleration = FloatArray(3)
    private var rateTime: Long = 0
    private var accelerationTime: Long = 0
    private val quaternion = FloatArray(4)
    private var held = 0

    init {
        sensors[ACCELEROMETER] = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        sensors[GYRO] = first(Sensor.TYPE_GYROSCOPE_UNCALIBRATED, Sensor.TYPE_GYROSCOPE)
        sensors[MAGNETOMETER] = first(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED, Sensor.TYPE_MAGNETIC_FIELD)
        gravity = sensors[ACCELEROMETER]
    }

    private fun first(type: Int, otherwise: Int): Sensor? =
        manager.getDefaultSensor(type) ?: manager.getDefaultSensor(otherwise)

    @Synchronized
    fun rate(sensor: Int, us: Int) {
        if (sensor !in 1..5 || micros[sensor] == us) return
        when (sensor) {
            DEVICE_MOTION -> {
                if (rotation == null) return
                if (micros[sensor] != 0) manager.unregisterListener(motion)
                micros[sensor] = us
                if (us == 0) return
                val at = maxOf(us, FASTEST_US)
                manager.registerListener(motion, rotation, at, handler)
                rate?.let { manager.registerListener(motion, it, at, handler) }
                userAcceleration?.let { manager.registerListener(motion, it, at, handler) }
            }
            ORIENTATION -> {
                if (gravity == null) return
                if (micros[sensor] != 0) manager.unregisterListener(orientation)
                micros[sensor] = us
                held = 0
                if (us != 0) manager.registerListener(orientation, gravity, SensorManager.SENSOR_DELAY_UI, handler)
            }
            else -> {
                val target = sensors[sensor] ?: return
                if (micros[sensor] != 0) manager.unregisterListener(this, target)
                micros[sensor] = us
                if (us != 0) manager.registerListener(this, target, maxOf(us, FASTEST_US), handler)
            }
        }
    }

    @Synchronized
    fun off() {
        manager.unregisterListener(this)
        manager.unregisterListener(motion)
        manager.unregisterListener(orientation)
        micros.fill(0)
    }

    fun quit() {
        off()
        thread.quitSafely()
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        val nanos = e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime())
        when (e.sensor) {
            sensors[ACCELEROMETER] -> link.sensor(nanos, ACCELEROMETER, -v[0] / G, -v[1] / G, -v[2] / G)
            sensors[GYRO] -> link.sensor(nanos, GYRO, v[0], v[1], v[2])
            sensors[MAGNETOMETER] -> link.sensor(nanos, MAGNETOMETER, v[0], v[1], v[2])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    private val motion = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            if (e.sensor == rate) {
                System.arraycopy(e.values, 0, lastRate, 0, 3)
                rateTime = e.timestamp
                return
            }
            if (e.sensor == userAcceleration) {
                for (i in 0..2) lastAcceleration[i] = -e.values[i] / G
                accelerationTime = e.timestamp
                return
            }
            SensorManager.getQuaternionFromVector(quaternion, e.values)
            val m = FloatArray(10)
            m[0] = quaternion[1]
            m[1] = quaternion[2]
            m[2] = quaternion[3]
            m[3] = quaternion[0]
            if (abs(e.timestamp - rateTime) < 100_000_000L) System.arraycopy(lastRate, 0, m, 4, 3)
            if (abs(e.timestamp - accelerationTime) < 100_000_000L) System.arraycopy(lastAcceleration, 0, m, 7, 3)
            link.deviceMotion(e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()), m)
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    private val orientation = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val now = if (Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 0) {
                1
            } else {
                fromGravity(e.values)
            }
            if (now == held) return
            held = now
            link.sensor(e.timestamp - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()), ORIENTATION, now.toFloat(), 0f, 0f)
        }

        private fun fromGravity(v: FloatArray): Int {
            val x = -v[0] / G
            val y = -v[1] / G
            val z = -v[2] / G
            val g = sqrt(x * x + y * y + z * z)
            if (g < 0.8f || g > 1.2f) return held
            var now = held
            if (hypot(x.toDouble(), y.toDouble()) > 0.5 * g) {
                val angle = Math.toDegrees(atan2(x.toDouble(), -y.toDouble()))
                if (held < 1 || held > 4 || distance(angle, ANGLES[held]) > 60) {
                    now = 1
                    for (o in 2..4) {
                        if (distance(angle, ANGLES[o]) < distance(angle, ANGLES[now])) now = o
                    }
                }
            } else if (abs(z) > 0.9f * g) {
                now = if (z < 0) 5 else 6
            }
            return now
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}
    }

    companion object {
        const val ACCELEROMETER = 1
        const val GYRO = 2
        const val MAGNETOMETER = 3
        const val DEVICE_MOTION = 4
        const val ORIENTATION = 5
        private const val FASTEST_US = 5000
        private const val G = SensorManager.GRAVITY_EARTH
        private val ANGLES = doubleArrayOf(0.0, 0.0, 180.0, -90.0, 90.0)

        private fun distance(a: Double, b: Double): Double {
            val d = abs(a - b) % 360.0
            return if (d > 180.0) 360.0 - d else d
        }
    }
}
