// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Keep only the last unexpected exit, independent of the panel Activity lifetime. */
object ExitReport {
    private const val KEY = "latest"
    private var watched: Process? = null
    private var started: Long = 0
    private var owner: Context? = null

    @JvmStatic
    fun watch(context: Context, child: Process) {
        val app = context.applicationContext
        owner = app
        watched = child
        started = SystemClock.elapsedRealtime()
        Thread({
            try {
                child.waitFor()
                synchronized(Kernel::class.java) {
                    if (child == watched) finish()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "guest-exit").start()
    }

    @JvmStatic
    fun finish() {
        val c = owner
        owner = null
        val child = watched
        watched = null
        if (child == null || child.isAlive || c == null) return
        val code = child.exitValue()
        if (code != 0) {
            save(
                c,
                code,
                (SystemClock.elapsedRealtime() - started) / 1000,
                ExitSummary.category(Kernel.why(c))
            )
        }
    }

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("guest-exit", Context.MODE_PRIVATE)

    @JvmStatic
    @Synchronized
    fun save(c: Context, code: Int, seconds: Long, category: Int) {
        prefs(c).edit().clear()
            .putString(KEY, UUID.randomUUID().toString())
            .putString("version", UpdateCheck.currentVersion(c))
            .putInt("api", Build.VERSION.SDK_INT)
            .putString("system", Device.current(c).system)
            .putString("time", Instant.now().truncatedTo(ChronoUnit.MINUTES).toString())
            .putInt("code", code)
            .putLong("seconds", seconds)
            .putInt("category", category)
            .apply()
    }

    data class Snapshot(val id: String, val formattedText: String)

    @JvmStatic
    @Synchronized
    fun loadSnapshot(c: Context): Snapshot? {
        val p = prefs(c)
        val id = p.getString(KEY, null) ?: return null
        return Snapshot(id, format(c, p))
    }

    @JvmStatic
    @Synchronized
    fun clearIfMatches(c: Context, id: String) {
        if (id == prefs(c).getString(KEY, null)) {
            prefs(c).edit().clear().apply()
        }
    }

    private fun format(c: Context, p: SharedPreferences): String {
        val code = p.getInt("code", 0)
        val cats = c.resources.getStringArray(R.array.exit_categories)
        val catIdx = p.getInt("category", 0).coerceIn(0, cats.lastIndex)
        val detail = if (code == 0) {
            c.getString(R.string.exit_launch)
        } else {
            c.getString(R.string.exit_status, p.getLong("seconds", 0), code, cats[catIdx])
        }
        val sys = p.getString("system", if (p.getBoolean("watch", false)) "watchOS" else "iOS")
        return "iDroid ${p.getString("version", "")} / Android API ${p.getInt("api", 0)} / $sys\n" +
            "${p.getString("time", "")}\n$detail"
    }
}
