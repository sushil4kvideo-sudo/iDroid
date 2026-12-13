// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.hardware.display.DisplayManager
import android.text.SpannableStringBuilder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Each device has its own firmware (tools/fwprep/install.go lists the same members).
 * The iPhone uses files/ itself. Apple Watch, iPad and Mac use files/watch/, files/pad/
 * and files/mac/ respectively. The guide's welcome step or Settings selects one device at
 * a time and records its model in files/device, absent for the phone.
 */
enum class Device(
    @JvmField val model: String,
    @JvmField val deviceName: String,
    @JvmField val kind: String,
    @JvmField val system: String,
    @JvmField val version: String,
    @JvmField val build: String,
    private val subdirectory: String?,
    @JvmField val ipswUrl: String,
    @JvmField val ipswSize: Long,
    @JvmField val members: Array<String>,
    @JvmField val sizes: LongArray,
    @JvmField val installWeights: LongArray,
    @JvmField val storageNeeded: Long,
    @JvmField val aspect: Float,
    @JvmField val panelWidth: Int
) {
    PHONE(
        "iPhone14,7", "iPhone 14", "iPhone", "iOS", "27.2.1", "24B156", null,
        "https://updates.cdn-apple.com/2026FallFCS/c88fcdd7-5c0b-4f57-81f3-42fc081327fc/" +
            "iPhone14,7_27.2.1_24B156_Restore.ipsw",
        11435790353L,
        arrayOf("Firmware/all_flash/DeviceTree.d27ap.im4p", "141-09773-235.dmg.aea", "141-10327-223.dmg.aea"),
        longArrayOf(51588L, 2415919104L, 8388608000L),
        longArrayOf(14_487_942_246L, 7_641_786_443L, 1_500_000_000L, 10_000_000L, 300_000_000L),
        50_000_000_000L, 1170f / 2532f, 1170
    ),
    /** Apple Watch Series 9, 41 mm. Its firmware has no OS cryptex: the shared cache is on the System volume. */
    WATCH(
        "Watch7,1", "Apple Watch Series 9", "Apple Watch", "watchOS", "27.2", "24S118", "watch",
        "https://updates.cdn-apple.com/2026FallFCS/fullrestores/142-48899/8300757E-0764-4393-ACB8-F3B486BF7D19/" +
            "Watch7,1_27.2_24S118_Restore.ipsw",
        5578255034L,
        arrayOf("Firmware/all_flash/DeviceTree.n207sap.im4p", "141-08453-168.dmg.aea"),
        longArrayOf(39628L, 5033164800L),
        longArrayOf(11_201_016_522L, 0L, 1_200_000_000L, 10_000_000L, 300_000_000L),
        24_000_000_000L, 352f / 430f, 352
    ),
    /**
     * iPad mini (6th generation), Wi-Fi: the phone's chip (A15) and the phone's build of the
     * system, as iPadOS. Its firmware is laid out as the phone's is, OS cryptex and all.
     */
    PAD(
        "iPad14,1", "iPad mini (6th generation)", "iPad", "iPadOS", "27.2.1", "24B156", "pad",
        "https://updates.cdn-apple.com/2026FallFCS/3817acb0-03ca-45b0-9e74-e37622c5d7a6/" +
            "iPad_Fall_2021_27.2.1_24B156_Restore.ipsw",
        11076975641L,
        arrayOf("Firmware/all_flash/DeviceTree.j310ap.im4p", "141-09336-234.dmg.aea", "141-10472-224.dmg.aea"),
        longArrayOf(40094L, 2415919104L, 8053063680L),
        longArrayOf(14_487_942_246L, 7_641_786_443L, 1_500_000_000L, 10_000_000L, 300_000_000L),
        50_000_000_000L, 1488f / 2266f, 1488
    ),
    /** MacBook Air (M1, J313AP). Universal macOS 27.2.1 (26B131) IPSW with OS cryptex. */
    MAC(
        "MacBookAir10,1", "MacBook Air", "Mac", "macOS", "27.2.1", "26B131", "mac",
        "https://updates.cdn-apple.com/2026FallFCS/c202a724-db7e-4d56-917b-110aa0226507/" +
            "UniversalMac_27.2.1_26B131_Restore.ipsw",
        25595954706L,
        arrayOf("Firmware/all_flash/DeviceTree.j313ap.im4p", "141-12293-176.dmg.aea", "141-12228-174.dmg.aea"),
        longArrayOf(43125L, 2415919104L, 11274289152L),
        longArrayOf(18_000_000_000L, 7_641_786_443L, 2_000_000_000L, 10_000_000L, 300_000_000L),
        65_000_000_000L, 16f / 9f, 1920
    );

    /** What is downloaded, in all. */
    fun downloadTotal(): Long = sizes.sum()

    /**
     * Whether the device's system is iOS, a phone's or an iPad's: with SpringBoard, the apps
     * of the App Store's kind, and room for iDroid's own daemons, which are built for it.
     */
    fun ios(): Boolean = this == PHONE || this == PAD

    /** The device tree's file name (the download keeps the base name). */
    fun deviceTree(): String = members[0].substring(members[0].lastIndexOf('/') + 1)

    /** Where this device's root, firmware and logs are. */
    fun home(c: Context): File {
        if (subdirectory == null) return c.filesDir
        val d = File(c.filesDir, subdirectory)
        d.mkdirs()
        return d
    }

    /** Whether this device's firmware is installed (Kernel.hasFirmware, for any device; makes no directory). */
    fun installed(c: Context): Boolean {
        val home = if (subdirectory == null) c.filesDir else File(c.filesDir, subdirectory)
        return File(home, "root/sbin/launchd").exists()
    }

    /**
     * The guide's words are about iOS on an iPhone; for another device they name its system
     * and it instead (styles kept).
     */
    fun words(text: CharSequence?): CharSequence? {
        if (this == PHONE || text == null) return text
        val b = SpannableStringBuilder(text)
        val swaps = arrayOf(
            arrayOf(PHONE.deviceName, deviceName),
            arrayOf(PHONE.kind, kind),
            arrayOf(PHONE.system, system)
        )
        for (swap in swaps) {
            var at = 0
            while (true) {
                at = b.toString().indexOf(swap[0], at)
                if (at < 0) break
                b.replace(at, at + swap[0].length, swap[1])
                at += swap[1].length
            }
        }
        return b
    }

    fun wordsString(text: String): String = words(text)?.toString() ?: text

    companion object {
        @Volatile
        private var currentDevice: Device? = null

        private fun choice(c: Context): File = File(c.filesDir, "device")

        /**
         * The devices in the order the guide and Settings list them: the phone, then the others
         * from the nearest to it to the furthest.
         */
        @JvmStatic
        fun listed(): Array<Device> = arrayOf(PHONE, PAD, MAC, WATCH)

        /** Landscape display geometry (w, h, ppi) for macOS matching this Android screen's aspect ratio. */
        @JvmStatic
        @Suppress("DEPRECATION")
        fun macPanelGeometry(c: Context): IntArray {
            var dm = DisplayMetrics()
            val dman = c.getSystemService(DisplayManager::class.java)
            val disp = dman?.getDisplay(Display.DEFAULT_DISPLAY)
            if (disp != null) disp.getRealMetrics(dm) else dm = c.resources.displayMetrics
            var w = max(dm.widthPixels, dm.heightPixels)
            var h = min(dm.widthPixels, dm.heightPixels)
            if (w < 1280 || h < 720) {
                w = 1920
                h = 1080
            }
            if (w > 2560) {
                h = (h * (2560f / w)).roundToInt()
                w = 2560
            }
            w = w and 1.inv()
            h = h and 1.inv()
            val ppi = if (dm.densityDpi in 120..1000) dm.densityDpi else 416
            return intArrayOf(w, h, ppi)
        }

        /** The device the app is now. */
        @JvmStatic
        fun current(c: Context): Device {
            currentDevice?.let { return it }
            var d = PHONE
            try {
                val name = String(Files.readAllBytes(choice(c).toPath()), StandardCharsets.UTF_8).trim()
                for (x in entries) {
                    if (x.model == name) d = x
                }
            } catch (_: IOException) {
                // no choice made: the phone
            }
            currentDevice = d
            return d
        }

        /** Makes the app this device from now on; through Kernel.switchTo, which ends the one that runs. */
        @JvmStatic
        fun select(c: Context, d: Device) {
            try {
                if (d == PHONE) Files.deleteIfExists(choice(c).toPath())
                else Files.write(choice(c).toPath(), d.model.toByteArray(StandardCharsets.UTF_8))
            } catch (e: IOException) {
                Log.w("iDroid", "cannot keep the choice of device", e)
                return
            }
            currentDevice = d
        }
    }
}
