// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process as AndroidProcess
import android.system.Os
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidBg
import dev.idroid.panel.ui.theme.IdroidCard
import dev.idroid.panel.ui.theme.IdroidLine
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import dev.idroid.panel.ui.theme.IdroidTextSecondary
import dev.idroid.panel.ui.theme.IdroidTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Settings activity built with Jetpack Compose and Navigation Compose, managing device target,
 * GPU/performance tuning, OS backup/restore archives, display options, clipboard, and logs.
 */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        WindowBrightness.apply(this)
        setContent {
            IdroidTheme {
                SettingsNavHost(
                    onFinishActivity = { finish() },
                    onSwitchDevice = { target ->
                        Thread({
                            Kernel.switchTo(applicationContext, target)
                            runOnUiThread {
                                val next = Intent(
                                    this,
                                    if (Setup.needed(this)) SetupActivity::class.java else MainActivity::class.java
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                                startActivity(next)
                                finish()
                            }
                        }, "device-switch").start()
                    }
                )
            }
        }
    }

    companion object {
        const val ROUTE_MAIN = "settings_main"
        const val ROUTE_ABOUT = "settings_about"
        const val ROUTE_LICENSES = "settings_licenses"
        const val ROUTE_TEXT = "settings_text"

        @JvmStatic
        fun device(c: Context): String {
            val d = Device.current(c)
            val memMb = Setup.totalMemory(c) / (1024L * 1024L)
            return "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
                "Kernel: ${Os.uname().release}\n" +
                "Memory: $memMb MiB\n" +
                "iDroid: ${UpdateCheck.currentVersion(c)} (${d.deviceName}, ${d.system} ${d.version} ${d.build})\n" +
                "ABI: ${Build.SUPPORTED_ABIS.joinToString(", ")} / 64=${AndroidProcess.is64Bit()}\n"
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsNavHost(
    onFinishActivity: () -> Unit,
    onSwitchDevice: (Device) -> Unit
) {
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route ?: SettingsActivity.ROUTE_MAIN

    val titleText = when {
        route.startsWith(SettingsActivity.ROUTE_ABOUT) -> stringResource(R.string.settings_about)
        route.startsWith(SettingsActivity.ROUTE_LICENSES) -> stringResource(R.string.settings_licenses)
        route.startsWith(SettingsActivity.ROUTE_TEXT) -> {
            backStack?.arguments?.getString("asset")?.let { Uri.decode(it) } ?: stringResource(R.string.licenses_notices)
        }
        else -> stringResource(R.string.settings_title)
    }

    Scaffold(
        containerColor = IdroidBg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = IdroidBg,
                    titleContentColor = IdroidTextPrimary
                ),
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (!nav.popBackStack()) onFinishActivity()
                        },
                        modifier = Modifier.testTag("settings_back_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                            tint = IdroidTextPrimary
                        )
                    }
                },
                title = { Text(titleText) }
            )
        }
    ) { padding ->
        NavHost(
            navController = nav,
            startDestination = SettingsActivity.ROUTE_MAIN,
            modifier = Modifier.padding(padding)
        ) {
            composable(SettingsActivity.ROUTE_MAIN) {
                SettingsMainScreen(
                    onSwitchDevice = onSwitchDevice,
                    onOpenAbout = { nav.navigate(SettingsActivity.ROUTE_ABOUT) },
                    onOpenLicenses = { nav.navigate(SettingsActivity.ROUTE_LICENSES) }
                )
            }
            composable(SettingsActivity.ROUTE_ABOUT) {
                AboutSubScreen()
            }
            composable(SettingsActivity.ROUTE_LICENSES) {
                LicensesSubScreen(
                    onOpenAsset = { asset ->
                        nav.navigate("${SettingsActivity.ROUTE_TEXT}?asset=${Uri.encode(asset)}")
                    }
                )
            }
            composable(
                route = "${SettingsActivity.ROUTE_TEXT}?asset={asset}",
                arguments = listOf(navArgument("asset") { type = NavType.StringType; defaultValue = "LICENSE" })
            ) { entry ->
                val asset = Uri.decode(entry.arguments?.getString("asset") ?: "LICENSE")
                TextViewerSubScreen(assetPath = asset)
            }
        }
    }

    InstallHistoryDialog()
    UpdateCheckDialogHost()
}

@Composable
private fun SettingsMainScreen(
    onSwitchDevice: (Device) -> Unit,
    onOpenAbout: () -> Unit,
    onOpenLicenses: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()

    val device = remember { Device.current(context) }
    val version = remember { UpdateCheck.currentVersion(context) }
    var updateStatus by remember { mutableStateOf(context.getString(R.string.settings_version, version)) }

    var showDevicePicker by remember { mutableStateOf(false) }
    var showPhoneZoom by remember { mutableStateOf(false) }
    var showPhoneQuality by remember { mutableStateOf(false) }
    var showTurnipDialog by remember { mutableStateOf(false) }
    var showPerfDialog by remember { mutableStateOf(false) }
    var showClipboardDialog by remember { mutableStateOf(false) }
    var showDiagDialog by remember { mutableStateOf(false) }
    var showExitDialog by remember { mutableStateOf(false) }
    var collectingLogs by remember { mutableStateOf(false) }
    var confirmExportNeedDownload by remember { mutableStateOf<Uri?>(null) }
    var pendingImportReinstallPrompt by remember { mutableStateOf<Uri?>(null) }

    val panelPrefs = remember { context.getSharedPreferences("panel", Context.MODE_PRIVATE) }
    val phonePrefs = remember { context.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE) }

    var pipEnabled by remember { mutableStateOf(panelPrefs.getBoolean("pip", false)) }
    var watchCharger by remember { mutableStateOf(BatteryLink.watchOnCharger(context)) }
    var phonePoints by remember { mutableIntStateOf(phonePrefs.getInt(PhoneDisplay.WIDTH, 390)) }
    var phoneScale by remember { mutableIntStateOf(PerformanceProfile.displayScale(context)) }
    var avoidCutout by remember { mutableStateOf(PerformanceProfile.avoidCutout(context)) }
    var followBrightness by remember { mutableStateOf(WindowBrightness.followsSystem(context)) }
    var customBrightness by remember { mutableIntStateOf(WindowBrightness.customBrightness(context)) }
    var turnipMode by remember { mutableStateOf(Gpu.TurnipMode.current(context)) }
    var perfMode by remember { mutableStateOf(PerformanceProfile.current(context)) }
    var keepAlive by remember { mutableStateOf(PerformanceProfile.keepAlive(context)) }
    var homeReopen by remember { mutableStateOf(PerformanceProfile.homeOnReopen(context)) }
    var keepDownloadedOs by remember { mutableStateOf(PerformanceProfile.keepDownloadedOs(context)) }

    var progressTick by remember { mutableIntStateOf(0) }
    val exporting = DownloadService.exporting()
    val importing = DownloadService.importing() || DownloadService.localRunning()
    LaunchedEffect(exporting, importing) {
        if (exporting || importing) {
            while (DownloadService.exporting() || DownloadService.importing() || DownloadService.localRunning()) {
                delay(400L)
                progressTick++
            }
            progressTick++
        }
    }

    val ipaPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            InstallActivity.forwardPickedUris(context, uris)
        }
    }

    val exportOsPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { dst ->
        if (dst != null) {
            if (FirmwareArchive.hasCompleteImages(context, device)) {
                DownloadService.startExport(context, dst)
                progressTick++
            } else {
                confirmExportNeedDownload = dst
            }
        }
    }

    val importOsPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { src ->
        if (src != null) {
            scope.launch {
                val err = withContext(Dispatchers.IO) {
                    try {
                        FirmwareArchive.inspectUri(context, device, src)
                        null
                    } catch (e: IOException) {
                        e.message ?: "Invalid archive"
                    }
                }
                if (err != null) {
                    Toast.makeText(context, context.getString(R.string.firmware_import_failed, err), Toast.LENGTH_LONG).show()
                } else if (Kernel.hasFirmware(context)) {
                    pendingImportReinstallPrompt = src
                } else {
                    DownloadService.startImport(context, src, installAfter = true, forceReinstall = false)
                    progressTick++
                }
            }
        }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {
        // Updates & Device
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                SettingsActionRow(
                    icon = Icons.Filled.SystemUpdate,
                    title = stringResource(R.string.settings_update),
                    subtitle = updateStatus,
                    testTag = "settings_update_row",
                    onClick = {
                        updateStatus = context.getString(R.string.update_checking)
                        UpdateCheck.check(context) { newer, error ->
                            if (newer != null) {
                                updateStatus = context.getString(R.string.update_available, newer.version)
                                UpdateCheck.offer(newer, atLaunch = false)
                            } else if (error != null) {
                                updateStatus = context.getString(R.string.update_failed, error)
                            } else {
                                updateStatus = context.getString(R.string.update_latest, version)
                            }
                        }
                    }
                )
                HorizontalDivider(color = IdroidLine)
                SettingsActionRow(
                    icon = Icons.Filled.PhoneAndroid,
                    title = stringResource(R.string.settings_device),
                    subtitle = "${device.deviceName} · ${device.system} ${device.version}",
                    testTag = "settings_device_row",
                    onClick = { showDevicePicker = true }
                )
            }
        }

        // Apps / IPA Installer
        if (device.ios()) {
            Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
                Column {
                    SettingsActionRow(
                        icon = Icons.Filled.Apps,
                        title = stringResource(R.string.ipa_pick),
                        subtitle = stringResource(R.string.ipa_pick_detail, device.deviceName),
                        testTag = "settings_ipa_pick_row",
                        onClick = {
                            ipaPicker.launch(
                                arrayOf(
                                    "application/octet-stream",
                                    "application/zip",
                                    "application/x-zip-compressed",
                                    "application/x-ios-app",
                                    "application/x-itunes-ipa",
                                    "application/vnd.iphone",
                                    "*/*"
                                )
                            )
                        }
                    )
                    HorizontalDivider(color = IdroidLine)
                    SettingsActionRow(
                        icon = Icons.Filled.History,
                        title = stringResource(R.string.ipa_history),
                        subtitle = stringResource(R.string.ipa_note),
                        testTag = "settings_ipa_history_row",
                        onClick = { InstallHistory.show() }
                    )
                }
            }
        }

        // Display & Window
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                SettingsSwitchRow(
                    icon = Icons.Filled.PictureInPictureAlt,
                    title = stringResource(R.string.settings_pip),
                    subtitle = stringResource(
                        if (pipEnabled) R.string.settings_pip_on else R.string.settings_pip_off,
                        device.deviceName
                    ),
                    checked = pipEnabled,
                    testTag = "settings_pip_switch",
                    onCheckedChange = {
                        pipEnabled = it
                        panelPrefs.edit().putBoolean("pip", it).apply()
                    }
                )

                if (device == Device.WATCH) {
                    HorizontalDivider(color = IdroidLine)
                    SettingsSwitchRow(
                        icon = Icons.Filled.BatteryChargingFull,
                        title = stringResource(R.string.settings_watch_charger),
                        subtitle = stringResource(
                            if (watchCharger) R.string.settings_watch_charger_on else R.string.settings_watch_charger_off
                        ),
                        checked = watchCharger,
                        testTag = "settings_watch_charger_switch",
                        onCheckedChange = {
                            watchCharger = it
                            BatteryLink.setWatchOnCharger(context, it)
                        }
                    )
                }

                if (device == Device.PHONE) {
                    HorizontalDivider(color = IdroidLine)
                    SettingsActionRow(
                        icon = Icons.Filled.Tune,
                        title = stringResource(R.string.phone_zoom),
                        subtitle = stringResource(R.string.phone_points, phonePoints),
                        testTag = "settings_phone_zoom_row",
                        onClick = { showPhoneZoom = true }
                    )
                    HorizontalDivider(color = IdroidLine)
                    SettingsActionRow(
                        icon = Icons.Filled.Tune,
                        title = stringResource(R.string.phone_quality),
                        subtitle = "${phoneScale}\u00d7 · ${stringResource(R.string.display_next_boot)}",
                        testTag = "settings_phone_quality_row",
                        onClick = { showPhoneQuality = true }
                    )
                    HorizontalDivider(color = IdroidLine)
                    SettingsSwitchRow(
                        icon = Icons.Filled.PhoneAndroid,
                        title = stringResource(R.string.settings_cutout_safe),
                        subtitle = stringResource(
                            if (avoidCutout) R.string.settings_cutout_safe_on else R.string.settings_cutout_safe_off
                        ),
                        checked = avoidCutout,
                        testTag = "settings_cutout_switch",
                        onCheckedChange = {
                            avoidCutout = it
                            PerformanceProfile.setAvoidCutout(context, it)
                        }
                    )
                }

                HorizontalDivider(color = IdroidLine)
                SettingsSwitchRow(
                    icon = Icons.Filled.BrightnessHigh,
                    title = stringResource(R.string.panel_brightness_follow),
                    subtitle = if (followBrightness) null else "$customBrightness%",
                    checked = followBrightness,
                    testTag = "settings_follow_brightness_switch",
                    onCheckedChange = {
                        followBrightness = it
                        WindowBrightness.setFollowsSystem(context, it)
                        if (activity != null) WindowBrightness.apply(activity)
                    }
                )
                if (!followBrightness) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Slider(
                            value = customBrightness.toFloat(),
                            onValueChange = { v ->
                                val iv = v.roundToInt().coerceIn(0, 100)
                                customBrightness = iv
                                WindowBrightness.setCustomBrightness(context, iv)
                                if (activity != null) WindowBrightness.apply(activity)
                            },
                            valueRange = 0f..100f,
                            colors = SliderDefaults.colors(thumbColor = IdroidAccent, activeTrackColor = IdroidAccent),
                            modifier = Modifier.testTag("settings_brightness_slider")
                        )
                    }
                }
            }
        }

        // Graphics & Performance
        Text(stringResource(R.string.settings_perf_heading), style = MaterialTheme.typography.labelLarge, color = IdroidAccent)
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                if (Gpu.carriesTurnip(context)) {
                    SettingsActionRow(
                        icon = Icons.Filled.Memory,
                        title = stringResource(R.string.settings_turnip_mode),
                        subtitle = stringResource(R.string.settings_turnip_detail, stringResource(turnipMode.label)),
                        testTag = "settings_turnip_row",
                        onClick = { showTurnipDialog = true }
                    )
                    HorizontalDivider(color = IdroidLine)
                }
                SettingsActionRow(
                    icon = Icons.Filled.Speed,
                    title = stringResource(R.string.settings_perf_mode),
                    subtitle = stringResource(perfMode.label),
                    testTag = "settings_perf_mode_row",
                    onClick = { showPerfDialog = true }
                )
                HorizontalDivider(color = IdroidLine)
                SettingsSwitchRow(
                    icon = Icons.Filled.PlayArrow,
                    title = stringResource(R.string.settings_keep_alive),
                    subtitle = stringResource(
                        if (keepAlive) R.string.settings_keep_alive_on else R.string.settings_keep_alive_off
                    ),
                    checked = keepAlive,
                    testTag = "settings_keep_alive_switch",
                    onCheckedChange = {
                        keepAlive = it
                        PerformanceProfile.setKeepAlive(context, it)
                        if (it && Kernel.hasRunningKernel()) GuestService.startIfEnabled(context)
                        else if (!it) GuestService.stop(context)
                    }
                )
                HorizontalDivider(color = IdroidLine)
                SettingsSwitchRow(
                    icon = Icons.Filled.PhoneAndroid,
                    title = stringResource(R.string.settings_home_reopen),
                    subtitle = stringResource(
                        if (homeReopen) R.string.settings_home_reopen_on else R.string.settings_home_reopen_off
                    ),
                    checked = homeReopen,
                    testTag = "settings_home_reopen_switch",
                    onCheckedChange = {
                        homeReopen = it
                        PerformanceProfile.setHomeOnReopen(context, it)
                    }
                )
            }
        }

        // OS Storage & Backup
        Text(stringResource(R.string.settings_os_storage), style = MaterialTheme.typography.labelLarge, color = IdroidAccent)
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                val completeImages = remember(progressTick) { FirmwareArchive.hasCompleteImages(context, device) }
                val exportBytes = remember(progressTick) {
                    if (completeImages) FirmwareArchive.exportTotalBytes(context, device) else FirmwareDownload.total(context)
                }
                SettingsActionRow(
                    icon = Icons.Filled.Save,
                    title = stringResource(R.string.settings_os_export),
                    subtitle = stringResource(
                        if (completeImages) R.string.settings_os_export_ready else R.string.settings_os_export_download,
                        device.deviceName,
                        Setup.bytes(exportBytes)
                    ),
                    testTag = "settings_os_export_row",
                    onClick = {
                        if (DownloadService.running() || DownloadService.installing()) {
                            Toast.makeText(context, R.string.settings_device_busy, Toast.LENGTH_SHORT).show()
                        } else {
                            exportOsPicker.launch(FirmwareArchive.suggestedFileName(device))
                        }
                    }
                )
                if (DownloadService.exporting()) {
                    val ex = FirmwareArchive.exportStatus
                    val tot = maxOf(1L, ex.total)
                    LinearProgressIndicator(
                        progress = { (ex.done.toFloat() / tot).coerceIn(0f, 1f) },
                        color = IdroidAccent,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
                HorizontalDivider(color = IdroidLine)
                SettingsActionRow(
                    icon = Icons.Filled.FolderOpen,
                    title = stringResource(R.string.settings_os_import),
                    subtitle = stringResource(R.string.settings_os_import_detail),
                    testTag = "settings_os_import_row",
                    onClick = {
                        if (DownloadService.running() || DownloadService.installing()) {
                            Toast.makeText(context, R.string.settings_device_busy, Toast.LENGTH_SHORT).show()
                        } else {
                            importOsPicker.launch(
                                arrayOf(
                                    "application/octet-stream",
                                    "application/zip",
                                    "application/x-zip-compressed",
                                    "*/*"
                                )
                            )
                        }
                    }
                )
                if (DownloadService.importing() || DownloadService.localRunning()) {
                    val frac = if (DownloadService.installing()) {
                        FirmwareInstall.status.done.toFloat() / maxOf(1L, FirmwareInstall.total())
                    } else {
                        FirmwareArchive.importStatus.done.toFloat() / maxOf(1L, FirmwareArchive.importStatus.total)
                    }
                    LinearProgressIndicator(
                        progress = { frac.coerceIn(0f, 1f) },
                        color = IdroidAccent,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
                HorizontalDivider(color = IdroidLine)
                SettingsSwitchRow(
                    icon = Icons.Filled.Save,
                    title = stringResource(R.string.firmware_keep_after_install),
                    subtitle = stringResource(R.string.firmware_keep_after_install_detail),
                    checked = keepDownloadedOs,
                    testTag = "settings_keep_os_switch",
                    onCheckedChange = {
                        keepDownloadedOs = it
                        PerformanceProfile.setKeepDownloadedOs(context, it)
                    }
                )
            }
        }

        // Sharing & Guest Tools
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                SettingsActionRow(
                    icon = Icons.Filled.Share,
                    title = stringResource(R.string.share_title),
                    subtitle = stringResource(R.string.share_detail, device.deviceName),
                    testTag = "settings_guest_share_row",
                    onClick = {
                        context.startActivity(Intent(context, GuestShareActivity::class.java))
                    }
                )
                HorizontalDivider(color = IdroidLine)
                SettingsActionRow(
                    icon = Icons.Filled.Tune,
                    title = stringResource(R.string.nav_title),
                    subtitle = null,
                    testTag = "settings_quick_actions_row",
                    onClick = {
                        context.startActivity(
                            Intent(context, MainActivity::class.java)
                                .setAction(GuestQuickActions.ACTION)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                    }
                )
                if (device.ios()) {
                    HorizontalDivider(color = IdroidLine)
                    SettingsActionRow(
                        icon = Icons.Filled.ContentPaste,
                        title = stringResource(R.string.clip_title),
                        subtitle = stringResource(R.string.clip_detail),
                        testTag = "settings_clipboard_row",
                        onClick = { showClipboardDialog = true }
                    )
                }
            }
        }

        // Diagnostics & Support
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                SettingsActionRow(
                    icon = Icons.Filled.BugReport,
                    title = stringResource(R.string.diag_title),
                    subtitle = null,
                    testTag = "settings_diag_row",
                    onClick = { showDiagDialog = true }
                )
                HorizontalDivider(color = IdroidLine)
                SettingsActionRow(
                    icon = Icons.Filled.Description,
                    title = stringResource(R.string.exit_title),
                    subtitle = stringResource(R.string.exit_detail),
                    testTag = "settings_exit_report_row",
                    onClick = { showExitDialog = true }
                )
                HorizontalDivider(color = IdroidLine)
                SettingsActionRow(
                    icon = Icons.Filled.Share,
                    title = stringResource(R.string.settings_logs),
                    subtitle = stringResource(R.string.settings_logs_detail),
                    testTag = "settings_logs_row",
                    onClick = {
                        if (activity == null || collectingLogs) return@SettingsActionRow
                        collectingLogs = true
                        scope.launch {
                            try {
                                val zip = withContext(Dispatchers.IO) { LogShare.collect(context) }
                                LogShare.share(activity, zip)
                            } catch (e: IOException) {
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.logs_failed, e.message ?: ""),
                                    Toast.LENGTH_LONG
                                ).show()
                            } finally {
                                collectingLogs = false
                            }
                        }
                    }
                )
                HorizontalDivider(color = IdroidLine)
                SettingsActionRow(
                    icon = Icons.Filled.BugReport,
                    title = stringResource(R.string.settings_feedback),
                    subtitle = stringResource(R.string.settings_feedback_detail),
                    testTag = "settings_feedback_row",
                    onClick = { UpdateCheck.open(context, "https://github.com/${UpdateCheck.REPO}/issues") }
                )
            }
        }

        // About & Licenses
        Card(colors = CardDefaults.cardColors(containerColor = IdroidCard), modifier = Modifier.fillMaxWidth()) {
            Column {
                SettingsActionRow(
                    icon = Icons.Filled.Info,
                    title = stringResource(R.string.settings_about),
                    subtitle = null,
                    testTag = "settings_about_row",
                    onClick = onOpenAbout
                )
                HorizontalDivider(color = IdroidLine)
                SettingsActionRow(
                    icon = Icons.Filled.Description,
                    title = stringResource(R.string.settings_licenses),
                    subtitle = null,
                    testTag = "settings_licenses_row",
                    onClick = onOpenLicenses
                )
            }
        }

        Spacer(Modifier.height(16.dp))
    }

    if (showDevicePicker) {
        DevicePickerDialog(
            current = device,
            onDismiss = { showDevicePicker = false },
            onSelectDevice = onSwitchDevice
        )
    }
    if (showPhoneZoom) {
        PhoneZoomDialog(
            currentPoints = phonePoints,
            onDismiss = { showPhoneZoom = false },
            onPicked = { pts ->
                phonePoints = pts
                phonePrefs.edit().putInt(PhoneDisplay.WIDTH, pts).apply()
                showPhoneZoom = false
                Toast.makeText(context, R.string.phone_next_boot, Toast.LENGTH_LONG).show()
            }
        )
    }
    if (showPhoneQuality) {
        PhoneQualityDialog(
            currentScale = phoneScale,
            onDismiss = { showPhoneQuality = false },
            onPicked = { scale ->
                phoneScale = scale
                phonePrefs.edit().putInt(PhoneDisplay.SCALE, scale).apply()
                showPhoneQuality = false
                Toast.makeText(context, R.string.phone_next_boot, Toast.LENGTH_LONG).show()
            }
        )
    }
    if (showTurnipDialog) {
        TurnipModeDialog(
            current = turnipMode,
            onDismiss = { showTurnipDialog = false },
            onPicked = { m ->
                turnipMode = m
                m.save(context)
                showTurnipDialog = false
            }
        )
    }
    if (showPerfDialog) {
        PerfModeDialog(
            current = perfMode,
            onDismiss = { showPerfDialog = false },
            onPicked = { m ->
                perfMode = m
                PerformanceProfile.save(context, m)
                GuestService.refreshPower(context)
                showPerfDialog = false
            }
        )
    }
    if (showClipboardDialog) {
        ClipboardDialog(activity = activity, onDismiss = { showClipboardDialog = false })
    }
    if (showDiagDialog) {
        DiagnosticsDialog(onDismiss = { showDiagDialog = false })
    }
    if (showExitDialog) {
        ExitReportDialog(activity = activity, onDismiss = { showExitDialog = false })
    }
    if (collectingLogs) {
        ProgressSpinnerDialog(stringResource(R.string.logs_collecting))
    }

    confirmExportNeedDownload?.let { dst ->
        AlertDialog(
            onDismissRequest = { confirmExportNeedDownload = null },
            title = { Text(stringResource(R.string.firmware_export_need_download_title)) },
            text = { Text(stringResource(R.string.firmware_export_need_download_body, device.system)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmExportNeedDownload = null
                        DownloadService.startDownloadAndExport(context, dst)
                        progressTick++
                    },
                    modifier = Modifier.testTag("settings_export_download_confirm_button")
                ) {
                    Text(stringResource(R.string.firmware_export_need_download_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmExportNeedDownload = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    pendingImportReinstallPrompt?.let { src ->
        AlertDialog(
            onDismissRequest = { pendingImportReinstallPrompt = null },
            title = { Text(stringResource(R.string.settings_os_import_exists_title)) },
            text = { Text(stringResource(R.string.settings_os_import_exists_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingImportReinstallPrompt = null
                        if (Kernel.hasRunningKernel()) {
                            Toast.makeText(context, R.string.settings_os_import_stop_guest, Toast.LENGTH_LONG).show()
                        } else {
                            DownloadService.startImport(context, src, installAfter = true, forceReinstall = true)
                            progressTick++
                        }
                    },
                    modifier = Modifier.testTag("settings_import_reinstall_button")
                ) {
                    Text(stringResource(R.string.settings_os_import_reinstall))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingImportReinstallPrompt = null
                        DownloadService.startImport(context, src, installAfter = false, forceReinstall = false)
                        progressTick++
                    },
                    modifier = Modifier.testTag("settings_import_cache_only_button")
                ) {
                    Text(stringResource(R.string.settings_os_import_cache_only))
                }
            }
        )
    }
}

@Composable
private fun SettingsActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag(testTag)
    ) {
        Icon(icon, contentDescription = null, tint = IdroidAccent, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = IdroidTextPrimary)
            if (!subtitle.isNullOrEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Icon(icon, contentDescription = null, tint = IdroidAccent, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = IdroidTextPrimary)
            if (!subtitle.isNullOrEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = IdroidTextSecondary)
            }
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
