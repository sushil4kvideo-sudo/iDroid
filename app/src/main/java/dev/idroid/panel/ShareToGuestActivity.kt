// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidTheme
import java.io.IOException
import java.util.Locale

/**
 * Receives SEND / SEND_MULTIPLE share intents from Android apps and transfers
 * photos, videos, and files directly into the active guest's storage offline.
 */
class ShareToGuestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val device = Device.current(this)
        if (!device.ios() && device != Device.MAC) {
            Toast.makeText(this, R.string.share_no_target_os, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val uris = GuestShare.extractUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(this, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        if (device.ios() && allIpas(uris)) {
            InstallActivity.forwardPickedUris(this, uris)
            finish()
            return
        }

        setContent {
            IdroidTheme {
                AlertDialog(
                    onDismissRequest = {},
                    properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(vertical = 8.dp)
                        ) {
                            CircularProgressIndicator(color = IdroidAccent)
                            Spacer(Modifier.width(16.dp))
                            Text(
                                text = stringResource(R.string.share_send_to_ios_label),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    },
                    confirmButton = {}
                )
            }
        }

        val app = applicationContext
        Thread({
            try {
                val res = GuestShare.sendToGuest(app, device, uris)
                val msg = if (res.mediaQueued > 0) {
                    app.getString(R.string.share_sent_to_ios, res.totalSaved, res.mediaQueued)
                } else {
                    app.getString(R.string.share_sent_to_ios_files, res.totalSaved)
                }
                runOnUiThread {
                    Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
                    finish()
                }
            } catch (e: IOException) {
                runOnUiThread {
                    Toast.makeText(app, app.getString(R.string.share_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    finish()
                }
            } catch (e: RuntimeException) {
                runOnUiThread {
                    Toast.makeText(app, app.getString(R.string.share_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }, "share-to-guest").start()
    }

    private fun allIpas(uris: List<Uri>): Boolean {
        for (u in uris) {
            val name = GuestShare.resolveDisplayName(this, u)
            if (!name.lowercase(Locale.ROOT).endsWith(".ipa")) return false
        }
        return true
    }
}
