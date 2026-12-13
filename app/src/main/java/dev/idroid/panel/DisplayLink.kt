// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.view.Surface

/**
 * The panel's pictures with no copy (app/jni/display.c, kernel/display_link.h): the buffers the
 * GPU drew them into, set on a layer over the panel's view. Where the device or the system
 * has none of it (no library, Android before 10), nothing here does anything and the panel
 * shows the frames the panel link brings.
 */
object DisplayLink {
    // The native display presents one panel. A previous Activity can destroy its surface
    // after the replacement has attached (for example after installing an update).
    @Volatile
    private var owner: PanelView? = null

    /** Whether this device has it. */
    @JvmField
    val LOADED: Boolean = try {
        System.loadLibrary("idroidpanel")
        true
    } catch (_: Throwable) {
        false
    }

    /** The surface the layer lies on, or null when there is none. */
    @JvmStatic
    @Synchronized
    fun surface(view: PanelView, surface: Surface?) {
        if (!LOADED || (surface == null && owner !== view)) return
        owner = if (surface == null) null else view
        setSurface(surface)
    }

    /** The panel's rectangle on that surface, and whether the panel is on. */
    @JvmStatic
    @Synchronized
    fun panel(view: PanelView, left: Int, top: Int, width: Int, height: Int, on: Boolean) {
        if (view === owner) setPanel(left, top, width, height, on)
    }

    /** How much the layer shows, from 0 (hidden: what is under it shows) to 1. */
    @JvmStatic
    @Synchronized
    fun alpha(view: PanelView, alpha: Float) {
        if (view === owner) setAlpha(alpha)
    }

    /** How many frames the layer has been given, all told (0 where there is no layer). */
    @JvmStatic
    fun frames(): Long = if (LOADED) frameCount() else 0L

    /**
     * The size of the picture the host's frames carry, as the last one said it: width in the
     * high half of the long, height in the low, 0 where none has come. Under hardware rendering
     * no frame reaches the panel's bitmap, so this is where its layout learns the panel's shape.
     */
    @JvmStatic
    fun frameSize(): Long = if (LOADED) frameSizeNative() else 0L

    /**
     * Called from the link's thread when the pictures' size is new (its first, or another);
     * the panel lays out again by it. The main thread's, where there is one to post to.
     */
    @JvmStatic
    @Suppress("unused")
    private fun onFrameSize() {
        val view = owner ?: return
        view.post { view.layoutByFrameSize() }
    }

    /** How many pictures a second the layer gets at most: what it asks the screen to refresh at. */
    @JvmStatic
    @Synchronized
    fun frameRate(view: PanelView, hz: Float) {
        if (view === owner) setFrameRate(hz)
    }

    /** Propagates selected performance profile (0 balanced, 1 weak/Moto, 2 full power) to native display thread. */
    @JvmStatic
    @Synchronized
    fun performanceMode(mode: Int) {
        if (LOADED) setPerformanceMode(mode)
    }

    @JvmStatic
    private external fun setSurface(surface: Surface?)

    @JvmStatic
    private external fun setFrameRate(hz: Float)

    @JvmStatic
    private external fun setAlpha(alpha: Float)

    @JvmStatic
    private external fun setPerformanceMode(mode: Int)

    @JvmStatic
    private external fun frameCount(): Long

    @JvmStatic
    private external fun frameSizeNative(): Long

    @JvmStatic
    private external fun setPanel(left: Int, top: Int, width: Int, height: Int, on: Boolean)
}
