// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidBg
import dev.idroid.panel.ui.theme.IdroidCard
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import dev.idroid.panel.ui.theme.IdroidTextSecondary
import dev.idroid.panel.ui.theme.IdroidTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Six-step guided setup wizard verifying CPU/kernel/storage/GPU/background limits and
 * orchestrating OS firmware download or offline archive preparation.
 */
class SetupActivity : ComponentActivity() {
    enum class Step { WELCOME, DEVICE, GPU, BACKGROUND, FIRMWARE, FIRST_BOOT }

    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        UpdateCheck.onLaunch(this)
        val initialStep = when {
            Setup.needsMacGuide(this) -> Step.FIRST_BOOT
            Kernel.hasFirmware(this) && Setup.phantom(this) == Setup.Phantom.ON -> Step.BACKGROUND
            else -> Step.WELCOME
        }
        setContent {
            IdroidTheme {
                SetupWizardScreen(
                    initialStep = initialStep,
                    resumeTick = resumeTick,
                    onFinished = {
                        Setup.markDone(this)
                        startActivity(
                            Intent(this, MainActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            )
                        )
                        finish()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    companion object {
        @JvmStatic
        fun installStep(c: Context): String {
            val res = when (FirmwareInstall.stepName()) {
                "system" -> R.string.install_system
                "cryptex" -> R.string.install_cryptex
                "cache" -> R.string.install_cache
                "registry" -> R.string.install_registry
                "data" -> R.string.install_data
                else -> R.string.install_starting
            }
            return c.getString(res)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SetupWizardScreen(
    initialStep: SetupActivity.Step,
    resumeTick: Int,
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val steps = SetupActivity.Step.entries

    var stepIndex by rememberSaveable { mutableIntStateOf(initialStep.ordinal) }
    val step = steps[stepIndex]

    var device by remember { mutableStateOf(Device.current(context)) }
    var checkTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(resumeTick) { checkTick++ }

    var gpuProbing by remember { mutableStateOf(false) }
    var gpuOutcome by remember { mutableStateOf<Gpu.Probe?>(null) }
    var gpuDetail by remember { mutableStateOf("") }

    fun runGpuProbe() {
        if (gpuProbing) return
        gpuProbing = true
        scope.launch {
            val (out, det) = withContext(Dispatchers.IO) {
                val p = Gpu.probe(context)
                p to Gpu.probeDetail(context, p)
            }
            gpuOutcome = out
            gpuDetail = det
            gpuProbing = false
        }
    }

    LaunchedEffect(step) {
        if (step == SetupActivity.Step.GPU && gpuOutcome == null) {
            runGpuProbe()
        }
        if (step == SetupActivity.Step.FIRMWARE || step == SetupActivity.Step.BACKGROUND) {
            while (true) {
                delay(450L)
                checkTick++
            }
        }
    }

    var pendingStartDownload by remember { mutableStateOf(false) }
    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        if (pendingStartDownload) {
            pendingStartDownload = false
            DownloadService.start(context)
            checkTick++
        }
    }

    fun startDownloadOrInstall() {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStartDownload = true
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            DownloadService.start(context)
            checkTick++
        }
    }

    val openIpswPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            DownloadService.startImport(context, uri, installAfter = true, forceReinstall = false)
            checkTick++
        }
    }
    val exportOsPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            DownloadService.startExport(context, uri)
            checkTick++
        }
    }

    val canAdvance = remember(step, checkTick, gpuProbing, gpuOutcome, device) {
        when (step) {
            SetupActivity.Step.WELCOME -> true
            SetupActivity.Step.DEVICE -> {
                val cpu = Setup.checkCpu()
                cpu.missingRequired == null &&
                    Setup.kernelOk(cpu.pauth) &&
                    (Setup.storageOk(context) || Setup.storageOkLocal(context))
            }
            SetupActivity.Step.GPU -> !gpuProbing && gpuOutcome != null
            SetupActivity.Step.BACKGROUND -> Setup.phantom(context) != Setup.Phantom.ON
            SetupActivity.Step.FIRMWARE -> Kernel.hasFirmware(context)
            SetupActivity.Step.FIRST_BOOT -> false
        }
    }

    Scaffold(
        containerColor = IdroidBg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = IdroidBg,
                    titleContentColor = IdroidTextPrimary
                ),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.setup_step, stepIndex + 1, steps.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = IdroidTextSecondary
                        )
                    }
                }
            )
        },
        bottomBar = {
            if (step != SetupActivity.Step.FIRST_BOOT || stepIndex > 0) {
                Surface(color = IdroidCard) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        LinearProgressIndicator(
                            progress = { (stepIndex + 1).toFloat() / steps.size },
                            color = IdroidAccent,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            if (stepIndex > 0) {
                                OutlinedButton(
                                    onClick = { stepIndex-- },
                                    modifier = Modifier.testTag("setup_back_button")
                                ) {
                                    Text(stringResource(R.string.back))
                                }
                            } else {
                                Spacer(Modifier.height(1.dp))
                            }
                            if (step != SetupActivity.Step.FIRST_BOOT) {
                                Button(
                                    onClick = { stepIndex++ },
                                    enabled = canAdvance,
                                    modifier = Modifier.testTag("setup_next_button")
                                ) {
                                    Text(
                                        stringResource(
                                            if (step == SetupActivity.Step.WELCOME) R.string.welcome_start
                                            else R.string.next
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                when (step) {
                    SetupActivity.Step.WELCOME -> WelcomeStepContent(
                        selectedDevice = device,
                        onSelectDevice = { picked ->
                            if (DownloadService.running() || DownloadService.installing()) {
                                Toast.makeText(context, R.string.settings_device_busy, Toast.LENGTH_SHORT).show()
                            } else {
                                Device.select(context, picked)
                                device = picked
                                gpuOutcome = null
                                checkTick++
                            }
                        }
                    )
                    SetupActivity.Step.DEVICE -> DeviceCheckStepContent(
                        device = device,
                        tick = checkTick,
                        onRecheck = { checkTick++ }
                    )
                    SetupActivity.Step.GPU -> GpuStepContent(
                        device = device,
                        probing = gpuProbing,
                        outcome = gpuOutcome,
                        detail = gpuDetail,
                        onRetryProbe = { runGpuProbe() }
                    )
                    SetupActivity.Step.BACKGROUND -> BackgroundStepContent(
                        device = device,
                        tick = checkTick,
                        onRefresh = { checkTick++ }
                    )
                    SetupActivity.Step.FIRMWARE -> FirmwareStepContent(
                        device = device,
                        tick = checkTick,
                        onRequestStartDownload = { startDownloadOrInstall() },
                        onOpenLocalIpsw = {
                            openIpswPicker.launch(
                                arrayOf(
                                    "application/octet-stream",
                                    "application/zip",
                                    "application/x-zip-compressed",
                                    "*/*"
                                )
                            )
                        },
                        onExportOsArchive = {
                            exportOsPicker.launch(FirmwareArchive.suggestedFileName(device))
                        },
                        onRefresh = { checkTick++ }
                    )
                    SetupActivity.Step.FIRST_BOOT -> FirstBootStepContent(
                        device = device,
                        onStartOs = onFinished
                    )
                }
            }
        }
    }

    UpdateCheckDialogHost()
}
