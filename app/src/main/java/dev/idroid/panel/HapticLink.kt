// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException

class HapticLink private constructor(c: Context) : Closeable {
    private val app: Context = c.applicationContext
    private val bound: LocalSocket = LocalSocket(LocalSocket.SOCKET_SEQPACKET)
    private val listener: LocalServerSocket
    private val haptics: Haptics = Haptics.of(c)
    @Volatile
    private var closed = false
    private var current: LocalSocket? = null

    init {
        val path = File(c.filesDir, "haptic.sock")
        path.delete()
        try {
            bound.bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
            listener = LocalServerSocket(bound.fileDescriptor)
        } catch (e: IOException) {
            bound.close()
            throw e
        }
        val t = Thread({ serve() }, "haptic-link")
        t.priority = Thread.MAX_PRIORITY
        t.start()
    }

    override fun close() {
        synchronized(this) {
            closed = true
            shutdown(bound.fileDescriptor)
            current?.let { shutdown(it.fileDescriptor) }
        }
    }

    private fun serve() {
        try {
            while (!closed) {
                val accepted = listener.accept()
                try {
                    accepted.use { peer ->
                        synchronized(this) {
                            if (closed) return@use
                            current = peer
                        }
                        if (peer.peerCredentials.uid == android.os.Process.myUid() && HomeReady.isSince(app, STARTED_MS)) {
                            play(peer.fileDescriptor)
                        }
                    }
                } catch (e: ErrnoException) {
                    Log.w(TAG, "haptic link", e)
                } catch (e: IOException) {
                    Log.w(TAG, "haptic link", e)
                } finally {
                    synchronized(this) { current = null }
                }
            }
        } catch (e: IOException) {
            if (!closed) Log.w(TAG, "haptic link closed", e)
        } finally {
            try { listener.close() } catch (_: IOException) {}
            try { bound.close() } catch (_: IOException) {}
        }
    }

    @Throws(ErrnoException::class)
    private fun play(fd: FileDescriptor) {
        val detector = HapticDetector(RATE, haptics)
        val record = ByteArray(1 shl 14)
        val poll = StructPollfd().apply {
            this.fd = fd
            this.events = OsConstants.POLLIN.toShort()
        }
        try {
            while (!closed) {
                if (Os.poll(arrayOf(poll), if (detector.active()) STOPPED_MS else -1) == 0) {
                    detector.end()
                    continue
                }
                val n = Os.read(fd, record, 0, record.size)
                if (n <= 0) return
                detector.feed(record, n)
            }
        } catch (_: InterruptedIOException) {
        } finally {
            detector.end()
        }
    }

    companion object {
        private const val TAG = "iDroidHaptic"
        private const val RATE = 48000
        private const val STOPPED_MS = 100
        private const val STARTED_MS = 3000L

        @JvmStatic
        fun open(c: Context): HapticLink? = try {
            HapticLink(c)
        } catch (e: IOException) {
            Log.w(TAG, "cannot serve haptics", e)
            null
        }

        private fun shutdown(fd: FileDescriptor) {
            try {
                Os.shutdown(fd, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
            }
        }
    }
}
