// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidCard
import dev.idroid.panel.ui.theme.IdroidCardElevated
import dev.idroid.panel.ui.theme.IdroidError
import dev.idroid.panel.ui.theme.IdroidOk
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import dev.idroid.panel.ui.theme.IdroidTextSecondary
import dev.idroid.panel.ui.theme.IdroidWarn

fun parseBoldAnnotatedString(raw: String): AnnotatedString = buildAnnotatedString {
    var idx = 0
    while (idx < raw.length) {
        val open = raw.indexOf("<b>", idx)
        if (open < 0) {
            append(raw.substring(idx))
            break
        }
        if (open > idx) append(raw.substring(idx, open))
        val close = raw.indexOf("</b>", open + 3)
        if (close < 0) {
            append(raw.substring(open + 3))
            break
        }
        val boldStart = length
        append(raw.substring(open + 3, close))
        addStyle(SpanStyle(fontWeight = FontWeight.Bold, color = IdroidTextPrimary), boldStart, length)
        idx = close + 4
    }
}

@Composable
fun WelcomeStepContent(
    selectedDevice: Device,
    onSelectDevice: (Device) -> Unit
) {
    val context = LocalContext.current
    Text(
        text = selectedDevice.wordsString(stringResource(R.string.welcome_title)),
        style = MaterialTheme.typography.headlineMedium,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(10.dp))
    Text(
        text = selectedDevice.wordsString(stringResource(R.string.welcome_body)),
        style = MaterialTheme.typography.bodyLarge,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = selectedDevice.wordsString(stringResource(R.string.welcome_note)),
        style = MaterialTheme.typography.bodyMedium,
        color = IdroidTextSecondary
    )
    Spacer(Modifier.height(18.dp))
    Text(
        text = stringResource(R.string.welcome_choose),
        style = MaterialTheme.typography.labelLarge,
        color = IdroidAccent
    )
    Spacer(Modifier.height(8.dp))
    Device.listed().forEach { d ->
        val selected = d == selectedDevice
        val detail = if (d.installed(context)) {
            "${d.system} ${d.version} · ${stringResource(R.string.welcome_installed)}"
        } else {
            "${d.system} ${d.version} · ${stringResource(R.string.welcome_download, Setup.bytes(d.downloadTotal()))}"
        }
        Card(
            onClick = { onSelectDevice(d) },
            colors = CardDefaults.cardColors(
                containerColor = if (selected) IdroidCardElevated else IdroidCard
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .testTag("setup_device_card_${d.name.lowercase()}")
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                RadioButton(
                    selected = selected,
                    onClick = { onSelectDevice(d) }
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = d.deviceName,
                        style = MaterialTheme.typography.titleMedium,
                        color = IdroidTextPrimary
                    )
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = IdroidTextSecondary
                    )
                }
            }
        }
    }
}

@Composable
fun DeviceCheckStepContent(
    device: Device,
    tick: Int,
    onRecheck: () -> Unit
) {
    val context = LocalContext.current
    val cpu = remember(tick) { Setup.checkCpu() }
    val kernelOk = remember(tick) { Setup.kernelOk(cpu.pauth) }
    val kernelRelease = remember(tick) { Setup.kernelRelease() }
    val memory = remember(tick) { Setup.totalMemory(context) }
    val freeStorage = remember(tick) { Setup.freeStorage(context) }
    val storageOk = remember(tick) { Setup.storageOk(context) }
    val storageOkLocal = remember(tick) { Setup.storageOkLocal(context) }
    val hasFirmware = remember(tick) { Kernel.hasFirmware(context) }

    Text(
        text = stringResource(R.string.device_title),
        style = MaterialTheme.typography.headlineMedium,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = device.wordsString(stringResource(R.string.device_body)),
        style = MaterialTheme.typography.bodyMedium,
        color = IdroidTextSecondary
    )
    Spacer(Modifier.height(14.dp))

    val cpuState: CheckSeverity
    val cpuSummary: String
    when {
        cpu.missingRequired != null -> {
            cpuState = CheckSeverity.BAD
            cpuSummary = if (cpu.missingRequired.isEmpty()) {
                device.wordsString(stringResource(R.string.device_cpu_not64))
            } else {
                device.wordsString(stringResource(R.string.device_cpu_bad, cpu.missingRequired))
            }
        }
        cpu.emulated != null -> {
            cpuState = CheckSeverity.WARN
            cpuSummary = device.wordsString(stringResource(R.string.device_cpu_emulated, cpu.emulated))
        }
        else -> {
            cpuState = CheckSeverity.OK
            cpuSummary = device.wordsString(stringResource(R.string.device_cpu_ok))
        }
    }
    CheckRowCard(stringResource(R.string.device_cpu), cpuSummary, cpuState)

    val kernelMinor = Setup.kernelMinor(cpu.pauth)
    val kernelSummary = when {
        kernelOk -> stringResource(R.string.device_kernel_ok, kernelRelease)
        cpu.pauth != false && kernelMinor == 13 -> stringResource(R.string.device_kernel_bad_pac)
        else -> stringResource(R.string.device_kernel_bad, kernelRelease, "5.$kernelMinor")
    }
    CheckRowCard(
        stringResource(R.string.device_kernel),
        kernelSummary,
        if (kernelOk) CheckSeverity.OK else CheckSeverity.BAD
    )

    val memOk = memory >= Setup.MEMORY_RECOMMENDED
    CheckRowCard(
        stringResource(R.string.device_memory),
        if (memOk) stringResource(R.string.device_memory_ok, Setup.bytes(memory))
        else device.wordsString(stringResource(R.string.device_memory_low, Setup.bytes(memory))),
        if (memOk) CheckSeverity.OK else CheckSeverity.WARN
    )

    val storageState: CheckSeverity
    val storageSummary: String
    when {
        hasFirmware -> {
            storageState = CheckSeverity.OK
            storageSummary = stringResource(R.string.device_storage_installed, Setup.bytes(freeStorage))
        }
        storageOk -> {
            storageState = CheckSeverity.OK
            storageSummary = stringResource(R.string.device_storage_ok, Setup.bytes(freeStorage))
        }
        storageOkLocal -> {
            storageState = CheckSeverity.WARN
            storageSummary = stringResource(
                R.string.device_storage_local,
                Setup.bytes(freeStorage),
                Setup.bytes(Setup.storageNeeded(context))
            )
        }
        else -> {
            storageState = CheckSeverity.BAD
            storageSummary = stringResource(
                R.string.device_storage_low,
                Setup.bytes(freeStorage),
                Setup.bytes(Setup.storageNeeded(context))
            )
        }
    }
    CheckRowCard(stringResource(R.string.device_storage), storageSummary, storageState)

    if (cpu.missingRequired != null || !kernelOk || (!storageOk && !storageOkLocal)) {
        Spacer(Modifier.height(8.dp))
        Text(
            text = device.wordsString(stringResource(R.string.device_unsupported)),
            style = MaterialTheme.typography.bodyMedium,
            color = IdroidError
        )
    }

    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        onClick = onRecheck,
        modifier = Modifier.testTag("setup_device_retry_button")
    ) {
        Text(stringResource(R.string.retry))
    }
}

@Composable
fun GpuStepContent(
    device: Device,
    probing: Boolean,
    outcome: Gpu.Probe?,
    detail: String,
    onRetryProbe: () -> Unit
) {
    val context = LocalContext.current
    Text(
        text = stringResource(R.string.gpu_title),
        style = MaterialTheme.typography.headlineMedium,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = device.wordsString(stringResource(R.string.gpu_body)),
        style = MaterialTheme.typography.bodyMedium,
        color = IdroidTextSecondary
    )
    Spacer(Modifier.height(16.dp))

    if (probing || outcome == null) {
        Card(
            colors = CardDefaults.cardColors(containerColor = IdroidCard),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(16.dp)
            ) {
                CircularProgressIndicator(color = IdroidAccent, modifier = Modifier.size(28.dp))
                Spacer(Modifier.width(16.dp))
                Text(stringResource(R.string.gpu_checking), color = IdroidTextPrimary)
            }
        }
    } else {
        val (sev, msg) = when (outcome) {
            Gpu.Probe.YES -> CheckSeverity.OK to device.wordsString(stringResource(R.string.gpu_ok))
            Gpu.Probe.APPS -> CheckSeverity.WARN to stringResource(R.string.gpu_apps)
            Gpu.Probe.NO_HOST -> CheckSeverity.WARN to device.wordsString(stringResource(R.string.gpu_no_host))
            Gpu.Probe.REFUSED -> CheckSeverity.WARN to device.wordsString(stringResource(R.string.gpu_refused))
        }
        CheckRowCard(stringResource(R.string.gpu_title), msg, sev)

        if (detail.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = IdroidCardElevated),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    SelectionContainer {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = IdroidTextSecondary
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    TextButton(
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("GPU check", detail))
                            Toast.makeText(context, R.string.phantom_copied, Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.testTag("setup_gpu_copy_button")
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.gpu_copy))
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onRetryProbe,
            modifier = Modifier.testTag("setup_gpu_retry_button")
        ) {
            Text(stringResource(R.string.retry))
        }
    }
}

@Composable
fun BackgroundStepContent(
    device: Device,
    tick: Int,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    val phantom = remember(tick) { Setup.phantom(context) }
    val batteryOk = remember(tick) { Setup.batteryUnrestricted(context) }
    val devOptions = remember(tick) { Setup.developerOptions(context) }

    Text(
        text = stringResource(R.string.background_title),
        style = MaterialTheme.typography.headlineMedium,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = device.wordsString(stringResource(R.string.background_body)),
        style = MaterialTheme.typography.bodyMedium,
        color = IdroidTextSecondary
    )
    Spacer(Modifier.height(14.dp))

    val phantomSev: CheckSeverity
    val phantomText: String
    when (phantom) {
        Setup.Phantom.NONE -> {
            phantomSev = CheckSeverity.OK
            phantomText = stringResource(R.string.phantom_not_needed)
        }
        Setup.Phantom.OFF -> {
            phantomSev = CheckSeverity.OK
            phantomText = stringResource(R.string.phantom_off)
        }
        Setup.Phantom.ADB -> {
            phantomSev = CheckSeverity.OK
            phantomText = stringResource(R.string.phantom_adb_confirmed)
        }
        Setup.Phantom.ON -> {
            phantomSev = CheckSeverity.BAD
            phantomText = device.wordsString(stringResource(R.string.phantom_on))
        }
    }
    CheckRowCard(stringResource(R.string.phantom_item), phantomText, phantomSev)

    if (phantom == Setup.Phantom.ON) {
        Card(
            colors = CardDefaults.cardColors(containerColor = IdroidCardElevated),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp)
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(14.dp)
            ) {
                if (Build.VERSION.SDK_INT >= 34) {
                    val hint = stringResource(
                        if (devOptions) R.string.phantom_how_settings else R.string.phantom_how_devoptions
                    )
                    Text(
                        text = parseBoldAnnotatedString(hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = IdroidTextPrimary
                    )
                    Button(
                        onClick = {
                            val action = if (devOptions) {
                                Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                            } else {
                                Settings.ACTION_DEVICE_INFO_SETTINGS
                            }
                            try {
                                context.startActivity(Intent(action))
                            } catch (_: RuntimeException) {
                                Toast.makeText(context, R.string.phantom_open_about, Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.testTag("setup_open_dev_options_button")
                    ) {
                        Text(
                            stringResource(
                                if (devOptions) R.string.phantom_open_devoptions else R.string.phantom_open_about
                            )
                        )
                    }
                    Text(
                        text = stringResource(R.string.phantom_how_adb_fallback),
                        style = MaterialTheme.typography.bodySmall,
                        color = IdroidTextSecondary
                    )
                } else {
                    Text(
                        text = stringResource(R.string.phantom_how_adb),
                        style = MaterialTheme.typography.bodyMedium,
                        color = IdroidTextPrimary
                    )
                }

                SelectionContainer {
                    Text(
                        text = Setup.PHANTOM_ADB_COMMANDS,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = IdroidAccent
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)
                                ?.setPrimaryClip(ClipData.newPlainText("ADB commands", Setup.PHANTOM_ADB_COMMANDS))
                            Toast.makeText(context, R.string.phantom_copied, Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.testTag("setup_copy_adb_button")
                    ) {
                        Text(stringResource(R.string.phantom_copy))
                    }
                    Button(
                        onClick = {
                            Setup.phantomLiftedWithAdb(context)
                            onRefresh()
                        },
                        modifier = Modifier.testTag("setup_did_adb_button")
                    ) {
                        Text(stringResource(R.string.phantom_did_adb))
                    }
                }

                Text(
                    text = parseBoldAnnotatedString(stringResource(R.string.phantom_adb_xiaomi)),
                    style = MaterialTheme.typography.bodySmall,
                    color = IdroidTextSecondary
                )
                Text(
                    text = device.wordsString(stringResource(R.string.phantom_adb_note)),
                    style = MaterialTheme.typography.bodySmall,
                    color = IdroidTextSecondary
                )
            }
        }
    }

    Spacer(Modifier.height(6.dp))
    CheckRowCard(
        stringResource(R.string.battery_item),
        if (batteryOk) stringResource(R.string.battery_off)
        else device.wordsString(stringResource(R.string.battery_on)),
        if (batteryOk) CheckSeverity.OK else CheckSeverity.WARN
    )

    if (!batteryOk) {
        Spacer(Modifier.height(4.dp))
        OutlinedButton(
            onClick = {
                try {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                } catch (_: RuntimeException) {
                    try {
                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: RuntimeException) {
                    }
                }
            },
            modifier = Modifier.testTag("setup_battery_allow_button")
        ) {
            Text(stringResource(R.string.battery_allow))
        }
    }

    Spacer(Modifier.height(10.dp))
    Text(
        text = stringResource(R.string.vendor_hint),
        style = MaterialTheme.typography.bodySmall,
        color = IdroidTextSecondary
    )
}

@Composable
fun FirmwareStepContent(
    device: Device,
    tick: Int,
    onRequestStartDownload: () -> Unit,
    onOpenLocalIpsw: () -> Unit,
    onExportOsArchive: () -> Unit,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current
    var showCancelConfirm by remember { mutableStateOf(false) }

    val hasFirmware = remember(tick) { Kernel.hasFirmware(context) }
    val importing = remember(tick) { DownloadService.importing() }
    val exporting = remember(tick) { DownloadService.exporting() }
    val installing = remember(tick) { DownloadService.installing() }
    val running = remember(tick) { DownloadService.running() }
    val localRun = remember(tick) { DownloadService.localRunning() }
    val downloaded = remember(tick) { FirmwareDownload.downloaded(context) }
    val totalBytes = remember(tick) { FirmwareDownload.total(context) }
    val haveBytes = remember(tick) { FirmwareDownload.have(context) }
    val dlPhase = remember(tick) { FirmwareDownload.status.phase }
    val dlDone = remember(tick) { FirmwareDownload.status.done }
    val dlSpeed = remember(tick) { FirmwareDownload.status.speed }
    val dlRetry = remember(tick) { FirmwareDownload.status.retryIn }
    val dlError = remember(tick) { FirmwareDownload.status.error }
    val dlNoSpace = remember(tick) { FirmwareDownload.status.noSpace }
    val metered = remember(tick) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm?.isActiveNetworkMetered == true
    }
    var keepOs by remember(tick) { mutableStateOf(PerformanceProfile.keepDownloadedOs(context)) }

    Text(
        text = device.wordsString(stringResource(R.string.firmware_title)),
        style = MaterialTheme.typography.headlineMedium,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = stringResource(
            R.string.firmware_body,
            device.version,
            device.build,
            device.deviceName,
            Setup.bytes(totalBytes),
            device.system
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = IdroidTextSecondary
    )
    Spacer(Modifier.height(14.dp))

    when {
        hasFirmware && !importing && !exporting && !installing -> {
            CheckRowCard(
                device.wordsString(stringResource(R.string.firmware_title)),
                stringResource(R.string.firmware_installed),
                CheckSeverity.OK
            )
        }
        exporting -> {
            val ex = FirmwareArchive.exportStatus
            val tot = maxOf(1L, if (ex.total > 0) ex.total else FirmwareArchive.exportTotalBytes(context, device))
            val frac = (ex.done.toFloat() / tot).coerceIn(0f, 1f)
            Text(stringResource(R.string.firmware_export_running), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth(), color = IdroidAccent)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.firmware_progress, Setup.bytes(ex.done), Setup.bytes(tot)), color = IdroidTextSecondary)
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = { DownloadService.pause(context) }, modifier = Modifier.testTag("setup_cancel_export_button")) {
                Text(stringResource(R.string.local_cancel))
            }
        }
        importing -> {
            val im = FirmwareArchive.importStatus
            val tot = maxOf(1L, if (im.total > 0) im.total else totalBytes)
            val frac = (im.done.toFloat() / tot).coerceIn(0f, 1f)
            Text(stringResource(R.string.firmware_import_running), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth(), color = IdroidAccent)
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.firmware_progress, Setup.bytes(im.done), Setup.bytes(tot)), color = IdroidTextSecondary)
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = { DownloadService.pause(context) }, modifier = Modifier.testTag("setup_cancel_import_button")) {
                Text(stringResource(R.string.local_cancel))
            }
        }
        installing -> {
            val st = FirmwareInstall.status
            val tot = maxOf(1L, FirmwareInstall.total())
            val frac = (st.done.toFloat() / tot).coerceIn(0f, 1f)
            Text(SetupActivity.installStep(context), style = MaterialTheme.typography.titleMedium, color = IdroidTextPrimary)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth(), color = IdroidAccent)
            Spacer(Modifier.height(6.dp))
            val eta = if (st.rate > 0) {
                stringResource(R.string.time_left, Setup.duration(context, ((tot - st.done) / st.rate).toLong()))
            } else {
                stringResource(R.string.install_keep_open)
            }
            Text("${(frac * 100).toInt()} % · $eta", style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.install_body), style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
            if (localRun) {
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { DownloadService.pause(context) }, modifier = Modifier.testTag("setup_cancel_local_install_button")) {
                    Text(stringResource(R.string.local_cancel))
                }
            }
        }
        downloaded -> {
            CheckRowCard(
                device.wordsString(stringResource(R.string.firmware_title)),
                stringResource(R.string.firmware_downloaded),
                CheckSeverity.OK
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onRequestStartDownload,
                modifier = Modifier.fillMaxWidth().testTag("setup_prepare_button")
            ) {
                Text(stringResource(R.string.install_start))
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onExportOsArchive,
                modifier = Modifier.fillMaxWidth().testTag("setup_export_os_button")
            ) {
                Text(stringResource(R.string.firmware_export))
            }
            Spacer(Modifier.height(8.dp))
            TextButton(
                onClick = { showCancelConfirm = true },
                modifier = Modifier.testTag("setup_delete_download_button")
            ) {
                Text(stringResource(R.string.firmware_delete), color = IdroidError)
            }
        }
        else -> {
            if (metered && !running) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = IdroidCardElevated),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.firmware_metered, Setup.bytes(maxOf(0L, totalBytes - haveBytes))),
                        style = MaterialTheme.typography.bodySmall,
                        color = IdroidWarn,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            val displayedDone = if (running) dlDone else haveBytes
            val frac = (displayedDone.toFloat() / maxOf(1L, totalBytes)).coerceIn(0f, 1f)
            if (running || haveBytes > 0) {
                LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth(), color = IdroidAccent)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.firmware_progress, Setup.bytes(displayedDone), Setup.bytes(totalBytes)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = IdroidTextPrimary
                )
            }

            if (running) {
                val statusLine = when (dlPhase) {
                    FirmwareDownload.Phase.CONNECTING -> stringResource(R.string.firmware_connecting)
                    FirmwareDownload.Phase.DOWNLOADING -> if (dlSpeed > 0) {
                        stringResource(
                            R.string.firmware_speed,
                            Setup.bytes(dlSpeed.toLong()),
                            Setup.duration(context, ((totalBytes - displayedDone) / dlSpeed).toLong())
                        )
                    } else {
                        stringResource(R.string.firmware_connecting)
                    }
                    FirmwareDownload.Phase.WAITING -> stringResource(R.string.firmware_waiting, dlRetry)
                    FirmwareDownload.Phase.VERIFYING -> stringResource(R.string.firmware_verifying)
                    FirmwareDownload.Phase.PAUSED -> stringResource(R.string.firmware_paused)
                    else -> ""
                }
                if (statusLine.isNotEmpty()) {
                    Text(statusLine, style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
                }
            } else if (dlPhase == FirmwareDownload.Phase.FAILED || FirmwareInstall.status.error != null) {
                val err = if (dlNoSpace) {
                    stringResource(R.string.firmware_no_space)
                } else {
                    dlError ?: FirmwareInstall.status.error ?: ""
                }
                if (err.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.firmware_error, err),
                        style = MaterialTheme.typography.bodySmall,
                        color = IdroidError,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = {
                        if (running) DownloadService.pause(context)
                        else onRequestStartDownload()
                    },
                    modifier = Modifier.weight(1f).testTag("setup_download_action_button")
                ) {
                    Text(
                        stringResource(
                            when {
                                running -> R.string.firmware_pause
                                haveBytes > 0 -> R.string.firmware_resume
                                else -> R.string.firmware_download
                            }
                        )
                    )
                }
                if (!running && haveBytes > 0) {
                    OutlinedButton(
                        onClick = { showCancelConfirm = true },
                        modifier = Modifier.testTag("setup_cancel_download_button")
                    ) {
                        Text(stringResource(R.string.firmware_cancel))
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = onOpenLocalIpsw,
                enabled = !running,
                modifier = Modifier.fillMaxWidth().testTag("setup_import_local_button")
            ) {
                Text(stringResource(R.string.local_open))
            }
            Text(
                text = stringResource(R.string.local_hint),
                style = MaterialTheme.typography.bodySmall,
                color = IdroidTextSecondary,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
    }

    Spacer(Modifier.height(14.dp))
    Card(
        colors = CardDefaults.cardColors(containerColor = IdroidCard),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.firmware_keep_after_install),
                    style = MaterialTheme.typography.titleSmall,
                    color = IdroidTextPrimary
                )
                Text(
                    text = stringResource(R.string.firmware_keep_after_install_detail),
                    style = MaterialTheme.typography.bodySmall,
                    color = IdroidTextSecondary
                )
            }
            Switch(
                checked = keepOs,
                onCheckedChange = {
                    keepOs = it
                    PerformanceProfile.setKeepDownloadedOs(context, it)
                },
                modifier = Modifier.testTag("setup_keep_os_switch")
            )
        }
    }

    if (showCancelConfirm) {
        AlertDialog(
            onDismissRequest = { showCancelConfirm = false },
            title = { Text(stringResource(R.string.firmware_cancel)) },
            text = { Text(stringResource(R.string.firmware_cancel_detail, Setup.bytes(haveBytes))) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCancelConfirm = false
                        FirmwareDownload.delete(context)
                        onRefresh()
                    },
                    modifier = Modifier.testTag("setup_confirm_delete_download_button")
                ) {
                    Text(stringResource(R.string.firmware_cancel_confirm), color = IdroidError)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCancelConfirm = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
fun FirstBootStepContent(
    device: Device,
    onStartOs: () -> Unit
) {
    val context = LocalContext.current
    val ready = Kernel.hasFirmware(context)

    Text(
        text = stringResource(R.string.first_boot_title),
        style = MaterialTheme.typography.headlineMedium,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(12.dp))
    val rawBody = if (device == Device.MAC) {
        stringResource(R.string.first_boot_body_mac)
    } else {
        device.wordsString(stringResource(R.string.first_boot_body))
    }
    Text(
        text = parseBoldAnnotatedString(rawBody),
        style = MaterialTheme.typography.bodyLarge,
        color = IdroidTextPrimary
    )
    Spacer(Modifier.height(20.dp))
    if (!ready) {
        Text(
            text = stringResource(R.string.first_boot_no_firmware),
            style = MaterialTheme.typography.bodyMedium,
            color = IdroidWarn
        )
        Spacer(Modifier.height(8.dp))
    }
    Button(
        onClick = onStartOs,
        enabled = ready,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("setup_start_os_button")
    ) {
        Text(device.wordsString(stringResource(R.string.first_boot_start)))
    }
}

enum class CheckSeverity { OK, WARN, BAD }

@Composable
fun CheckRowCard(title: String, detail: String, severity: CheckSeverity) {
    val (icon, tint) = when (severity) {
        CheckSeverity.OK -> Icons.Filled.CheckCircle to IdroidOk
        CheckSeverity.WARN -> Icons.Filled.Warning to IdroidWarn
        CheckSeverity.BAD -> Icons.Filled.Error to IdroidError
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = IdroidCard),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(14.dp)
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = IdroidTextPrimary)
                Spacer(Modifier.height(2.dp))
                Text(detail, style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
            }
        }
    }
}
