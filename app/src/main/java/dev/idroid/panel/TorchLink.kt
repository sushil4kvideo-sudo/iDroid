// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.annotation.TargetApi
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TorchLink private constructor(private val app: Context) {
    private val lock = Object()
    private val hwLock = Object()
    private val state = TorchLinkState()
    private var cm: CameraManager? = null
    @Volatile
    private var callbackHandler: Handler? = null
    private var cameraId: String? = null
    private var maxStrength = 0
    private var lastStatus: ByteArray? = null
    private var fresh = false
    private var socket: LocalSocket? = null
    private var started = false

    private fun begin() {
        if (started) return
        started = true
        cm = app.getSystemService(CameraManager::class.java)
        probeHardware()
        synchronized(lock) { state.configureHardware(cameraId != null, maxStrength) }
        publishStatus()
        val manager = cm
        val cid = cameraId
        if (manager != null && cid != null) {
            val cbThread = HandlerThread("torch-callback").apply { start() }
            val handler = Handler(cbThread.looper)
            callbackHandler = handler
            try {
                manager.registerTorchCallback(object : CameraManager.TorchCallback() {
                    override fun onTorchModeUnavailable(id: String) {
                        if (cid != id) return
                        synchronized(lock) { state.onTorchModeUnavailable() }
                        publishStatus()
                    }

                    override fun onTorchModeChanged(id: String, enabled: Boolean) {
                        if (cid != id) return
                        val cur = if (enabled) {
                            if (Build.VERSION.SDK_INT >= 33 && maxStrength > 1) readStrengthLevel() else 1
                        } else 0
                        val publish: Boolean
                        synchronized(lock) { publish = state.onTorchModeChanged(enabled, cur) }
                        if (publish) publishStatus()
                    }

                    override fun onTorchStrengthLevelChanged(id: String, newStrengthLevel: Int) {
                        if (cid != id) return
                        synchronized(lock) { state.onTorchStrengthLevelChanged(newStrengthLevel) }
                        publishStatus()
                    }
                }, handler)
            } catch (e: RuntimeException) {
                callbackHandler = null
                cbThread.quitSafely()
                Log.w(TAG, "cannot register torch callback", e)
            }
        }
        Thread({ run() }, "torch-link").start()
    }

    private fun probeHardware() {
        val manager = cm ?: return
        var fallbackId: String? = null
        var fallbackMax = 0
        try {
            for (id in manager.cameraIdList) {
                val cc = manager.getCameraCharacteristics(id)
                val has = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
                if (has != true) continue
                val max = maxStrengthFor(cc)
                val facing = cc.get(CameraCharacteristics.LENS_FACING)
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = id
                    maxStrength = max
                    return
                }
                if (fallbackId == null) {
                    fallbackId = id
                    fallbackMax = max
                }
            }
        } catch (e: CameraAccessException) {
            Log.w(TAG, "cannot query camera flash", e)
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot query camera flash", e)
        }
        cameraId = fallbackId
        maxStrength = fallbackMax
    }

    @TargetApi(33)
    private fun readStrengthLevel(): Int = try {
        val level = cm!!.getTorchStrengthLevel(cameraId!!)
        if (level > 0) minOf(maxStrength, level) else maxStrength
    } catch (_: Exception) {
        maxStrength
    }

    @TargetApi(33)
    @Throws(CameraAccessException::class)
    private fun turnOnWithStrengthApi33(strengthLevel: Int) {
        cm!!.turnOnTorchWithStrengthLevel(cameraId!!, strengthLevel)
    }

    private fun publishStatus() {
        synchronized(lock) {
            lastStatus = state.encodeStatus()
            fresh = true
            lock.notifyAll()
        }
    }

    private fun postOwnershipBarrier(epoch: Long) {
        val h = callbackHandler
        if (h != null) {
            h.post {
                synchronized(lock) { state.onOwnershipBarrier(epoch) }
            }
        } else {
            synchronized(lock) { state.onOwnershipBarrier(epoch) }
        }
    }

    private fun applyRequest(s: LocalSocket, rawOp: Int, level: Float) {
        var op = rawOp
        if (op == REQUEST_ON && (level.isNaN() || level.isInfinite() || level <= 0.0f)) {
            op = REQUEST_OFF
        }
        synchronized(hwLock) {
            synchronized(lock) {
                if (socket != s) return
            }
            if (op == REQUEST_RELEASE) {
                turnOffIfOwnedLocked()
                publishStatus()
                return
            }
            val manager = cm
            val cid = cameraId
            if (manager == null || cid == null) {
                publishStatus()
                return
            }
            var expectOffCb = false
            try {
                if (op == REQUEST_ON) {
                    var target = TorchLinkState.levelToStrength(level, maxStrength)
                    if (Build.VERSION.SDK_INT >= 33 && maxStrength > 1) {
                        turnOnWithStrengthApi33(target)
                    } else {
                        manager.setTorchMode(cid, true)
                        target = 1
                    }
                    val epoch: Long
                    synchronized(lock) { epoch = state.onLocalOnSucceeded(target) }
                    postOwnershipBarrier(epoch)
                } else {
                    synchronized(lock) { expectOffCb = state.beginLocalOff(callbackHandler != null) }
                    manager.setTorchMode(cid, false)
                    synchronized(lock) { state.finishLocalOff() }
                }
            } catch (e: Exception) {
                Log.w(TAG, "cannot set torch mode ($op)", e)
                synchronized(lock) { state.failLocalOp(e is CameraAccessException, expectOffCb) }
            }
        }
        publishStatus()
    }

    private fun turnOffIfOwned() {
        synchronized(hwLock) { turnOffIfOwnedLocked() }
    }

    private fun turnOffIfOwnedLocked() {
        val releaseAction: Int
        synchronized(lock) {
            releaseAction = state.beginReleaseIfOwned(callbackHandler != null, cm != null && cameraId != null)
        }
        if (releaseAction == TorchLinkState.RELEASE_NOOP) return
        try {
            cm!!.setTorchMode(cameraId!!, false)
            synchronized(lock) { state.finishReleaseOff() }
        } catch (e: Exception) {
            synchronized(lock) { state.failReleaseOff(releaseAction == TorchLinkState.RELEASE_OFF_EXPECT_CB) }
            Log.w(TAG, "cannot turn torch off", e)
        }
    }

    private fun run() {
        while (true) {
            var status: ByteArray? = null
            var s: LocalSocket? = null
            var interrupted = false
            synchronized(lock) {
                while (!fresh) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        interrupted = true
                        break
                    }
                }
                if (!interrupted) {
                    status = lastStatus
                    fresh = false
                    s = socket
                }
            }
            if (interrupted) {
                turnOffIfOwned()
                return
            }
            try {
                val conn = s ?: connect()
                val out = conn.outputStream
                out.write(status)
                out.flush()
            } catch (_: IOException) {
                lost(s)
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    turnOffIfOwned()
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
                throw IOException("unexpected torch socket peer")
            }
        } catch (e: IOException) {
            s.close()
            throw e
        }
        synchronized(lock) { socket = s }
        Thread({ readLoop(s) }, "torch-link-rx").start()
        return s
    }

    private fun readLoop(s: LocalSocket) {
        val pkt = ByteArray(12)
        try {
            val input = s.inputStream
            while (true) {
                var have = 0
                while (have < pkt.size) {
                    val n = input.read(pkt, have, pkt.size - have)
                    if (n < 0) return
                    have += n
                }
                val b = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
                val magic = b.getInt()
                if (magic != REQUEST_MAGIC) return
                val op = b.getInt()
                val level = b.getFloat()
                if (op != REQUEST_OFF && op != REQUEST_ON && op != REQUEST_RELEASE) return
                applyRequest(s, op, level)
            }
        } catch (_: IOException) {
        } finally {
            lost(s)
        }
    }

    private fun lost(s: LocalSocket?) {
        var dropped = false
        synchronized(hwLock) {
            synchronized(lock) {
                if (socket != s) return
                socket = null
                fresh = true
                dropped = s != null
                lock.notifyAll()
            }
            if (dropped) turnOffIfOwnedLocked()
        }
        try { s?.close() } catch (_: IOException) {}
    }

    companion object {
        private const val TAG = "iDroid"
        const val REQUEST_MAGIC = 0x52544449 // 'IDTR'
        const val REQUEST_OFF = 0
        const val REQUEST_ON = 1
        const val REQUEST_RELEASE = 2
        private var instance: TorchLink? = null

        @JvmStatic
        fun socketPath(c: Context): File = File(Kernel.home(c), "torch.sock")

        @JvmStatic
        @Synchronized
        fun start(c: Context) {
            if (instance == null) instance = TorchLink(c.applicationContext)
            instance?.begin()
        }

        @JvmStatic
        fun turnOff() {
            val t = synchronized(TorchLink::class.java) { instance }
            t?.turnOffIfOwned()
        }

        private fun maxStrengthFor(cc: CameraCharacteristics): Int {
            if (Build.VERSION.SDK_INT >= 33) {
                val max = maxStrengthApi33(cc)
                if (max != null && max > 1) return max
            }
            return 1
        }

        @TargetApi(33)
        private fun maxStrengthApi33(cc: CameraCharacteristics): Int? =
            cc.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL)
    }
}
