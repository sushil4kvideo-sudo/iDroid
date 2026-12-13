// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue

/**
 * The client end of ikernel's panel link: frames, panel power state, and motion sensor rates
 * come in; touches, button changes, and sensor samples go out.
 */
class PanelLink(private val listener: Listener, private val context: Context) {
    interface Listener {
        fun onFrame(width: Int, height: Int, pixels: ByteBuffer)
        fun onPower(on: Boolean)
        fun onRefreshRate(hz: Int)
        fun onConnection(source: PanelLink, connected: Boolean)
    }

    private var sensors: MotionSensors? = null
    private val outgoing = LinkedBlockingQueue<ByteArray>()
    @Volatile
    private var running = true
    private var started = false
    private var port = PORT
    @Volatile
    private var socket: Socket? = null
    private var touchTime: Long = 0
    @Volatile
    private var ringer = true
    private var reader: Thread? = null
    private var writer: Thread? = null

    @Synchronized
    fun start(port: Int) {
        if (!running || started || port <= 0) return
        this.port = port
        started = true
        sensors = MotionSensors(context, this)
        reader = Thread({ readLoop() }, "panel-link-in").also { it.start() }
        writer = Thread({ writeLoop() }, "panel-link-out").also { it.start() }
    }

    fun stop() {
        var s: Socket?
        var r: Thread?
        var w: Thread?
        var ms: MotionSensors?
        synchronized(this) {
            running = false
            s = socket
            r = reader
            w = writer
            ms = sensors
        }
        try { s?.close() } catch (_: IOException) {}
        r?.interrupt()
        w?.interrupt()
        ms?.quit()
    }

    @Synchronized
    fun touch(nanos: Long, finger: Int, phase: Int, x: Float, y: Float) {
        if (nanos != touchTime) {
            touchTime = nanos
            send(packet(TIME).putLong(nanos).putLong(0))
        }
        send(packet(TOUCH).putInt(finger).putInt(phase).putFloat(x).putFloat(y))
    }

    @Synchronized
    fun sensor(nanos: Long, sensor: Int, x: Float, y: Float, z: Float) {
        if (sensor != MotionSensors.ORIENTATION && outgoing.size > 8) return
        time(nanos)
        send(packet(SENSOR).putInt(sensor).putFloat(x).putFloat(y).putFloat(z))
    }

    @Synchronized
    fun deviceMotion(nanos: Long, m: FloatArray) {
        if (outgoing.size > 8) return
        time(nanos)
        val b = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(DEVICE_MOTION)
        for (v in m) b.putFloat(v)
        send(b.putInt(0))
    }

    private fun time(nanos: Long) {
        if (nanos != touchTime) {
            touchTime = nanos
            send(packet(TIME).putLong(nanos).putLong(0))
        }
    }

    fun key(usage: Int, down: Boolean) {
        hidKey(PAGE_CONSUMER, usage, down)
    }

    fun hidKey(page: Int, usage: Int, down: Boolean) {
        send(packet(KEY).putInt(page).putInt(usage).putInt(if (down) 1 else 0).putInt(0))
    }

    fun ringer(ring: Boolean) {
        ringer = ring
        sendRinger()
    }

    private fun sendRinger() {
        send(packet(KEY).putInt(0x0B).putInt(0x2E).putInt(if (ringer) 1 else 0).putInt(0))
    }

    fun wheel(turn: Float) {
        send(packet(WHEEL).putFloat(turn).putInt(0).putInt(0).putInt(0))
    }

    private fun send(packet: ByteBuffer) {
        if (socket != null) outgoing.offer(packet.array())
    }

    private fun readLoop() {
        var pixels: ByteBuffer? = null
        val header = ByteArray(16)
        while (running) {
            var notified = false
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 1000)
                    s.tcpNoDelay = true
                    synchronized(this) {
                        if (!running) return@use
                        outgoing.clear()
                        touchTime = 0
                        socket = s
                    }
                    if (DisplayLink.LOADED) send(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0))
                    sendRinger()
                    listener.onConnection(this, true)
                    notified = true
                    val input = DataInputStream(s.getInputStream())
                    while (running) {
                        input.readFully(header)
                        val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                        val magic = h.getInt()
                        val a = h.getInt()
                        val b = h.getInt()
                        when {
                            magic == POWER -> {
                                if (b > 0) listener.onRefreshRate(b)
                                listener.onPower(a != 0)
                            }
                            magic == SENSOR_RATE -> sensors?.rate(a, b)
                            magic == FRAME && a > 0 && b > 0 && a <= 8192 && b <= 8192 -> {
                                val size = a * b * 4
                                val buf = pixels?.takeIf { it.capacity() == size }
                                    ?: ByteBuffer.allocate(size).also { pixels = it }
                                input.readFully(buf.array(), 0, size)
                                buf.rewind()
                                listener.onFrame(a, b, buf)
                            }
                            else -> throw IOException("unexpected message ${Integer.toHexString(magic)}")
                        }
                    }
                }
            } catch (_: IOException) {
            } finally {
                sensors?.off()
                synchronized(this) { socket = null }
                if (notified) listener.onConnection(this, false)
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun writeLoop() {
        while (running) {
            try {
                val pkt = outgoing.take()
                val s = socket ?: continue
                val out = s.getOutputStream()
                out.write(pkt)
                out.flush()
            } catch (_: InterruptedException) {
                return
            } catch (_: IOException) {
            }
        }
    }

    companion object {
        const val PORT = 27042
        private const val FRAME = 0x42464449 // 'IDFB'
        const val POWER = 0x57504449 // 'IDPW'
        private const val TOUCH = 0x43544449 // 'IDTC'
        private const val KEY = 0x594B4449 // 'IDKY'
        private const val WHEEL = 0x52434449 // 'IDCR'
        private const val TIME = 0x4D544449 // 'IDTM'
        private const val NO_PICTURES = 0x504E4449 // 'IDNP'
        private const val SENSOR_RATE = 0x52534449 // 'IDSR'
        private const val SENSOR = 0x4E534449 // 'IDSN'
        private const val DEVICE_MOTION = 0x4D444449 // 'IDDM'

        const val DOWN = 0
        const val MOVE = 1
        const val UP = 2
        const val CANCEL = 3

        const val PAGE_KEYBOARD = 0x07
        const val PAGE_CONSUMER = 0x0C
        const val USAGE_POWER = 0x30
        const val USAGE_VOLUME_UP = 0xE9
        const val USAGE_VOLUME_DOWN = 0xEA
        const val USAGE_HOME = 0x40

        private fun packet(magic: Int): ByteBuffer =
            ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(magic)
    }
}
