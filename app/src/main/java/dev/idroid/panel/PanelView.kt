// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Choreographer
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The phone's front: SurfaceView presenting iOS frames / DisplayLink layer, edge-swipe rim
 * translation, iPad pinch-to-zoom state, and the BootAnimation splash transition.
 */
@SuppressLint("ViewConstructor")
class PanelView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, PanelLink.Listener {
    @Volatile
    private var requestedHz = 0
    @Volatile
    private var saverOn = saverOnNow()

    private val saverObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val saver = saverOnNow()
            if (saver == saverOn) return
            saverOn = saver
            applyRate(effectiveHz(saver))
        }
    }

    private val device = Device.current(context)
    private val watch = device == Device.WATCH
    private val mac = device == Device.MAC
    private val isPad = device == Device.PAD
    private val defaultAspect: Float = if (mac) {
        val geom = Device.macPanelGeometry(context)
        geom[0].toFloat() / geom[1].toFloat()
    } else {
        device.aspect
    }
    private val readyAtLatest = when {
        watch -> WATCH_READY_MS
        mac -> MAC_READY_MS
        else -> READY_AT_LATEST_MS
    }

    @Volatile
    private var pixelScale = 0f

    private val _zoomTakes = MutableStateFlow(true)
    val zoomTakes: StateFlow<Boolean> = _zoomTakes

    private val _padZoomVisible = MutableStateFlow(false)
    val padZoomVisible: StateFlow<Boolean> = _padZoomVisible

    fun togglePadZoom() {
        _zoomTakes.value = !_zoomTakes.value
    }

    private var zoom = 1f
    private var zoomX = 0.5f
    private var zoomY = 0.5f
    private var zooming = false
    private var zoomFrom = 0f
    private var zoomSpan = 0f
    private var zoomAtX = 0f
    private var zoomAtY = 0f
    private var onLayoutListener: (() -> Unit)? = null
    private val outline = Path()
    private val pose = Matrix()
    private val poseBack = Matrix()
    private var posed = false
    private var away = false

    private val lock = Any()
    private var frame: Bitmap? = null
    private var surfaceReady = false
    @Volatile
    private var panelOn = true
    private var stats: BootStats? = null
    private var linkBaseline = 0L

    private var connected = false
    private var ready = false
    private var connectedAt = 0L
    private var readyAt = 0L
    private var framesAtReady = 0L
    private var framesSeen = 0L
    private var lastFrameAt = 0L
    private var firstFrameAt = 0L
    private var linkFrames = 0L
    @Volatile
    private var laidOutSize = 0L
    private val screenRect = RectF()
    private var exclusionWidth = 0
    private var exclusionHeight = 0
    private var exclusionDensity = 0f
    private var exclusionActive = false
    private val controlsRefreshQueued = AtomicBoolean()
    private val controlsRefresh = Runnable {
        controlsRefreshQueued.set(false)
        updateControls()
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY
        textAlign = Paint.Align.CENTER
    }
    private val pointerOfFinger = IntArray(MAX_FINGERS) { -1 }
    private val fingerX = FloatArray(MAX_FINGERS)
    private val fingerY = FloatArray(MAX_FINGERS)

    private var waking = false
    @Volatile
    private var status = ""
    @Volatile
    private var statusDetail = ""
    @Volatile
    private var failed = false
    @Volatile
    private var alreadyBooted = false
    @Volatile
    private var homeOnConnect = false
    private var lastLayoutW = 0
    private var lastLayoutH = 0
    private val drawLock = Any()
    private var link: PanelLink? = null

    private val animation = BootAnimation()
    private var downSince = SystemClock.uptimeMillis()
    private var splashStart = 0L
    private var splashFade = 0L
    private var ticking = false
    private val tick = Choreographer.FrameCallback {
        ticking = false
        draw()
        keepMoving()
    }

    init {
        holder.setFormat(PixelFormat.RGBA_8888)
        holder.addCallback(this)
    }

    fun observe(source: PanelLink, boot: BootStats?, fresh: Boolean) {
        synchronized(lock) {
            if (link !== source) return
            stats = boot
            linkBaseline = linkFrames
            if (boot != null && !fresh) boot.resume(SystemClock.elapsedRealtime(), DisplayLink.frames())
        }
    }

    fun sampleFrames() {
        synchronized(lock) {
            val s = stats
            if (s != null && s === Kernel.stats && !s.ended()) {
                s.sample(SystemClock.elapsedRealtime(), DisplayLink.frames() + linkFrames - linkBaseline)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor("low_power"), false, saverObserver
        )
        val hz = requestedHz
        if (hz > 0) onRefreshRate(hz)
    }

    override fun onDetachedFromWindow() {
        context.contentResolver.unregisterContentObserver(saverObserver)
        super.onDetachedFromWindow()
    }

    fun setStatus(line: String, detail: String) {
        status = line
        statusDetail = detail
        draw()
    }

    fun showFailure(line: String, detail: String) {
        status = line
        statusDetail = detail
        failed = true
        draw()
    }

    fun clearFailure() {
        layerFramesAtBoot = DisplayLink.frames()
        requestedHz = 0
        failed = false
        alreadyBooted = false
        homeOnConnect = false
        status = ""
        statusDetail = ""
        draw()
    }

    fun markAlreadyBooted() {
        synchronized(lock) {
            alreadyBooted = true
            ready = true
            if (readyAt == 0L) readyAt = SystemClock.uptimeMillis()
            splashStart = 0L
            splashFade = 0L
            firstFrameAt = 0L
        }
        draw()
    }

    fun requestHomeOnConnect() {
        homeOnConnect = true
        val isConnected: Boolean
        val isOn: Boolean
        synchronized(lock) {
            isConnected = connected
            isOn = panelOn
        }
        if (isConnected) {
            homeOnConnect = false
            triggerHome(isOn)
        }
    }

    private fun triggerHome(isOn: Boolean) {
        if (link == null) return
        post {
            val active = link ?: return@post
            if (!isOn) {
                active.key(PanelLink.USAGE_POWER, true)
                active.key(PanelLink.USAGE_POWER, false)
            }
            postDelayed({
                val l = link ?: return@postDelayed
                l.key(PanelLink.USAGE_HOME, true)
                postDelayed({
                    link?.key(PanelLink.USAGE_HOME, false)
                }, 45)
            }, if (isOn) 0 else 160)
        }
    }

    fun setLink(link: PanelLink) {
        synchronized(lock) { this.link = link }
        onConnection(link, false)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val w = right - left
        val h = bottom - top
        if (w > 0 && h > 0 && (w != lastLayoutW || h != lastLayoutH)) {
            lastLayoutW = w
            lastLayoutH = h
            layoutScreen(w, h)
        }
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(w, h)
    }

    private fun updateControls() {
        if (isPad) _padZoomVisible.value = !failed && showsIos()
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(width, height)
    }

    private fun refreshControls() {
        if (!isPad && Build.VERSION.SDK_INT < 29) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateControls()
        } else if (controlsRefreshQueued.compareAndSet(false, true)) {
            post(controlsRefresh)
        }
    }

    @TargetApi(29)
    private fun updateGestureExclusion(width: Int, height: Int) {
        if (!showsIos()) {
            if (exclusionActive || exclusionWidth != 0) {
                exclusionActive = false
                exclusionWidth = 0
                exclusionHeight = 0
                systemGestureExclusionRects = emptyList()
            }
            return
        }
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        if (exclusionActive && width == exclusionWidth && height == exclusionHeight && density == exclusionDensity) return
        val exclW = min(width / 2, ceil((GESTURE_EXCLUSION_WIDTH_DP * density).toDouble()).toInt())
        val exclH = min(height, (GESTURE_EXCLUSION_HEIGHT_DP * density).toInt())
        if (exclW <= 0 || exclH <= 0) return
        exclusionActive = true
        exclusionWidth = width
        exclusionHeight = height
        exclusionDensity = density
        val exclTop = (height - exclH) / 2
        systemGestureExclusionRects = listOf(Rect(0, exclTop, exclW, exclTop + exclH))
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        synchronized(lock) {
            surfaceReady = true
            downSince = SystemClock.uptimeMillis()
        }
        DisplayLink.surface(this, holder.surface)
        placeLayer()
        applyRateNow()
        draw()
        keepMoving()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        layoutScreen(width, height)
        draw()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        DisplayLink.surface(this, null)
        synchronized(lock) {
            surfaceReady = false
        }
    }

    private fun layoutScreen(width: Int, height: Int) {
        var aspect = defaultAspect
        var panelWidth = 0
        var hostSize = 0L
        synchronized(lock) {
            frame?.let {
                aspect = it.width.toFloat() / it.height.toFloat()
                panelWidth = it.width
            }
        }
        if (panelWidth == 0 && !watch) {
            hostSize = DisplayLink.frameSize()
            val hw = (hostSize ushr 32).toInt()
            val hh = hostSize.toInt()
            if (hw > 0 && hh > 0) {
                aspect = hw.toFloat() / hh.toFloat()
                panelWidth = hw
            } else {
                hostSize = 0L
            }
        }
        var topInset = 0
        if (!watch && !mac && Build.VERSION.SDK_INT >= 28 && PerformanceProfile.avoidCutout(context)) {
            val cutout = rootWindowInsets?.displayCutout
            if (cutout != null) topInset = max(0, cutout.safeInsetTop)
        }
        val availHeight = max(1, height - topInset)
        var w = min(width.toFloat(), availHeight * aspect)
        if (watch) {
            w *= WATCH_FILL
            if (panelWidth == 0) panelWidth = Device.WATCH.panelWidth
            if (w >= 2 * panelWidth) w = floor((w / panelWidth).toDouble()).toFloat() * panelWidth
        }
        var h = w / aspect
        pixelScale = if (panelWidth > 0) w / panelWidth else 0f
        laidOutSize = hostSize
        var left = (width - w) / 2f
        var top = topInset + (availHeight - h) / 2f
        synchronized(lock) {
            if (isPad && zoom > 1f) {
                w *= zoom
                h *= zoom
                pixelScale *= zoom
                left = if (w <= width) (width - w) / 2f else max(width - w, min(0f, width / 2f - zoomX * w))
                top = if (h <= height) (height - h) / 2f else max(height - h, min(0f, height / 2f - zoomY * h))
                zoomX = (width / 2f - left) / w
                zoomY = (height / 2f - top) / h
            }
            screenRect.set(left, top, left + w, top + h)
            outline.rewind()
            if (watch) outline.addRoundRect(screenRect, w * WATCH_CORNER, w * WATCH_CORNER, Path.Direction.CW)
        }
        placeLayer()
        onLayoutListener?.let { post(it) }
    }

    fun pose(m: Matrix?, away: Boolean) {
        val hidden: Boolean
        synchronized(lock) {
            val was = this.away
            posed = m != null && m.invert(poseBack)
            if (posed && m != null) pose.set(m)
            this.away = away || (m != null && !posed)
            hidden = this.away && !was
        }
        if (hidden) cancelTouches()
        draw()
    }

    fun canPose(): Boolean = DisplayLink.frames() == layerFramesAtBoot

    fun cancelTouches() {
        val activeLink = link ?: return
        val now = SystemClock.uptimeMillis() * 1_000_000L
        for (f in 0 until MAX_FINGERS) {
            if (pointerOfFinger[f] < 0) continue
            activeLink.touch(now, f, PanelLink.CANCEL, fingerX[f], fingerY[f])
            pointerOfFinger[f] = -1
        }
        if (waking) {
            waking = false
            refreshControls()
            activeLink.key(PanelLink.USAGE_POWER, false)
        }
    }

    fun screen(out: RectF) {
        synchronized(lock) { out.set(screenRect) }
    }

    fun pixelScale(): Float = pixelScale

    fun onLayout(r: (() -> Unit)?) {
        onLayoutListener = r
    }

    private fun placeLayer() {
        val l: Int
        val t: Int
        val w: Int
        val h: Int
        val alpha: Float
        synchronized(lock) {
            l = screenRect.left.roundToInt()
            t = screenRect.top.roundToInt()
            w = screenRect.width().roundToInt()
            h = screenRect.height().roundToInt()
            alpha = shown(SystemClock.uptimeMillis())
        }
        DisplayLink.alpha(this, if (failed) 0f else alpha)
        DisplayLink.panel(this, l, t, w, h, panelOn)
    }

    private fun draw() {
        synchronized(drawLock) {
            var alpha = 0f
            val byFrame: Boolean
            synchronized(lock) {
                if (!surfaceReady) return
                byFrame = frame == null
            }
            if (byFrame) layoutByFrameSize()
            synchronized(lock) {
                if (!surfaceReady) return
                var c: Canvas? = null
                try {
                    c = holder.lockHardwareCanvas()
                } catch (_: IllegalStateException) {
                } catch (_: IllegalArgumentException) {
                }
                if (c == null) {
                    try {
                        c = holder.lockCanvas()
                    } catch (_: IllegalStateException) {
                    } catch (_: IllegalArgumentException) {
                    }
                }
                if (c == null) return
                try {
                    c.drawColor(Color.BLACK)
                    c.save()
                    val turned = canPose()
                    if (posed && turned) c.concat(pose)
                    if (away && turned) c.clipRect(0, 0, 0, 0)
                    else if (watch) c.clipPath(outline)
                    else c.clipRect(screenRect)
                    val now = SystemClock.uptimeMillis()
                    val shownFrac = iosShown(now)
                    if (failed) {
                        drawFailure(c)
                    } else {
                        val bmp = frame
                        if (bmp != null && panelOn && shownFrac > 0f) {
                            c.drawBitmap(bmp, null, screenRect, bitmapPaint)
                        }
                        if (splashStart != 0L) {
                            drawSplash(c, splashTime(now), if (bmp != null) 1f - shownFrac else 1f)
                        }
                    }
                    c.restore()
                } finally {
                    try {
                        holder.unlockCanvasAndPost(c)
                    } catch (_: IllegalStateException) {
                    } catch (_: IllegalArgumentException) {
                    }
                }
                alpha = shown(SystemClock.uptimeMillis())
            }
            DisplayLink.alpha(this, if (failed) 0f else alpha)
            refreshControls()
        }
    }

    private fun zoomTouch(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (!_zoomTakes.value) return false
        if (!zooming) {
            if (action != MotionEvent.ACTION_POINTER_DOWN || e.pointerCount != 2) return false
            cancelTouches()
            zooming = true
            zoomSpan = 0f
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            zooming = false
            return true
        }
        if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_POINTER_DOWN) {
            zoomSpan = 0f
            return true
        }
        if (action != MotionEvent.ACTION_MOVE || e.pointerCount < 2) return true
        val x0 = e.getX(0)
        val y0 = e.getY(0)
        val x1 = e.getX(1)
        val y1 = e.getY(1)
        val span = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
        val mx = (x0 + x1) / 2f
        val my = (y0 + y1) / 2f
        val vW = width
        val vH = height
        synchronized(lock) {
            if (zoomSpan <= 0f || screenRect.isEmpty) {
                zoomSpan = max(1f, span)
                zoomFrom = zoom
                zoomAtX = (mx - screenRect.left) / max(1f, screenRect.width())
                zoomAtY = (my - screenRect.top) / max(1f, screenRect.height())
                return true
            }
            val to = max(1f, min(ZOOM_MOST, zoomFrom * span / zoomSpan))
            val w = screenRect.width() / zoom * to
            val h = screenRect.height() / zoom * to
            zoom = to
            zoomX = (vW / 2f - (mx - zoomAtX * w)) / w
            zoomY = (vH / 2f - (my - zoomAtY * h)) / h
        }
        layoutScreen(vW, vH)
        draw()
        return true
    }

    private fun drawFailure(c: Canvas) {
        textPaint.alpha = 230
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = screenRect.width() * 0.045f
        c.drawText(status, screenRect.centerX(), screenRect.centerY() - screenRect.width() * 0.03f, textPaint)
        textPaint.textSize = screenRect.width() * 0.03f
        val room = screenRect.width() * 0.92f
        val said = statusDetail
        val line = TextPaint(textPaint).apply { textAlign = Paint.Align.LEFT }
        val detail = StaticLayout.Builder.obtain(said, 0, said.length, line, room.toInt())
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(3)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        c.save()
        c.translate(screenRect.centerX() - room / 2f, screenRect.centerY())
        detail.draw(c)
        c.restore()
    }

    fun layoutByFrameSize() {
        val size = DisplayLink.frameSize()
        if (size == 0L || size == laidOutSize || watch) return
        if (width <= 0 || height <= 0) return
        layoutScreen(width, height)
    }

    private fun keepMoving() {
        val moving: Boolean
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            val up = up(now)
            moving = surfaceReady && if (splashStart == 0L) !up
            else splashFade != 0L || up || now - splashStart < (BootAnimation.INTRO * 1000).toLong()
        }
        if (moving && !ticking) {
            ticking = true
            Choreographer.getInstance().postFrameCallback(tick)
        }
    }

    private fun splashTime(now: Long): Float =
        min(BootAnimation.INTRO, (now - splashStart) / 1000f)

    private fun iosShown(now: Long): Float {
        if (!up(now)) {
            splashFade = 0L
            val delay = if (alreadyBooted) 3000L else SPLASH_AFTER_MS
            if (splashStart == 0L && now - downSince >= delay) splashStart = now
        } else if (splashStart != 0L) {
            if (alreadyBooted && splashFade == 0L) splashFade = now
            else if (splashFade == 0L && homeShown(now) && now - splashStart >= (BootAnimation.INTRO * 1000).toLong()) {
                splashFade = now
            }
            if (splashFade != 0L && now - splashFade >= SPLASH_FADE_MS) {
                splashStart = 0L
                splashFade = 0L
            }
        }
        return shown(now)
    }

    private fun homeShown(now: Long): Boolean {
        if (!ready) return true
        val frames = DisplayLink.frames() + linkFrames
        if (frames != framesSeen) {
            framesSeen = frames
            lastFrameAt = now
            if (firstFrameAt == 0L && frames != framesAtReady) firstFrameAt = now
        }
        if (firstFrameAt == 0L) return now - readyAt >= NO_FRAMES_MS
        return now - lastFrameAt >= QUIET_MS || now - firstFrameAt >= MOVING_MS
    }

    private fun up(now: Long): Boolean {
        if (mac) return connected && (DisplayLink.frames() + linkFrames > 0 || now - connectedAt >= readyAtLatest)
        return connected && (ready || now - connectedAt >= readyAtLatest)
    }

    private fun shown(now: Long): Float {
        if (splashStart == 0L) return if (up(now)) 1f else 0f
        return if (splashFade == 0L) 0f else min(1f, (now - splashFade).toFloat() / SPLASH_FADE_MS)
    }

    private fun drawSplash(c: Canvas, t: Float, opacity: Float) {
        @Suppress("DEPRECATION")
        val saved = if (opacity < 1f) c.saveLayerAlpha(screenRect, (255 * opacity).toInt()) else c.save()
        c.drawColor(Color.BLACK)
        val unit = screenRect.width() * SPLASH_WIDTH / BootAnimation.WIDTH
        val cy = screenRect.centerY() - (BootAnimation.TOP + BootAnimation.BOTTOM) / 2f * unit
        animation.draw(c, screenRect.centerX(), cy, unit, t)
        val told = max(0f, min(1f, (t - BootAnimation.INTRO + 0.6f) / 0.6f))
        if (told > 0f) {
            val y = cy + BootAnimation.BOTTOM * unit + screenRect.width() * 0.14f
            textPaint.alpha = (200 * told).toInt()
            textPaint.textSize = screenRect.width() * 0.045f
            c.drawText(status, screenRect.centerX(), y, textPaint)
            textPaint.textSize = screenRect.width() * 0.03f
            val room = screenRect.width() * 0.92f
            val said = statusDetail
            val line = TextPaint(textPaint).apply { textAlign = Paint.Align.LEFT }
            val detail = StaticLayout.Builder.obtain(said, 0, said.length, line, room.toInt())
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
            c.save()
            c.translate(screenRect.centerX() - room / 2f, y + screenRect.width() * 0.07f - line.textSize)
            detail.draw(c)
            c.restore()
        }
        c.restoreToCount(saved)
    }

    override fun onFrame(width: Int, height: Int, pixels: ByteBuffer) {
        var resized = false
        synchronized(lock) {
            var bmp = frame
            if (bmp == null || bmp.width != width || bmp.height != height) {
                bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                frame = bmp
                resized = true
            }
            bmp.copyPixelsFromBuffer(pixels)
            ++linkFrames
        }
        if (resized) layoutScreen(this.width, this.height)
        draw()
    }

    override fun onPower(on: Boolean) {
        panelOn = on
        if (homeOnConnect && !watch && !mac) {
            homeOnConnect = false
            triggerHome(on)
        }
        placeLayer()
        draw()
        refreshControls()
    }

    override fun onRefreshRate(hz: Int) {
        if (hz > requestedHz) requestedHz = hz
        applyRateNow()
    }

    private fun saverOnNow(): Boolean {
        if (PerformanceProfile.current(context) == PerformanceProfile.Mode.FULL_POWER) return false
        return context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
    }

    private fun effectiveHz(saver: Boolean): Int {
        if (!saver) return requestedHz
        var hz = Gpu.allowedRate(context, true).roundToInt()
        if (hz < 10) hz = 60
        return if (requestedHz > 0) min(hz, requestedHz) else hz
    }

    private fun applyRateNow() {
        val saver = saverOnNow()
        saverOn = saver
        applyRate(effectiveHz(saver))
    }

    @Suppress("DEPRECATION")
    private fun applyRate(hz: Int) {
        if (hz <= 0) return
        DisplayLink.frameRate(this, hz.toFloat())
        post {
            val display = display
            val activity = context as? Activity
            if (display == null || activity == null) return@post
            val now = display.mode
            var best: Display.Mode? = null
            for (m in display.supportedModes) {
                if (m.physicalWidth != now.physicalWidth || m.physicalHeight != now.physicalHeight) continue
                if (m.refreshRate < 58f) continue
                val enough = m.refreshRate > hz - 1
                val bestEnough = best != null && best.refreshRate > hz - 1
                if (best == null || (enough && !bestEnough) ||
                    (enough == bestEnough && if (enough) m.refreshRate < best.refreshRate else m.refreshRate > best.refreshRate)
                ) {
                    best = m
                }
            }
            if (best == null) return@post
            val window = activity.window
            val attrs = window.attributes
            if (attrs.preferredDisplayModeId == best.modeId) return@post
            attrs.preferredDisplayModeId = best.modeId
            window.attributes = attrs
        }
    }

    override fun onConnection(source: PanelLink, connected: Boolean) {
        synchronized(lock) {
            if (link !== source) return
            val now = SystemClock.uptimeMillis()
            val wasUp = up(now)
            if (connected) stats?.connection(SystemClock.elapsedRealtime())
            this.connected = connected
            connectedAt = now
            if (wasUp) downSince = now
        }
        if (connected) postDelayed({ draw(); keepMoving() }, readyAtLatest)
        if (!connected) pointerOfFinger.fill(-1)
        draw()
        post { keepMoving() }
        refreshControls()
    }

    fun onReady(isReady: Boolean) {
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            val wasUp = up(now)
            if (isReady) stats?.home(SystemClock.elapsedRealtime())
            if (isReady && !ready) {
                readyAt = now
                framesAtReady = DisplayLink.frames() + linkFrames
                framesSeen = framesAtReady
                firstFrameAt = 0L
            }
            ready = isReady
            if (wasUp && !up(now)) downSince = now
        }
        draw()
        post { keepMoving() }
        refreshControls()
    }

    private fun fingerOf(pointerId: Int, assign: Boolean): Int {
        for (f in 0 until MAX_FINGERS) if (pointerOfFinger[f] == pointerId) return f
        if (assign) {
            for (f in 0 until MAX_FINGERS) {
                if (pointerOfFinger[f] < 0) {
                    pointerOfFinger[f] = pointerId
                    return f
                }
            }
        }
        return -1
    }

    private fun timeOf(e: MotionEvent): Long =
        if (Build.VERSION.SDK_INT >= 34) e.eventTimeNanos else e.eventTime * 1_000_000L

    private fun timeOf(e: MotionEvent, h: Int): Long =
        if (Build.VERSION.SDK_INT >= 34) e.getHistoricalEventTimeNanos(h) else e.getHistoricalEventTime(h) * 1_000_000L

    private fun atRim(py: Float): Float {
        if (mac) return py
        val m = resources.displayMetrics
        val dpi = if (m.ydpi in 100f..1000f) m.ydpi else m.densityDpi.toFloat()
        val band = RIM_MM / 25.4f * dpi
        synchronized(lock) {
            val bottomRim = !isPad || screenRect.bottom >= height - band
            val topRim = !isPad || screenRect.top <= band
            if (bottomRim && py >= screenRect.bottom - band) return screenRect.bottom
            if (topRim && py <= screenRect.top + band) return screenRect.top
            return py
        }
    }

    private fun send(nanos: Long, finger: Int, phase: Int, px: Float, py: Float) {
        val activeLink = link ?: return
        val x: Float
        val y: Float
        synchronized(lock) {
            x = (px - screenRect.left) / screenRect.width()
            y = (py - screenRect.top) / screenRect.height()
        }
        fingerX[finger] = max(0f, min(1f, x))
        fingerY[finger] = max(0f, min(1f, y))
        activeLink.touch(nanos, finger, phase, fingerX[finger], fingerY[finger])
    }

    private var backFinger = -1
    private var backEnding = false
    private var backX = 0f
    private var backY = 0f

    fun backStart(touchX: Float, touchY: Float): Boolean {
        val activeLink = link ?: return false
        if (!showsIos()) return false
        if (backFinger >= 0) return true
        val f = fingerOf(SYNTHETIC, true)
        if (f < 0) return true
        backFinger = f
        backEnding = false
        backX = 0f
        backY = panelY(touchY)
        activeLink.touch(0L, f, PanelLink.DOWN, 0f, backY)
        backMove(touchX, touchY)
        return true
    }

    fun backMove(touchX: Float, touchY: Float) {
        val activeLink = link ?: return
        if (!backHeld() || backEnding) return
        val x: Float
        synchronized(lock) {
            x = (touchX - screenRect.left) / screenRect.width()
        }
        backX = max(0f, min(1f, x))
        backY = panelY(touchY)
        activeLink.touch(0L, backFinger, PanelLink.MOVE, backX, backY)
    }

    fun backEnd(commit: Boolean) {
        if (!backHeld() || backEnding) return
        backEnding = true
        val f = backFinger
        val from = backX
        val to = if (commit) max(backX, BACK_COMMIT_X) else 0f
        for (s in 1..BACK_END_STEPS) {
            postDelayed({
                val activeLink = link ?: return@postDelayed
                if (backFinger != f || !backHeld()) return@postDelayed
                backX = from + (to - from) * s / BACK_END_STEPS
                activeLink.touch(0L, f, PanelLink.MOVE, backX, backY)
                if (s == BACK_END_STEPS) {
                    activeLink.touch(0L, f, PanelLink.UP, backX, backY)
                    pointerOfFinger[f] = -1
                    backFinger = -1
                }
            }, s * BACK_END_STEP_MS)
        }
    }

    fun showsIos(): Boolean {
        if (link == null || !panelOn || waking) return false
        synchronized(lock) { return connected && splashStart == 0L }
    }

    private fun backHeld(): Boolean {
        if (backFinger >= 0 && pointerOfFinger[backFinger] != SYNTHETIC) backFinger = -1
        return backFinger >= 0
    }

    private fun panelY(py: Float): Float {
        synchronized(lock) { return max(0f, min(1f, (py - screenRect.top) / screenRect.height())) }
    }

    private var downX = -1f
    private var takenEdgeValue = EDGE_NONE

    private fun noteEdge(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                takenEdgeValue = EDGE_NONE
            }
            MotionEvent.ACTION_UP -> downX = -1f
            MotionEvent.ACTION_CANCEL -> if (downX >= 0f) {
                val edge = min(width / 4f, BACK_EDGE_DP * resources.displayMetrics.density)
                takenEdgeValue = when {
                    downX <= edge -> EDGE_LEFT
                    downX >= width - edge -> EDGE_RIGHT
                    else -> EDGE_NONE
                }
                downX = -1f
            }
        }
    }

    fun takenEdge(): Int {
        val edge = takenEdgeValue
        takenEdgeValue = EDGE_NONE
        return edge
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        noteEdge(e)
        var back: Matrix? = null
        if (canPose()) {
            synchronized(lock) {
                if (away) return true
                if (posed) back = Matrix(poseBack)
            }
        }
        val m = back ?: return touch(e)
        val on = MotionEvent.obtain(e)
        on.transform(m)
        return try {
            touch(on)
        } finally {
            on.recycle()
        }
    }

    private fun touch(e: MotionEvent): Boolean {
        val activeLink = link ?: return false
        val action = e.actionMasked
        synchronized(lock) {
            if (splashStart != 0L) {
                if (up(SystemClock.uptimeMillis()) && splashFade == 0L && action == MotionEvent.ACTION_DOWN) {
                    splashFade = SystemClock.uptimeMillis()
                    post { keepMoving() }
                }
                return true
            }
        }
        if (action == MotionEvent.ACTION_DOWN && !panelOn) {
            waking = true
            refreshControls()
            activeLink.key(PanelLink.USAGE_POWER, true)
        }
        if (waking) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                waking = false
                refreshControls()
                activeLink.key(PanelLink.USAGE_POWER, false)
            }
            return true
        }
        if (isPad && zoomTouch(e)) return true
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val f = fingerOf(e.getPointerId(i), true)
                if (f >= 0) send(timeOf(e), f, PanelLink.DOWN, e.getX(i), atRim(e.getY(i)))
            }
            MotionEvent.ACTION_MOVE -> {
                for (h in 0..e.historySize) {
                    val last = h == e.historySize
                    val at = if (last) timeOf(e) else timeOf(e, h)
                    for (i in 0 until e.pointerCount) {
                        val f = fingerOf(e.getPointerId(i), false)
                        if (f < 0) continue
                        if (last) send(at, f, PanelLink.MOVE, e.getX(i), e.getY(i))
                        else send(at, f, PanelLink.MOVE, e.getHistoricalX(i, h), e.getHistoricalY(i, h))
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                val f = fingerOf(e.getPointerId(i), false)
                if (f >= 0) {
                    send(timeOf(e), f, PanelLink.UP, e.getX(i), e.getY(i))
                    pointerOfFinger[f] = -1
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until e.pointerCount) {
                    val f = fingerOf(e.getPointerId(i), false)
                    if (f >= 0) {
                        send(timeOf(e), f, PanelLink.CANCEL, e.getX(i), e.getY(i))
                        pointerOfFinger[f] = -1
                    }
                }
            }
        }
        return true
    }

    companion object {
        private const val WATCH_FILL = 0.70f
        const val WATCH_CORNER = 0.2f
        private const val ZOOM_MOST = 4f
        private const val MAX_FINGERS = 5
        private const val RIM_MM = 5f
        private const val GESTURE_EXCLUSION_HEIGHT_DP = 200f
        private const val GESTURE_EXCLUSION_WIDTH_DP = 48f
        private const val SPLASH_AFTER_MS = 300L
        private const val SPLASH_FADE_MS = 500L
        private const val SPLASH_WIDTH = 0.22f
        private const val READY_AT_LATEST_MS = 120_000L
        private const val WATCH_READY_MS = 45_000L
        private const val MAC_READY_MS = 12_000L
        private const val QUIET_MS = 300L
        private const val MOVING_MS = 1500L
        private const val NO_FRAMES_MS = 3000L

        @Volatile
        private var layerFramesAtBoot = 0L

        private const val SYNTHETIC = -2
        private const val BACK_COMMIT_X = 0.6f
        private const val BACK_END_STEPS = 4
        private const val BACK_END_STEP_MS = 12L

        const val EDGE_NONE = 0
        const val EDGE_LEFT = 1
        const val EDGE_RIGHT = 2
        private const val BACK_EDGE_DP = 64f
    }
}
