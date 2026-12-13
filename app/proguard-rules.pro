# SPDX-License-Identifier: GPL-3.0-or-later

# Keep DisplayLink methods and JNI callback invoked from libidroidpanel.so
-keepclasseswithmembers class dev.idroid.panel.DisplayLink {
    native <methods>;
    private static void onFrameSize();
}

# Keep optional OEM haptics classes accessed via reflection
-dontwarn com.oplus.**
-dontwarn android.os.DynamicEffect
-dontwarn android.os.HapticPlayer
-keep class dev.idroid.panel.RichTapHaptics { *; }
-keep class dev.idroid.panel.LinearMotorHaptics { *; }
