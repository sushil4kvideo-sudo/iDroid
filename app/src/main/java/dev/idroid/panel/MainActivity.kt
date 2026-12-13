// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.Manifest
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.RectF
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Rational
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidCardElevated
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import dev.idroid.panel.ui.theme.IdroidTheme
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Primary host Activity rendering the guest OS framebuffer/DisplayLink surface, forwarding
 * touch/keyboard/sensor/hardware links, handling PiP/back gestures, and layering Compose overlays.
 */
class MainActivity : ComponentActivity() {
    private lateinit var panel: PanelView
    private var link: PanelLink? = null
    private var audio: AudioLink? = null
    private var volumeLink: VolumeLink? = null
    private var haptics: HapticLink? = null
    private var camera: CameraLink? = null
    private var homeReady: HomeReady? = null
    private var watchCase: WatchCase? = null
    private var macControls: MacControlBridge? = null

    private var watch = false
    private var mac = false
    private var inPipState by mutableStateOf(false)
    private var started = false
    private var bootFailed = false
    private var backCallback: Any? = null
    private var audioDevices: AudioDeviceCallback? = null
    private var ringerReceiver: BroadcastReceiver? = null
    private var volumeReceiver: BroadcastReceiver? = null
    private var lastReportedVolume = -1f
    private var lastAppliedVolume = -1f
    private var lastVolumeUpdateAt = 0L

    private val ui = Handler(Looper.getMainLooper())
    private val rehide = Runnable { hideSystemBars() }
    private val watchBootRunnable = object : Runnable {
        override fun run() {
            if (bootFailed || isDestroyed || isFinishing) return
            panel.sampleFrames()
            if (Kernel.ended()) {
                bootFailed()
                return
            }
            if (!panel.showsIos() && bootDeadline > 0 && SystemClock.uptimeMillis() >= bootDeadline) {
                bootFailed()
                return
            }
            ui.postDelayed(this, WATCH_POLL_MS)
        }
    }
    private var bootDeadline = 0L

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        camera?.permissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        if (Setup.needed(this)) {
            startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
            return
        }

        val device = Device.current(this)
        watch = device == Device.WATCH
        mac = device == Device.MAC

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        WindowBrightness.apply(this)

        panel = PanelView(this)
        if (watch) {
            watchCase = WatchCase(this, panel) { link }
        } else if (mac) {
            macControls = MacControlBridge(this) { link }
        }

        val rootContainer = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(
                panel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            watchCase?.let { wc ->
                addView(
                    wc,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
            }
            macControls?.let { mc ->
                addView(mc.inputSink, FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM or Gravity.END))
            }
        }

        setContent {
            IdroidTheme {
                val padZoomVisible by panel.padZoomVisible.collectAsState()
                val zoomTakes by panel.zoomTakes.collectAsState()

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    AndroidView(
                        factory = { rootContainer },
                        modifier = Modifier.fillMaxSize()
                    )

                    if (!inPipState && padZoomVisible) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .safeDrawingPadding()
                                .padding(start = 14.dp, bottom = 14.dp)
                        ) {
                            FilledTonalIconButton(
                                onClick = { panel.togglePadZoom() },
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = IdroidCardElevated.copy(alpha = 0.85f),
                                    contentColor = if (zoomTakes) IdroidAccent else IdroidTextPrimary
                                ),
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("pad_zoom_button")
                            ) {
                                Icon(
                                    imageVector = if (zoomTakes) Icons.Filled.ZoomIn else Icons.Filled.TouchApp,
                                    contentDescription = stringResource(
                                        if (zoomTakes) R.string.pad_zoom_guest else R.string.pad_zoom_panel
                                    )
                                )
                            }
                        }
                    }

                    if (!inPipState) {
                        macControls?.let { MacControlsOverlay(bridge = it) }
                    }

                    GuestQuickActionsDialog(onRestarted = { runOnUiThread { recreate() } })
                    InstallHistoryDialog()
                    UpdateCheckDialogHost()
                }
            }
        }

        window.decorView.setOnApplyWindowInsetsListener { v, insets ->
            val shown = if (Build.VERSION.SDK_INT >= 30) {
                insets.isVisible(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            } else {
                @Suppress("DEPRECATION")
                (v.systemUiVisibility and View.SYSTEM_UI_FLAG_FULLSCREEN) == 0
            }
            if (shown) {
                ui.removeCallbacks(rehide)
                ui.postDelayed(rehide, REHIDE_MS)
            }
            v.onApplyWindowInsets(insets)
        }
        hideSystemBars()
        registerBackHandler()

        BatteryLink.start(this)
        TorchLink.start(this)
        camera = CameraLink(this) { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
        homeReady = HomeReady(this) { ready -> panel.onReady(ready) }
        if (device.ios()) Installer.recover(this)

        UpdateCheck.onLaunch(this)
        handleIntent(intent, isLaunch = true)
        bootGuest()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent, isLaunch = false)
    }

    private fun handleIntent(intent: Intent?, isLaunch: Boolean) {
        val action = intent?.action
        if (GuestQuickActions.ACTION == action) {
            GuestQuickActions.show()
        } else if (Installer.ACTION == action) {
            Installer.handle(this, intent)
        } else if (Kernel.hasRunningKernel() && PerformanceProfile.homeOnReopen(this)) {
            if (!isLaunch || !intent?.getBooleanExtra("no_home", false)!!) {
                panel.requestHomeOnConnect()
            }
        }
    }

    private fun bootGuest() {
        started = true
        bootFailed = false
        panel.clearFailure()
        if (Setup.firstBoot(this)) {
            panel.setStatus(
                getString(R.string.status_first_boot),
                getString(R.string.status_first_boot_detail)
            )
        }
        val gen = Kernel.generation()
        bootDeadline = SystemClock.uptimeMillis() + BOOT_WAIT_MS
        ui.removeCallbacks(watchBootRunnable)
        ui.postDelayed(watchBootRunnable, WATCH_POLL_MS)

        val app = applicationContext
        val pl = PanelLink(object : PanelLink.Listener {
            override fun onFrame(width: Int, height: Int, pixels: java.nio.ByteBuffer) {
                panel.onFrame(width, height, pixels)
            }

            override fun onPower(on: Boolean) {
                panel.onPower(on)
            }

            override fun onRefreshRate(hz: Int) {
                panel.onRefreshRate(hz)
            }

            override fun onConnection(source: PanelLink, connected: Boolean) {
                panel.onConnection(source, connected)
            }
        }, app)
        link = pl
        panel.setLink(pl)
        val au = AudioLink()
        audio = au

        Thread({
            val alreadyRunning = Kernel.hasRunningKernel()
            val state = Kernel.boot(app)
            if (isDestroyed || isFinishing) return@Thread
            Kernel.report(gen) {
                ui.post {
                    if (isDestroyed || isFinishing) return@post
                    when (state) {
                        Kernel.State.NO_FIRMWARE -> {
                            startActivity(
                                Intent(this, SetupActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            )
                            finish()
                        }
                        Kernel.State.FAILED -> bootFailed()
                        Kernel.State.RUNNING -> {
                            if (alreadyRunning) panel.markAlreadyBooted()
                            panel.observe(pl, Kernel.stats, !alreadyRunning)
                            pl.start(Kernel.panelPort)
                            au.start(Kernel.panelPort + 1)
                            syncRinger()
                        }
                    }
                }
            }
        }, "ikernel boot").start()
    }

    private fun bootFailed() {
        if (bootFailed) return
        bootFailed = true
        val detail = Kernel.why(this) ?: getString(R.string.status_failed_detail)
        panel.showFailure(getString(R.string.status_failed), detail)
    }

    override fun onResume() {
        super.onResume()
        WindowBrightness.apply(this)
        applyPerformanceProfile()
        hideSystemBars()
        homeReady?.start()
        if (haptics == null) haptics = HapticLink.open(this)
        startAudioRouting()
        registerRingerReceiver()
        syncRinger()
        if (GuestQuickActions.ACTION == intent?.action) GuestQuickActions.show()
    }

    override fun onPause() {
        stopAudioRouting()
        unregisterRingerReceiver()
        haptics?.close()
        haptics = null
        homeReady?.stop()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
            GuestClipboard.onPanelFocus(this)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= 26 &&
            getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean("pip", false) &&
            panel.showsIos()
        ) {
            val rect = RectF()
            panel.screen(rect)
            val ratio = if (!rect.isEmpty && rect.height() > 0f) {
                Rational(rect.width().roundToInt().coerceAtLeast(1), rect.height().roundToInt().coerceAtLeast(1))
            } else {
                val aspect = Device.current(this).aspect
                Rational((aspect * 1000).roundToInt(), 1000)
            }
            try {
                enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(ratio).build())
            } catch (_: IllegalStateException) {
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipState = isInPictureInPictureMode
        if (!isInPictureInPictureMode) hideSystemBars()
    }

    override fun onDestroy() {
        ui.removeCallbacks(rehide)
        ui.removeCallbacks(watchBootRunnable)
        unregisterBackHandler()
        haptics?.close()
        haptics = null
        homeReady?.stop()
        homeReady = null
        camera?.close()
        camera = null
        link?.stop()
        link = null
        audio?.stop()
        audio = null
        stopAudioRouting()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN
        val up = event.action == KeyEvent.ACTION_UP

        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (watch && (down || up)) {
                if (down) watchCase?.spin(code == KeyEvent.KEYCODE_VOLUME_UP, event.repeatCount)
                return true
            }
            if (down || up) {
                val usage = if (code == KeyEvent.KEYCODE_VOLUME_UP) PanelLink.USAGE_VOLUME_UP else PanelLink.USAGE_VOLUME_DOWN
                link?.key(usage, down)
                return true
            }
        }

        if (code == KeyEvent.KEYCODE_BACK && Build.VERSION.SDK_INT < 33) {
            if (mac && macControls?.isKeyboardOpen() == true) {
                if (up) macControls?.setKeyboardOpen(false)
                return true
            }
            if (panel.showsIos()) {
                if (down && event.repeatCount == 0) link?.key(PanelLink.USAGE_HOME, true)
                else if (up) link?.key(PanelLink.USAGE_HOME, false)
                return true
            }
        }

        if (mac && macControls?.handleKeyEvent(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { c ->
                c.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun registerBackHandler() {
        if (Build.VERSION.SDK_INT >= 34) {
            val cb = object : OnBackAnimationCallback {
                override fun onBackStarted(backEvent: BackEvent) {
                    if (mac && macControls?.isKeyboardOpen() == true) return
                    panel.backStart(backEvent.touchX, backEvent.touchY)
                }

                override fun onBackProgressed(backEvent: BackEvent) {
                    if (mac && macControls?.isKeyboardOpen() == true) return
                    panel.backMove(backEvent.touchX, backEvent.touchY)
                }

                override fun onBackCancelled() {
                    panel.backEnd(false)
                }

                override fun onBackInvoked() {
                    if (mac && macControls?.isKeyboardOpen() == true) {
                        macControls?.setKeyboardOpen(false)
                        return
                    }
                    panel.backEnd(true)
                }
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backCallback = cb
        } else if (Build.VERSION.SDK_INT >= 33) {
            val cb = OnBackInvokedCallback {
                if (mac && macControls?.isKeyboardOpen() == true) {
                    macControls?.setKeyboardOpen(false)
                } else {
                    triggerHomePress()
                }
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backCallback = cb
        }
    }

    private fun unregisterBackHandler() {
        if (Build.VERSION.SDK_INT >= 33) {
            (backCallback as? OnBackInvokedCallback)?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            backCallback = null
        }
    }

    private fun triggerHomePress() {
        val active = link ?: return
        active.key(PanelLink.USAGE_HOME, true)
        ui.postDelayed({ link?.key(PanelLink.USAGE_HOME, false) }, 45L)
    }

    private fun applyPerformanceProfile() {
        val full = PerformanceProfile.current(this) == PerformanceProfile.Mode.FULL_POWER
        val pm = getSystemService(android.os.PowerManager::class.java)
        if (Build.VERSION.SDK_INT >= 24 && pm?.isSustainedPerformanceModeSupported == true) {
            window.setSustainedPerformanceMode(full)
        }
    }

    private fun startAudioRouting() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = refreshVolumeLink(am)
            override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = refreshVolumeLink(am)
        }
        audioDevices = cb
        am.registerAudioDeviceCallback(cb, ui)
        refreshVolumeLink(am)

        val vr = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                syncHostVolumeToGuest(am)
            }
        }
        volumeReceiver = vr
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(vr, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(vr, filter)
    }

    private fun stopAudioRouting() {
        val am = getSystemService(AudioManager::class.java)
        audioDevices?.let { am?.unregisterAudioDeviceCallback(it) }
        audioDevices = null
        volumeReceiver?.let {
            try { unregisterReceiver(it) } catch (_: IllegalArgumentException) {}
        }
        volumeReceiver = null
        volumeLink?.stop()
        volumeLink = null
    }

    private fun refreshVolumeLink(am: AudioManager) {
        if (volumeLink != null) return
        val sockPath = File(Kernel.home(this), "volume.sock").path
        val vl = VolumeLink(sockPath) { v ->
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) return@VolumeLink
            val clamped = v.coerceIn(0f, 1f)
            if (abs(clamped - lastAppliedVolume) < 0.02f &&
                SystemClock.uptimeMillis() - lastVolumeUpdateAt < 300L
            ) {
                return@VolumeLink
            }
            lastAppliedVolume = clamped
            lastVolumeUpdateAt = SystemClock.uptimeMillis()
            val targetIdx = (clamped * max).roundToInt().coerceIn(0, max)
            ui.post {
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != targetIdx) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
                }
            }
        }
        vl.start()
        volumeLink = vl
        syncHostVolumeToGuest(am)
    }

    private fun syncHostVolumeToGuest(am: AudioManager) {
        val vl = volumeLink ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
        if (abs(cur - lastReportedVolume) < 0.02f) return
        lastReportedVolume = cur
        vl.set(cur)
    }

    private fun registerRingerReceiver() {
        val rr = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                syncRinger()
            }
        }
        ringerReceiver = rr
        val filter = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rr, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(rr, filter)
    }

    private fun unregisterRingerReceiver() {
        ringerReceiver?.let {
            try { unregisterReceiver(it) } catch (_: IllegalArgumentException) {}
        }
        ringerReceiver = null
    }

    private fun syncRinger() {
        val am = getSystemService(AudioManager::class.java) ?: return
        link?.ringer(am.ringerMode == AudioManager.RINGER_MODE_NORMAL)
    }

    companion object {
        private const val REHIDE_MS = 2000L
        private const val WATCH_POLL_MS = 1000L
        private const val BOOT_WAIT_MS = 300_000L
    }
}
