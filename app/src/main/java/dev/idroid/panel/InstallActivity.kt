// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.IntentCompat
import java.util.Locale

/**
 * Trampoline Activity that validates incoming .ipa files from external VIEW/SEND
 * intents or Settings and forwards them to MainActivity/Installer.
 */
class InstallActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncoming(intent)
        finish()
    }

    private fun handleIncoming(intent: Intent?) {
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show()
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
            return
        }
        if (!Device.current(this).ios()) {
            Toast.makeText(this, R.string.ipa_phone_only, Toast.LENGTH_LONG).show()
            return
        }
        val picked = collectUris(intent)
        forwardPickedUris(this, picked)
    }

    private fun collectUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val action = intent.action
        val out = LinkedHashSet<Uri>()
        if (Intent.ACTION_VIEW == action) {
            intent.data?.let { out.add(it) }
        } else if (Intent.ACTION_SEND == action) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { out.add(it) }
        } else if (Intent.ACTION_SEND_MULTIPLE == action) {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.forEach {
                out.add(it)
            }
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { out.add(it) }
            }
        }
        return ArrayList(out)
    }

    companion object {
        @JvmStatic
        fun forwardPickedUris(c: Context, uris: List<Uri>) {
            var clip: ClipData? = null
            var rejected: String? = null
            for (u in uris) {
                val name = Installer.displayName(c, u) ?: u.lastPathSegment ?: u.toString()
                if (!name.lowercase(Locale.ROOT).endsWith(".ipa")) {
                    if (rejected == null) rejected = name
                    continue
                }
                if (clip == null) clip = ClipData.newRawUri(name, u)
                else clip.addItem(ClipData.Item(u))
            }
            if (rejected != null) {
                Toast.makeText(c, c.getString(R.string.ipa_not_ipa, rejected), Toast.LENGTH_LONG).show()
            }
            if (clip == null) {
                if (uris.isEmpty()) {
                    Toast.makeText(c, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show()
                }
                return
            }
            val forward = Intent(c, MainActivity::class.java)
                .setAction(Installer.ACTION)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            forward.clipData = clip
            c.startActivity(forward)
        }
    }
}
