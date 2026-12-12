// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

public class PerformanceProfileTest {
    public static void main(String[] args) {
        if (!PerformanceProfile.isMotorolaBuild("motorola", "motorola", "moto g96 5G"))
            throw new AssertionError("Moto G96 should be recognized as Motorola");
        if (!PerformanceProfile.isMotorolaBuild("OEM", "Brand", "moto g54"))
            throw new AssertionError("Moto model prefix should be recognized");
        if (PerformanceProfile.isMotorolaBuild("Google", "google", "Pixel 9"))
            throw new AssertionError("Pixel should not match Motorola");

        long gb6 = 6L * 1024L * 1024L * 1024L;
        long gb8 = 8L * 1024L * 1024L * 1024L;
        long gb12 = 12L * 1024L * 1024L * 1024L;

        if (PerformanceProfile.defaultModeFor(gb12, "motorola", "motorola", "moto g96 5G")
                != PerformanceProfile.Mode.WEAK_OPTIMIZED)
            throw new AssertionError("Motorola must default to WEAK_OPTIMIZED");
        if (PerformanceProfile.defaultModeFor(gb8, "Google", "google", "Pixel 8")
                != PerformanceProfile.Mode.WEAK_OPTIMIZED)
            throw new AssertionError("<=8 GiB must default to WEAK_OPTIMIZED");
        if (PerformanceProfile.defaultModeFor(gb12, "Google", "google", "Pixel 9 Pro")
                != PerformanceProfile.Mode.BALANCED)
            throw new AssertionError("12 GiB non-Motorola should default to BALANCED");

        if (PerformanceProfile.surfaceRamFor(gb6, PerformanceProfile.Mode.WEAK_OPTIMIZED) != 384)
            throw new AssertionError("6 GiB weak surface RAM");
        if (PerformanceProfile.surfaceRamFor(gb8, PerformanceProfile.Mode.WEAK_OPTIMIZED) != 512)
            throw new AssertionError("8 GiB weak surface RAM");
        if (PerformanceProfile.surfaceRamFor(gb12, PerformanceProfile.Mode.FULL_POWER) != 1024)
            throw new AssertionError("12 GiB full power surface RAM");

        if (PerformanceProfile.bootRefreshFor(gb6, PerformanceProfile.Mode.WEAK_OPTIMIZED, 144f) != 60)
            throw new AssertionError("6 GiB weak mode caps at 60 Hz");
        if (PerformanceProfile.bootRefreshFor(gb8, PerformanceProfile.Mode.WEAK_OPTIMIZED, 144f) != 90)
            throw new AssertionError("8 GiB Moto G96 weak mode caps at 90 Hz");
        if (PerformanceProfile.bootRefreshFor(gb8, PerformanceProfile.Mode.FULL_POWER, 144f) != 144)
            throw new AssertionError("Full power unlocks max refresh rate");
        if (PerformanceProfile.bootRefreshFor(gb8, PerformanceProfile.Mode.BALANCED, 0f) != 0)
            throw new AssertionError("Invalid display Hz keeps fallback 0");

        System.out.println("PerformanceProfile OK");
    }
}
