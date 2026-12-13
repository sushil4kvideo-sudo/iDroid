// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

/** One local boot. All timestamps are elapsedRealtime milliseconds. */
class BootStats(now: Long, baseline: Long) {
    @JvmField
    val start: Long = now
    @JvmField
    var launched: Long = -1
    @JvmField
    var connected: Long = -1
    @JvmField
    var ready: Long = -1
    @JvmField
    var first: Long = -1
    @JvmField
    var last: Long = -1
    @JvmField
    var sampled: Long = -1
    @JvmField
    var fps: Long = -1
    @JvmField
    var failed: Boolean = false
    @JvmField
    var gpu: Boolean = false
    @JvmField
    var child: Process? = null

    private var frames: Long = baseline
    private var since: Long = now

    @Synchronized
    fun ended(): Boolean = failed || (child?.isAlive == false)

    @Synchronized
    fun sample(now: Long, count: Long) {
        if (now <= since) return
        if (count > frames) {
            if (first < 0) first = now
            last = now
        }
        if (now - since >= 500 && count >= frames) {
            fps = Math.round((count - frames) * 1000.0 / (now - since))
            sampled = now
        }
        frames = count
        since = now
    }

    @Synchronized
    fun resume(now: Long, count: Long) {
        since = now
        frames = count
    }

    @Synchronized
    fun connection(now: Long) {
        if (connected < 0) connected = now
    }

    @Synchronized
    fun home(now: Long) {
        if (ready < 0) ready = now
    }

    companion object {
        @JvmStatic
        fun requestsGpu(command: List<String>): Boolean {
            var i = 1
            while (i + 1 < command.size && command[i].startsWith("-")) {
                if ("--gpu" == command[i] && command[i + 1].isNotEmpty()) return true
                i += 2
            }
            return false
        }
    }
}
