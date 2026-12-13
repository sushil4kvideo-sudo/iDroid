// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

object UpdateCheck {
    const val REPO = "sushil4kvideo-sudo/iDroid"
    private const val API = "https://api.github.com/repos/$REPO/releases?per_page=100"
    private const val PREFIX = "apk-build-"
    private const val APK_ASSET = "idroid.apk"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val PREFS = "update"
    private const val SKIPPED = "skipped"
    private const val LATER = "later-version"
    private const val LATER_UNTIL = "later-until"
    private const val LATER_FOR = 24L * 3600L * 1000L

    private var launched = false

    class Release(
        @JvmField val code: Long,
        @JvmField val notes: String,
        @JvmField val download: String,
        @JvmField val page: String
    ) {
        @JvmField val version: String = code.toString()
        fun fileName(): String = "iDroid-build-$code.apk"
    }

    data class OfferPrompt(val release: Release, val atLaunch: Boolean)

    private val _prompt = MutableStateFlow<OfferPrompt?>(null)
    val prompt: StateFlow<OfferPrompt?> = _prompt

    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading

    fun interface Result {
        fun done(newer: Release?, error: String?)
    }

    @JvmStatic
    fun onLaunch(c: Context) {
        if (launched) return
        launched = true
        val app = c.applicationContext
        check(app) { newer, _ ->
            if (newer == null) return@check
            val p = prefs(app)
            if (newer.version == p.getString(SKIPPED, null)) return@check
            if (newer.version == p.getString(LATER, null) && System.currentTimeMillis() < p.getLong(LATER_UNTIL, 0L)) {
                return@check
            }
            _prompt.value = OfferPrompt(newer, atLaunch = true)
        }
    }

    @JvmStatic
    fun offer(r: Release, atLaunch: Boolean) {
        _prompt.value = OfferPrompt(r, atLaunch)
    }

    @JvmStatic
    fun dismissPrompt() {
        _prompt.value = null
    }

    @JvmStatic
    fun check(c: Context, result: Result) {
        val installed = currentVersionCode(c)
        val chinese = Locale.getDefault().language == "zh"
        val main = Handler(Looper.getMainLooper())
        Thread({
            var newer: Release? = null
            var error: String? = null
            try {
                val latest = fetch(chinese)
                if (latest != null && latest.code > installed) newer = latest
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            val r = newer
            val err = error
            main.post { result.done(r, err) }
        }, "update-check").start()
    }

    @JvmStatic
    fun currentVersion(c: Context): String = try {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "0"
    } catch (_: PackageManager.NameNotFoundException) {
        "0"
    }

    private fun currentVersionCode(c: Context): Long = try {
        val p = c.packageManager.getPackageInfo(c.packageName, 0)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
    } catch (_: PackageManager.NameNotFoundException) {
        0L
    }

    @JvmStatic
    fun open(c: Context, url: String) {
        try {
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: RuntimeException) {
            Toast.makeText(c, url, Toast.LENGTH_LONG).show()
        }
    }

    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Throws(Exception::class)
    private fun fetch(chinese: Boolean): Release? {
        val h = URL(API).openConnection() as HttpURLConnection
        h.connectTimeout = 15000
        h.readTimeout = 20000
        h.setRequestProperty("Accept", "application/vnd.github+json")
        h.setRequestProperty("User-Agent", "iDroid-Updater")
        try {
            val status = h.responseCode
            if (status != 200) throw IOException("GitHub release check failed: HTTP $status")
            val list = JSONArray(read(h.inputStream))
            var latest: Release? = null
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                if (item.optBoolean("draft", false)) continue
                val tag = item.optString("tag_name", "")
                if (!tag.startsWith(PREFIX)) continue
                val code = tag.substring(PREFIX.length).toLongOrNull() ?: continue
                var url = ""
                val assets = item.optJSONArray("assets")
                if (assets != null) {
                    for (j in 0 until assets.length()) {
                        val asset = assets.optJSONObject(j)
                        if (asset != null && APK_ASSET.equals(asset.optString("name", ""), ignoreCase = true)) {
                            url = asset.optString("browser_download_url", "")
                            break
                        }
                    }
                }
                if (url.isEmpty() || (latest != null && code <= latest.code)) continue
                val page = item.optString("html_url", "https://github.com/$REPO/releases")
                latest = Release(code, notes(item.optString("body", ""), chinese), url, page)
            }
            return latest
        } finally {
            h.disconnect()
        }
    }

    fun downloadAndInstall(c: Context, release: Release) {
        if (_downloading.value) return
        val app = c.applicationContext
        _downloading.value = true
        val main = Handler(Looper.getMainLooper())
        Thread({
            var apk: File? = null
            var error: String? = null
            try {
                apk = findCached(app, release)
                if (apk == null) {
                    val target = apkFile(app, release)
                    if (target.exists() && !target.delete()) throw IOException("Cannot remove invalid cached APK")
                    download(release.download, target)
                    if (!validForInstall(app, release, target)) {
                        throw IOException("APK package, version or signing certificate does not match this installation")
                    }
                    apk = target
                }
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            val ready = apk
            val failure = error
            main.post {
                _downloading.value = false
                if (failure != null || ready == null) {
                    Toast.makeText(
                        app,
                        app.getString(R.string.update_download_failed, failure ?: "Unknown error"),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    install(app, ready)
                }
            }
        }, "update-download").start()
    }

    private fun apkFile(c: Context, r: Release): File {
        val root = c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(c.filesDir, "downloads")
        val dir = File(root, "updates")
        if (!dir.isDirectory) dir.mkdirs()
        return File(dir, r.fileName())
    }

    private fun findCached(c: Context, r: Release): File? {
        val f = apkFile(c, r)
        return if (validForInstall(c, r, f)) f else null
    }

    @Throws(Exception::class)
    private fun download(url: String, target: File) {
        val parent = target.parentFile
        if (parent == null || (!parent.isDirectory && !parent.mkdirs())) {
            throw IOException("Cannot create update download directory")
        }
        val part = File("${target.absolutePath}.part")
        val have = if (part.isFile) part.length() else 0L
        val h = URL(url).openConnection() as HttpURLConnection
        try {
            h.instanceFollowRedirects = true
            h.connectTimeout = 20000
            h.readTimeout = 60000
            h.setRequestProperty("Accept", APK_MIME)
            h.setRequestProperty("User-Agent", "iDroid-Updater")
            if (have > 0) h.setRequestProperty("Range", "bytes=$have-")
            val status = h.responseCode
            val append = have > 0 && status == HttpURLConnection.HTTP_PARTIAL
            if (status != HttpURLConnection.HTTP_OK && status != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("APK download failed: HTTP $status")
            }
            h.inputStream.use { input ->
                FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(32768)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        if (n > 0) out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
            }
            if (!isApk(part)) throw IOException("Downloaded file is not a complete APK")
            move(part, target)
        } finally {
            h.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun move(from: File, to: File) {
        if (to.exists() && !to.delete()) throw IOException("Cannot replace cached APK")
        if (!from.renameTo(to)) {
            FileInputStream(from).use { input ->
                FileOutputStream(to).use { out ->
                    val buf = ByteArray(32768)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        if (n > 0) out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
            }
            from.delete()
        }
    }

    private fun isApk(f: File?): Boolean {
        if (f == null || !f.isFile || f.length() < 2) return false
        return try {
            FileInputStream(f).use { input -> input.read() == 'P'.code && input.read() == 'K'.code }
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun validForInstall(c: Context, r: Release, f: File): Boolean {
        if (!isApk(f)) return false
        val pm = c.packageManager
        val apk = pm.getPackageArchiveInfo(f.absolutePath, PackageManager.GET_SIGNATURES) ?: return false
        if (c.packageName != apk.packageName || apk.versionCode.toLong() != r.code) return false
        if (r.code <= currentVersionCode(c)) return false
        return try {
            val installed: PackageInfo = pm.getPackageInfo(c.packageName, PackageManager.GET_SIGNATURES)
            sameSignatures(installed.signatures, apk.signatures)
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun sameSignatures(a: Array<Signature>?, b: Array<Signature>?): Boolean {
        if (a == null || b == null || a.isEmpty() || a.size != b.size) return false
        val x = HashSet<String>()
        val y = HashSet<String>()
        for (s in a) x.add(s.toCharsString())
        for (s in b) y.add(s.toCharsString())
        return x.isNotEmpty() && x == y
    }

    private fun install(c: Context, apk: File) {
        if (Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) {
            try {
                c.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${c.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                Toast.makeText(c, R.string.update_permission_hint, Toast.LENGTH_LONG).show()
            } catch (e: RuntimeException) {
                Toast.makeText(c, c.getString(R.string.update_download_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            }
            return
        }
        val uri = Uri.parse("content://${c.packageName}.updateprovider/apk/${Uri.encode(apk.name)}")
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("iDroid update", uri) }
        try {
            c.startActivity(intent)
        } catch (e: RuntimeException) {
            Toast.makeText(
                c,
                c.getString(R.string.update_download_failed, e.message ?: "Installer could not be opened"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    @Throws(IOException::class)
    private fun read(input: InputStream): String {
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }
    }

    @JvmStatic
    fun notes(body: String, chinese: Boolean): String {
        val normalized = body.replace("\r\n", "\n")
        val halves = normalized.split(Regex("\n---+\n")).toTypedArray()
        var part = halves[0]
        if (halves.size > 1) {
            for (h in halves) {
                if (hasHan(h) == chinese) {
                    part = h
                    break
                }
            }
        }
        val out = StringBuilder()
        for (line in part.split('\n')) {
            var s = line.trim()
            if (s.matches(Regex("> ?\\[![A-Z]+]"))) continue
            s = s.replaceFirst(Regex("^>\\s?"), "")
                .replaceFirst(Regex("^#{1,6}\\s+"), "")
                .replaceFirst(Regex("^[-*]\\s+"), "• ")
                .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
                .replace("**", "")
                .replace("`", "")
            if (s.isEmpty() && (out.isEmpty() || out.toString().endsWith("\n\n"))) continue
            out.append(s).append('\n')
        }
        return out.toString().trim()
    }

    private fun hasHan(s: String): Boolean {
        for (i in s.indices) {
            if (Character.UnicodeScript.of(s[i].code) == Character.UnicodeScript.HAN) return true
        }
        return false
    }

    fun skipVersion(c: Context, version: String) {
        prefs(c).edit().putString(SKIPPED, version).apply()
    }

    fun remindLater(c: Context, version: String) {
        prefs(c).edit().putString(LATER, version).putLong(LATER_UNTIL, System.currentTimeMillis() + LATER_FOR).apply()
    }
}

@Composable
fun UpdateCheckDialogHost() {
    val context = LocalContext.current
    val currentPrompt by UpdateCheck.prompt.collectAsState()
    val isDownloading by UpdateCheck.downloading.collectAsState()

    currentPrompt?.let { offer ->
        val r = offer.release
        AlertDialog(
            onDismissRequest = { UpdateCheck.dismissPrompt() },
            title = {
                Text(stringResource(R.string.update_title, r.version, UpdateCheck.currentVersion(context)))
            },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    SelectionContainer {
                        Text(
                            text = r.notes.ifEmpty { stringResource(R.string.update_no_notes) },
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        UpdateCheck.dismissPrompt()
                        UpdateCheck.downloadAndInstall(context, r)
                    },
                    modifier = Modifier.testTag("update_download_button")
                ) {
                    Text(stringResource(R.string.update_download))
                }
            },
            dismissButton = {
                Row {
                    if (offer.atLaunch) {
                        TextButton(
                            onClick = {
                                UpdateCheck.dismissPrompt()
                                UpdateCheck.skipVersion(context, r.version)
                            },
                            modifier = Modifier.testTag("update_skip_button")
                        ) {
                            Text(stringResource(R.string.update_skip))
                        }
                        TextButton(
                            onClick = {
                                UpdateCheck.dismissPrompt()
                                UpdateCheck.remindLater(context, r.version)
                            },
                            modifier = Modifier.testTag("update_later_button")
                        ) {
                            Text(stringResource(R.string.update_later))
                        }
                    } else {
                        TextButton(
                            onClick = {
                                UpdateCheck.dismissPrompt()
                                UpdateCheck.open(context, r.page)
                            },
                            modifier = Modifier.testTag("update_page_button")
                        ) {
                            Text(stringResource(R.string.update_page))
                        }
                        TextButton(
                            onClick = { UpdateCheck.dismissPrompt() },
                            modifier = Modifier.testTag("update_later_button")
                        ) {
                            Text(stringResource(R.string.update_later))
                        }
                    }
                }
            }
        )
    }

    if (isDownloading) {
        AlertDialog(
            onDismissRequest = {},
            properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(vertical = 8.dp)
                ) {
                    CircularProgressIndicator()
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.update_downloading))
                }
            },
            confirmButton = {}
        )
    }
}
