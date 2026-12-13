// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidCard
import dev.idroid.panel.ui.theme.IdroidError
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import dev.idroid.panel.ui.theme.IdroidTextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

@Composable
fun DevicePickerDialog(
    current: Device,
    onDismiss: () -> Unit,
    onSelectDevice: (Device) -> Unit
) {
    val context = LocalContext.current
    var pendingConfirm by remember { mutableStateOf<Device?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_device)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Device.listed().forEach { d ->
                    val active = d == current
                    val subtitle = buildString {
                        append("${d.system} ${d.version}")
                        if (active) append(" · ${context.getString(R.string.settings_device_current)}")
                        else if (d.installed(context)) append(" · ${context.getString(R.string.welcome_installed)}")
                        else append(" · ${context.getString(R.string.welcome_download, Setup.bytes(d.downloadTotal()))}")
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (active) {
                                    onDismiss()
                                } else if (DownloadService.running() || DownloadService.installing()) {
                                    Toast.makeText(context, R.string.settings_device_busy, Toast.LENGTH_LONG).show()
                                } else {
                                    pendingConfirm = d
                                }
                            }
                            .padding(vertical = 8.dp)
                            .testTag("settings_device_option_${d.name.lowercase()}")
                    ) {
                        RadioButton(selected = active, onClick = null)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(d.deviceName, style = MaterialTheme.typography.titleSmall, color = IdroidTextPrimary)
                            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )

    pendingConfirm?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(stringResource(R.string.settings_device_switch, target.deviceName)) },
            text = { Text(stringResource(R.string.settings_device_switch_detail, current.deviceName)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConfirm = null
                        onDismiss()
                        onSelectDevice(target)
                    },
                    modifier = Modifier.testTag("settings_device_switch_confirm_button")
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
fun PhoneZoomDialog(
    currentPoints: Int,
    onDismiss: () -> Unit,
    onPicked: (Int) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.phone_zoom)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                PhoneDisplay.WIDTHS.forEach { w ->
                    val label = if (w == 390) "$w pt (default)" else "$w pt"
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPicked(w) }
                            .padding(vertical = 8.dp)
                            .testTag("phone_zoom_option_$w")
                    ) {
                        RadioButton(selected = w == currentPoints, onClick = null)
                        Spacer(Modifier.width(10.dp))
                        Text(label, color = IdroidTextPrimary)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
fun PhoneQualityDialog(
    currentScale: Int,
    onDismiss: () -> Unit,
    onPicked: (Int) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.phone_quality)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                listOf(2, 3).forEach { s ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPicked(s) }
                            .padding(vertical = 8.dp)
                            .testTag("phone_quality_option_$s")
                    ) {
                        RadioButton(selected = s == currentScale, onClick = null)
                        Spacer(Modifier.width(10.dp))
                        Text("${s}\u00d7", color = IdroidTextPrimary)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
fun TurnipModeDialog(
    current: Gpu.TurnipMode,
    onDismiss: () -> Unit,
    onPicked: (Gpu.TurnipMode) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_turnip_mode)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Gpu.TurnipMode.entries.forEach { mode ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPicked(mode) }
                            .padding(vertical = 8.dp)
                            .testTag("turnip_mode_${mode.name.lowercase()}")
                    ) {
                        RadioButton(selected = mode == current, onClick = null)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(mode.label), color = IdroidTextPrimary)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
fun PerfModeDialog(
    current: PerformanceProfile.Mode,
    onDismiss: () -> Unit,
    onPicked: (PerformanceProfile.Mode) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_perf_mode)) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                PerformanceProfile.Mode.entries.forEach { mode ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPicked(mode) }
                            .padding(vertical = 8.dp)
                            .testTag("perf_mode_${mode.name.lowercase()}")
                    ) {
                        RadioButton(selected = mode == current, onClick = null)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(stringResource(mode.label), style = MaterialTheme.typography.titleSmall, color = IdroidTextPrimary)
                            Text(stringResource(mode.detail), style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.settings_perf_footer),
                    style = MaterialTheme.typography.bodySmall,
                    color = IdroidTextSecondary
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
fun ClipboardDialog(
    activity: Activity?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val hasHelper = remember { GuestClipboard.hasHelper(context) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.clip_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.clip_detail),
                    style = MaterialTheme.typography.bodySmall,
                    color = IdroidTextSecondary
                )
                Button(
                    onClick = {
                        onDismiss()
                        if (activity != null) GuestClipboard.copy(activity, true)
                    },
                    modifier = Modifier.fillMaxWidth().testTag("clip_send_button")
                ) {
                    Text(stringResource(R.string.clip_send))
                }
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        if (activity != null) GuestClipboard.copy(activity, false)
                    },
                    modifier = Modifier.fillMaxWidth().testTag("clip_get_button")
                ) {
                    Text(stringResource(R.string.clip_get))
                }
                if (hasHelper) {
                    TextButton(
                        onClick = {
                            onDismiss()
                            Installer.installClip(context)
                        },
                        modifier = Modifier.fillMaxWidth().testTag("clip_install_button")
                    ) {
                        Text(stringResource(R.string.clip_install))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
fun DiagnosticsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var report by remember { mutableStateOf(BootDiagnostics.formatText(context)) }

    LaunchedEffect(Unit) {
        while (true) {
            report = BootDiagnostics.formatText(context)
            delay(1000L)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.diag_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                SelectionContainer {
                    Text(
                        text = report,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = IdroidTextPrimary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("diag_close_button")) {
                Text(stringResource(android.R.string.ok))
            }
        }
    )
}

@Composable
fun ExitReportDialog(
    activity: Activity?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var snapshot by remember { mutableStateOf(ExitReport.loadSnapshot(context)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.exit_title)) },
        text = {
            SelectionContainer {
                Text(
                    text = snapshot?.formattedText ?: stringResource(R.string.exit_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = IdroidTextPrimary
                )
            }
        },
        confirmButton = {
            val snap = snapshot
            Row {
                if (snap != null && activity != null) {
                    TextButton(
                        onClick = {
                            LogShare.shareSummary(activity, snap.formattedText)
                        },
                        modifier = Modifier.testTag("exit_report_share_button")
                    ) {
                        Text(stringResource(R.string.exit_share))
                    }
                    TextButton(
                        onClick = {
                            ExitReport.clearIfMatches(context, snap.id)
                            snapshot = ExitReport.loadSnapshot(context)
                        },
                        modifier = Modifier.testTag("exit_report_clear_button")
                    ) {
                        Text(stringResource(R.string.exit_clear), color = IdroidError)
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("exit_report_close_button")) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        }
    )
}

@Composable
fun ProgressSpinnerDialog(message: String) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                CircularProgressIndicator(color = IdroidAccent)
                Spacer(Modifier.width(16.dp))
                Text(message, style = MaterialTheme.typography.bodyLarge)
            }
        },
        confirmButton = {}
    )
}

@Composable
fun AboutSubScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val version = remember { UpdateCheck.currentVersion(context) }

    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall, color = IdroidTextPrimary)
                Text(stringResource(R.string.settings_version, version), style = MaterialTheme.typography.labelLarge, color = IdroidAccent)
                Text(stringResource(R.string.about_body), style = MaterialTheme.typography.bodyMedium, color = IdroidTextPrimary)
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                AboutLinkRow(stringResource(R.string.about_site), "https://idroid.run/", "about_site_row") {
                    UpdateCheck.open(context, "https://idroid.run/")
                }
                AboutLinkRow(stringResource(R.string.about_source), "https://github.com/${UpdateCheck.REPO}", "about_source_row") {
                    UpdateCheck.open(context, "https://github.com/${UpdateCheck.REPO}")
                }
                AboutLinkRow(stringResource(R.string.about_releases), "https://github.com/${UpdateCheck.REPO}/releases", "about_releases_row") {
                    UpdateCheck.open(context, "https://github.com/${UpdateCheck.REPO}/releases")
                }
            }
        }
        Text(stringResource(R.string.about_firmware), style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
        Text(stringResource(R.string.about_trademark), style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
    }
}

@Composable
private fun AboutLinkRow(title: String, subtitle: String, tag: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag(tag)
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = IdroidTextPrimary)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
    }
}

@Composable
fun LicensesSubScreen(
    onOpenAsset: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val noticeFiles = remember {
        try {
            (context.assets.list("licenses") ?: emptyArray()).sorted()
        } catch (_: IOException) {
            emptyList()
        }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        Text(stringResource(R.string.licenses_body), style = MaterialTheme.typography.bodyMedium, color = IdroidTextPrimary)
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            AboutLinkRow(stringResource(R.string.licenses_gpl), "GNU GPL v3", "licenses_gpl_row") {
                onOpenAsset("LICENSE")
            }
        }
        if (noticeFiles.isNotEmpty()) {
            Text(stringResource(R.string.licenses_notices), style = MaterialTheme.typography.labelLarge, color = IdroidAccent)
            Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
                Column {
                    noticeFiles.forEach { file ->
                        AboutLinkRow(file, "licenses/$file", "license_file_$file") {
                            onOpenAsset("licenses/$file")
                        }
                    }
                }
            }
        }
        Text(stringResource(R.string.licenses_components), style = MaterialTheme.typography.labelLarge, color = IdroidAccent)
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            AboutLinkRow(stringResource(R.string.licenses_robot), "CC BY 3.0", "licenses_robot_row") {}
        }
    }
}

@Composable
fun TextViewerSubScreen(
    assetPath: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var text by remember(assetPath) { mutableStateOf("") }

    LaunchedEffect(assetPath) {
        text = withContext(Dispatchers.IO) {
            try {
                context.assets.open(assetPath).use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    reflowLicenseText(String(out.toByteArray(), StandardCharsets.UTF_8))
                }
            } catch (_: IOException) {
                context.getString(R.string.licenses_missing, assetPath)
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        SelectionContainer {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = IdroidTextPrimary
            )
        }
    }
}

private fun reflowLicenseText(raw: String): String {
    val lines = raw.replace("\r\n", "\n").split('\n')
    val out = StringBuilder()
    var inPara = false
    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) {
            if (inPara) {
                out.append("\n\n")
                inPara = false
            }
        } else if (line.startsWith("  ") || trimmed.startsWith("====") || trimmed.startsWith("----")) {
            if (inPara) {
                out.append('\n')
                inPara = false
            }
            out.append(line).append('\n')
        } else {
            if (inPara) out.append(' ')
            out.append(trimmed)
            inPara = true
        }
    }
    return out.toString().trim()
}
