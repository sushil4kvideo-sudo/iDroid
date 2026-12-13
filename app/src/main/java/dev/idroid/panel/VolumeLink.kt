// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class VolumeLink(private val path: String, private val listener: Listener) {
    fun interface Listener {
        fun onVolume(volume: Float)
    }

    private val outgoing = LinkedBlockingQueue<Float>()
    @Volatile
    private var running = true
    @Volatile
    private var socket: LocalSocket? = null
    private var thread: Thread? = null

    fun set(volume: Float) {
        outgoing.offer(volume)
    }

    fun start() {
        thread = Thread({ run() }, "volume-link").also { it.start() }
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: IOException) {}
        thread?.interrupt()
    }

    private fun run() {
        val record = ByteArray(8)
        while (running) {
            val s = LocalSocket()
            try {
                s.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
                socket = s
                outgoing.clear()
                Thread({ write(s) }, "volume-link-out").start()
                val input = DataInputStream(s.inputStream)
                while (running) {
                    input.readFully(record)
                    val b = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
                    if (b.getInt() == MAGIC) listener.onVolume(b.getFloat())
                }
            } catch (_: IOException) {
            } finally {
                socket = null
                try { s.close() } catch (_: IOException) {}
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun write(s: LocalSocket) {
        try {
            val out = s.outputStream
            while (running && socket == s) {
                val v = outgoing.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                b.putInt(MAGIC).putFloat(v)
                out.write(b.array())
                out.flush()
            }
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
        }
    }

    companion object {
        private const val MAGIC = 0x4C564449 // 'IDVL'
    }
}
