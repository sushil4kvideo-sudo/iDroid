// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidError
import dev.idroid.panel.ui.theme.IdroidOk
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import dev.idroid.panel.ui.theme.IdroidTextSecondary
import dev.idroid.panel.ui.theme.IdroidWarn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** Modal Compose dialog tracking live IPA unpack/install jobs. */
object InstallHistory {
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible

    @JvmStatic
    fun show() {
        _visible.value = true
    }

    @JvmStatic
    fun dismiss() {
        _visible.value = false
    }

    fun stageStringRes(stage: String): Int = when (stage) {
        "queued" -> R.string.ipa_queued_job
        "unpacking" -> R.string.ipa_unpacking
        "waiting" -> R.string.ipa_waiting
        "checking" -> R.string.ipa_checking
        "moving" -> R.string.ipa_moving
        "registering" -> R.string.ipa_registering
        "installed" -> R.string.ipa_installed
        "restoring" -> R.string.ipa_restoring
        "restored" -> R.string.ipa_restored
        "recovery" -> R.string.ipa_recovery
        "invalid" -> R.string.ipa_invalid
        "failed" -> R.string.ipa_failed
        "unpack_failed" -> R.string.ipa_unpack_failed
        "interrupted" -> R.string.ipa_interrupted
        "unknown" -> R.string.ipa_no_receipt
        else -> R.string.ipa_result_unknown
    }

    fun stageColor(stage: String): Color = when (stage) {
        "installed" -> IdroidOk
        "failed", "invalid", "unpack_failed" -> IdroidError
        else -> IdroidWarn
    }

    fun formatDetail(c: Context, device: Device, s: String): String = when {
        s.startsWith("Its executable is missing") -> c.getString(R.string.ipa_bad_executable)
        s.startsWith("Its Info.plist") -> c.getString(R.string.ipa_bad_info)
        s.startsWith("The IPA file does not have one app") -> c.getString(R.string.ipa_bad_payload)
        s.startsWith("LaunchServices did not") -> device.wordsString(c.getString(R.string.ipa_register_reason))
        s.startsWith("Cannot move") || s.startsWith("Cannot preserve") -> c.getString(R.string.ipa_move_reason)
        s.startsWith("Installation was interrupted") -> c.getString(R.string.ipa_interrupted_reason)
        else -> s
    }

    fun formatTimestamp(id: String, bytes: Long, c: Context): String {
        val base = if (id.length >= 15) {
            "${id.substring(4, 6)}/${id.substring(6, 8)}  ${id.substring(9, 11)}:${id.substring(11, 13)}:${id.substring(13, 15)}"
        } else {
            id
        }
        return if (bytes > 0) "$base   ·   ${c.getString(R.string.ipa_unpacked, Setup.bytes(bytes))}" else base
    }
}

@Composable
fun InstallHistoryDialog() {
    val visible by InstallHistory.visible.collectAsState()
    if (!visible) return

    val context = LocalContext.current
    val device = remember(context) { Device.current(context) }
    val store = remember(device) { InstallJobs(device.home(context)) }
    var jobs by remember { mutableStateOf<List<InstallJobs.Job>>(emptyList()) }

    LaunchedEffect(visible, store) {
        while (true) {
            val loaded = withContext(Dispatchers.IO) { store.list() }
            jobs = loaded
            delay(450L)
        }
    }

    val active = jobs.any { !it.finished() && it.stage != "recovery" }

    AlertDialog(
        onDismissRequest = { InstallHistory.dismiss() },
        title = { Text(stringResource(R.string.ipa_history)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (active) {
                    LinearProgressIndicator(
                        color = IdroidAccent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp)
                    )
                }
                if (jobs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.ipa_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = IdroidTextPrimary,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                    ) {
                        items(jobs, key = { it.id }) { j ->
                            val running = !j.finished() && j.stage != "recovery"
                            val color = if (running) IdroidTextPrimary else InstallHistory.stageColor(j.stage)
                            val stageText = device.wordsString(stringResource(InstallHistory.stageStringRes(j.stage)))
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 10.dp)
                            ) {
                                Text(
                                    text = j.name,
                                    color = IdroidTextPrimary,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stageText,
                                    color = color,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                Text(
                                    text = InstallHistory.formatTimestamp(j.id, j.bytes, context),
                                    color = IdroidTextSecondary,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                if (j.detail.isNotEmpty()) {
                                    Text(
                                        text = InstallHistory.formatDetail(context, device, j.detail),
                                        color = IdroidWarn,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.padding(top = 2.dp)
                                    )
                                }
                            }
                            HorizontalDivider(color = Color(0x33FFFFFF))
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.ipa_note),
                    color = IdroidTextSecondary,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { InstallHistory.dismiss() },
                modifier = Modifier.testTag("install_history_ok_button")
            ) {
                Text(stringResource(android.R.string.ok))
            }
        }
    )
}
