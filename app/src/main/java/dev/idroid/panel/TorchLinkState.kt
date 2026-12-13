// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Hardware status and cleanup-ownership state machine for TorchLink.
 */
class TorchLinkState {
    private var hardwareKnown = false
    private var hasFlash = false
    private var maxStrength = 0
    private var available = false
    private var on = false
    private var strength = 0
    private var ownedOn = false
    private var plannedOn = false
    private var pendingOff = false
    private var pendingLocalOffs = 0
    private var ownershipEpoch = 0L
    private var settledEpoch = 0L

    fun configureHardware(hasFlash: Boolean, maxStrength: Int) {
        this.hardwareKnown = true
        this.hasFlash = hasFlash
        this.maxStrength = if (hasFlash) maxOf(1, maxStrength) else 0
        available = hasFlash
        on = false
        strength = 0
        ownedOn = false
        plannedOn = false
        pendingOff = false
        pendingLocalOffs = 0
        ownershipEpoch = 0
        settledEpoch = 0
    }

    fun isAvailable(): Boolean = available
    fun isOn(): Boolean = on
    fun strength(): Int = strength
    fun isOwnedOn(): Boolean = ownedOn

    fun onLocalOnSucceeded(targetStrength: Int): Long {
        available = true
        on = true
        strength = targetStrength
        plannedOn = true
        ownedOn = true
        pendingOff = false
        return ++ownershipEpoch
    }

    fun beginLocalOff(hasCallbackHandler: Boolean): Boolean {
        ownedOn = false
        pendingOff = false
        val expectOffCb = hasCallbackHandler && (plannedOn || (on && pendingLocalOffs == 0))
        if (expectOffCb) pendingLocalOffs++
        plannedOn = false
        ownershipEpoch++
        return expectOffCb
    }

    fun finishLocalOff() {
        on = false
        strength = 0
    }

    fun beginReleaseIfOwned(hasCallbackHandler: Boolean, hasHardware: Boolean): Int {
        val shouldTurnOff = ownedOn && hasHardware
        ownedOn = false
        pendingOff = false
        if (!shouldTurnOff) return RELEASE_NOOP
        val expectOffCb = hasCallbackHandler && (plannedOn || (on && pendingLocalOffs == 0))
        if (expectOffCb) pendingLocalOffs++
        plannedOn = false
        ownershipEpoch++
        return if (expectOffCb) RELEASE_OFF_EXPECT_CB else RELEASE_OFF_NO_CB
    }

    fun finishReleaseOff() {
        on = false
        strength = 0
    }

    fun failReleaseOff(rollbackOffCb: Boolean) {
        if (rollbackOffCb && pendingLocalOffs > 0) pendingLocalOffs--
    }

    fun failLocalOp(cameraUnavailable: Boolean, rollbackOffCb: Boolean) {
        if (cameraUnavailable) available = false
        on = false
        strength = 0
        ownedOn = false
        plannedOn = false
        pendingOff = false
        if (rollbackOffCb && pendingLocalOffs > 0) pendingLocalOffs--
        ownershipEpoch++
    }

    fun onTorchModeUnavailable() {
        available = false
        on = false
        strength = 0
        if (ownedOn) {
            if (settledEpoch == ownershipEpoch) {
                ownedOn = false
                plannedOn = false
            } else {
                pendingOff = true
            }
        } else {
            plannedOn = false
        }
    }

    fun onTorchModeChanged(enabled: Boolean, curStrength: Int): Boolean {
        if (!enabled && pendingLocalOffs > 0 && plannedOn && on) {
            pendingLocalOffs--
            available = true
            return false
        }
        available = true
        on = enabled
        strength = if (enabled) curStrength else 0
        if (!enabled) {
            if (pendingLocalOffs > 0) {
                pendingLocalOffs--
            } else if (ownedOn) {
                if (settledEpoch == ownershipEpoch) {
                    ownedOn = false
                    plannedOn = false
                } else {
                    pendingOff = true
                }
            } else {
                plannedOn = false
            }
        } else if (ownedOn) {
            pendingOff = false
        }
        return true
    }

    fun onTorchStrengthLevelChanged(newStrengthLevel: Int) {
        val clamped = newStrengthLevel.coerceIn(0, maxStrength)
        available = true
        strength = clamped
        on = clamped > 0
        if (ownedOn) {
            if (on) {
                pendingOff = false
            } else if (settledEpoch == ownershipEpoch) {
                ownedOn = false
                plannedOn = false
            } else {
                pendingOff = true
            }
        } else if (!on) {
            plannedOn = false
        }
    }

    fun onOwnershipBarrier(epoch: Long) {
        if (epoch > settledEpoch) settledEpoch = epoch
        if (epoch == ownershipEpoch && ownedOn && pendingOff) {
            ownedOn = false
            plannedOn = false
            pendingOff = false
        }
    }

    fun encodeStatus(): ByteArray {
        val b = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        var flags = 0
        if (hardwareKnown) flags = flags or FLAG_KNOWN
        if (hasFlash) flags = flags or FLAG_HAS_FLASH
        if (hasFlash && available) flags = flags or FLAG_AVAILABLE
        if (hasFlash && on) flags = flags or FLAG_ON
        val level = strengthToLevel(hasFlash && on, strength, maxStrength)
        b.putInt(STATUS_MAGIC)
        b.putInt(flags)
        b.putInt(if (hasFlash) maxStrength else 0)
        b.putFloat(level)
        return b.array()
    }

    companion object {
        const val STATUS_MAGIC = 0x53544449 // 'IDTS'
        const val FLAG_AVAILABLE = 1 shl 0
        const val FLAG_ON = 1 shl 1
        const val FLAG_HAS_FLASH = 1 shl 2
        const val FLAG_KNOWN = 1 shl 3

        const val RELEASE_NOOP = 0
        const val RELEASE_OFF_NO_CB = 1
        const val RELEASE_OFF_EXPECT_CB = 2

        @JvmStatic
        fun levelToStrength(level: Float, maxStrength: Int): Int {
            if (maxStrength <= 1) return 1
            val clamped = level.coerceIn(0.0f, 1.0f)
            return (clamped * maxStrength).roundToInt().coerceIn(1, maxStrength)
        }

        @JvmStatic
        fun strengthToLevel(on: Boolean, strength: Int, maxStrength: Int): Float {
            if (!on || maxStrength <= 0) return 0.0f
            if (maxStrength <= 1) return 1.0f
            val clamped = strength.coerceIn(1, maxStrength)
            return clamped.toFloat() / maxStrength.toFloat()
        }
    }
}
