// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class BatteryLink private constructor(private val app: Context) {
    private val lock = Object()
    private var last: ByteArray? = null
    private var fresh = false
    private var socket: LocalSocket? = null
    private var started = false
    @Volatile
    private var lastIntent: Intent? = null

    private fun begin() {
        if (started) return
        started = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                publish(intent)
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, filter)
        }
        val now = app.registerReceiver(null, filter)
        if (now != null) publish(now)
        Thread({ run() }, "battery-link").start()
    }

    private fun publish(i: Intent) {
        lastIntent = i
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val percent = (level * 100 / scale).coerceIn(0, 100)
        var status = i.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        var plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        if (Device.current(app) == Device.WATCH && !watchOnCharger(app)) {
            status = BatteryManager.BATTERY_STATUS_DISCHARGING
            plugged = 0
        }
        val bm = app.getSystemService(BatteryManager::class.java)
        val microamps = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE
        var current = if (microamps == Int.MIN_VALUE) 0 else abs(microamps / 1000)
        if (status != BatteryManager.BATTERY_STATUS_CHARGING) current = -current
        val microampHours = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: Int.MIN_VALUE
        val charge = if (microampHours == Int.MIN_VALUE || microampHours <= 0) -1 else microampHours / 1000
        val cycles = if (Build.VERSION.SDK_INT >= 34) i.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1) else -1
        val b = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(MAGIC)
        b.putInt(percent)
        b.putInt(status)
        b.putInt(plugged)
        b.putInt(if (i.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) 1 else 0)
        b.putInt(i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0))
        b.putInt(i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
        b.putInt(current)
        b.putInt(charge)
        b.putInt(cycles)
        synchronized(lock) {
            last = b.array()
            fresh = true
            lock.notifyAll()
        }
    }

    private fun run() {
        while (true) {
            var report: ByteArray?
            var s: LocalSocket?
            synchronized(lock) {
                while (!fresh) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                report = last
                fresh = false
                s = socket
            }
            try {
                val conn = s ?: connect()
                val out = conn.outputStream
                out.write(report)
                out.flush()
            } catch (_: IOException) {
                lost(s)
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun connect(): LocalSocket {
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress(socketPath(app).path, LocalSocketAddress.Namespace.FILESYSTEM))
            if (s.peerCredentials.uid != android.os.Process.myUid()) {
                throw IOException("unexpected battery socket peer")
            }
        } catch (e: IOException) {
            s.close()
            throw e
        }
        synchronized(lock) { socket = s }
        Thread({
            try {
                while (s.inputStream.read() >= 0) {
                }
            } catch (_: IOException) {
            }
            lost(s)
        }, "battery-link-watch").start()
        return s
    }

    private fun lost(s: LocalSocket?) {
        synchronized(lock) {
            if (socket != s) return
            socket = null
            fresh = true
            lock.notifyAll()
        }
        try { s?.close() } catch (_: IOException) {}
    }

    companion object {
        private const val MAGIC = 0x54424449 // 'IDBT'
        private var instance: BatteryLink? = null

        @JvmStatic
        fun socketPath(c: Context): File = File(Kernel.home(c), "battery.sock")

        @JvmStatic
        @Synchronized
        fun start(c: Context) {
            if (instance == null) instance = BatteryLink(c.applicationContext)
            instance?.begin()
        }

        @JvmStatic
        fun watchOnCharger(c: Context): Boolean = File(c.filesDir, "watch-on-charger").exists()

        @JvmStatic
        fun setWatchOnCharger(c: Context, on: Boolean) {
            val f = File(c.filesDir, "watch-on-charger")
            try {
                if (on) f.createNewFile() else f.delete()
            } catch (e: IOException) {
                Log.w("iDroid", "cannot keep the watch's charger setting", e)
            }
            synchronized(BatteryLink::class.java) {
                val inst = instance
                val intent = inst?.lastIntent
                if (inst != null && intent != null) inst.publish(intent)
            }
        }
    }
}
