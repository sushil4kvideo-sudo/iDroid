// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock

/** Live boot and display diagnostic formatter (sampled while panel is visible). */
object BootDiagnostics {
    @JvmField
    @Volatile
    var current: BootStats? = null

    @JvmStatic
    fun formatText(c: Context): String {
        val host = hostSection(c)
        val b = current ?: return c.getString(R.string.diag_none) + "\n\n" + host
        return bootSection(c, b) + "\n\n" + host
    }

    private fun bootSection(c: Context, b: BootStats): String {
        val now = SystemClock.elapsedRealtime()
        var started: Long
        var connected: Long
        var ready: Long
        var first: Long
        var last: Long
        var sampled: Long
        var fps: Long
        var ended: Boolean
        var gpu: Boolean
        synchronized(b) {
            started = b.launched
            connected = b.connected
            ready = b.ready
            first = b.first
            last = b.last
            sampled = b.sampled
            fps = b.fps
            ended = b.ended()
            gpu = b.gpu
        }
        val dash = "\u2014"
        return c.getString(
            R.string.diag_boot,
            if (ended) c.getString(R.string.diag_ended) else span(now, b.start),
            if (started < 0) dash else span(started, b.start),
            if (connected < 0) dash else span(connected, b.start),
            if (first < 0) dash else span(first, b.start),
            if (ready < 0) dash else span(ready, b.start),
            if (last < 0) dash else span(now, last),
            if (fps < 0) dash else fps.toString(),
            if (sampled < 0) dash else span(now, sampled),
            if (gpu) "GPU" else "CPU"
        )
    }

    private fun hostSection(c: Context): String {
        val am = c.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo()
        if (am != null) am.getMemoryInfo(mem)
        val mib = 1024L * 1024L
        var heat = "\u2014"
        if (Build.VERSION.SDK_INT >= 29) {
            val pm = c.getSystemService(PowerManager::class.java)
            if (pm != null) {
                val names = c.resources.getStringArray(R.array.diag_heat)
                val status = pm.currentThermalStatus
                if (status >= 0 && status < names.size) heat = names[status]
            }
        }
        return c.getString(R.string.diag_host, mem.availMem / mib, mem.totalMem / mib, heat)
    }

    private fun span(to: Long, from: Long): String {
        val d = maxOf(0L, to - from)
        return if (d < 10000L) String.format(java.util.Locale.ROOT, "%.1f s", d / 1000.0)
        else (d / 1000L).toString() + " s"
    }
}
