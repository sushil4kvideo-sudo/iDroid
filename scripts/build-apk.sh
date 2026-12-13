#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the Android app (app/) with Gradle (Kotlin + Jetpack Compose) into
# build/apk/aligned.apk and build/apk/idroid.apk, staging ikernel (build/android/ikernel)
# and all built native/guest components into build/apk/stage/{jniLibs,assets}.
set -e
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/dev/env/android-sdk}}"
BT="$SDK/build-tools/$(ls "$SDK/build-tools" | sort -V | tail -1)"
O=build/apk
STAGE="$O/stage"

# The version, from git: the name is the last tag's ("v0.3" makes 0.3), with what came after
# it as git describe says it ("0.3-2-gabc1234", "-dirty" with uncommitted changes); the code
# is the number of commits, which only grows. Without git (a source archive) VERSION_NAME and
# VERSION_CODE give them.
if [ -z "$VERSION_NAME" ]; then
  VERSION_NAME="$(git describe --tags --match 'v[0-9]*' --dirty 2>/dev/null | sed 's/^v//')"
  [ -n "$VERSION_NAME" ] || { VERSION_NAME=0.3; echo "build-apk.sh: no git tag: version $VERSION_NAME"; }
fi
if [ -z "$VERSION_CODE" ]; then
  SHALLOW="$(git rev-parse --is-shallow-repository 2>/dev/null || echo false)"
  VERSION_CODE="$(git rev-list --count HEAD 2>/dev/null || true)"
  if [ -z "$VERSION_CODE" ] || { [ "$SHALLOW" = true ] && [ "${VERSION_CODE:-0}" -le 1 ]; }; then
    if [ -n "$GITHUB_RUN_NUMBER" ]; then
      VERSION_CODE=$((10000 + GITHUB_RUN_NUMBER))
    else
      VERSION_CODE="$(( ($(date -u +%s) - 1700000000) / 60 ))"
    fi
    echo "build-apk.sh: no full git history: version code $VERSION_CODE"
  fi
fi

rm -rf "$O"
mkdir -p "$STAGE/jniLibs/arm64-v8a" "$STAGE/assets"

if [ ! -f build/android/ikernel ]; then
  echo "build-apk.sh: no build/android/ikernel (run scripts/build.sh first)" >&2
  exit 1
fi
cp build/android/ikernel "$STAGE/jniLibs/arm64-v8a/libikernel.so"

# The display link's two native pieces: the app's library and the relay a host of another user
# runs as the app's (tools/display-relay.c), a program named as a library so that it is unpacked.
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
CC="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin/aarch64-linux-android29-clang"
"$CC" -O2 -Wall -Wextra -shared -fPIC -Ikernel -o "$STAGE/jniLibs/arm64-v8a/libidroidpanel.so" \
  app/src/main/jni/display.c -landroid -lnativewindow -llog -ldl
"$CC" -O2 -Wall -Wextra -fPIE -pie -o "$STAGE/jniLibs/arm64-v8a/libidroidrelay.so" tools/display-relay.c

# Hardware rendering, where it is built (scripts/build-gpu.sh; gpu/README.md): the GPU's
# host, its library and the library's compile helper, programs named as libraries like
# ikernel, without their debug information; and iOS's side, the Metal bundle, as assets
# the app puts into the root (app/src/main/java/dev/idroid/panel/Gpu.kt).
if [ -f build/gpu/host/bin/gpu-host ] && { [ -d build/gpu/bundle/reims-graphics.bundle ] || [ -d build/gpu/bundle-mac/reims-graphics.bundle ]; }; then
  STRIP="$(dirname "$CC")/llvm-strip"
  "$STRIP" -o "$STAGE/jniLibs/arm64-v8a/libgpuhost.so" build/gpu/host/bin/gpu-host
  "$STRIP" -o "$STAGE/jniLibs/arm64-v8a/libreims_vgpu.so" build/gpu/host/lib/libreims_vgpu.so
  "$STRIP" -o "$STAGE/jniLibs/arm64-v8a/libreims_vgpu_compile.so" build/gpu/host/bin/reims-vgpu-compile
  if [ -d build/gpu/bundle/reims-graphics.bundle ]; then
    mkdir -p "$STAGE/assets/gpu"
    cp -R build/gpu/bundle/reims-graphics.bundle "$STAGE/assets/gpu/"
  fi
  if [ -d build/gpu/bundle-watch/reims-graphics.bundle ]; then
    mkdir -p "$STAGE/assets/gpu-watch"
    cp -R build/gpu/bundle-watch/reims-graphics.bundle "$STAGE/assets/gpu-watch/"
  fi
  if [ -d build/gpu/bundle-mac/reims-graphics.bundle ]; then
    mkdir -p "$STAGE/assets/gpu-mac"
    cp -R build/gpu/bundle-mac/reims-graphics.bundle "$STAGE/assets/gpu-mac/"
  fi
  if [ -f build/gpu/driver/libvulkan_freedreno.so ]; then
    cp build/gpu/driver/*.so "$STAGE/jniLibs/arm64-v8a/"
  else
    echo "build-apk.sh: no build/gpu/driver: no Turnip where the device's driver is below the floor"
  fi
else
  echo "build-apk.sh: no build/gpu: the app will draw on the CPU"
fi

# The firmware's preparation on the device (tools/fwprep, Go with cgo for LZFSE): what the
# app's first-run guide runs after the download (FirmwareInstall.kt).
if command -v go >/dev/null; then
  scripts/build-fwprep.sh android
  cp build/android/fwprep "$STAGE/jniLibs/arm64-v8a/libfwprep.so"
  MODS="$(go env GOMODCACHE)"
  {
    echo "== Go $(go env GOVERSION)"; cat "$(go env GOROOT)/LICENSE"; echo
    go version -m build/android/fwprep | awk '$1 == "dep" { print $2, $3 }' | while read -r mod ver; do
      dir="$MODS/$(echo "$mod" | sed 's/[A-Z]/!&/g' | tr 'A-Z' 'a-z')@$ver"
      lic="$(ls "$dir"/LICENSE* "$dir"/LICENCE* "$dir"/COPYING* "$dir"/UNLICENSE* 2>/dev/null | head -1)"
      echo "== $mod $ver"
      if [ -n "$lic" ]; then cat "$lic"; else echo "(no license file: https://pkg.go.dev/$mod@$ver)"; fi
      echo
    done
  } > "$STAGE/assets/NOTICES.txt"
else
  echo "build-apk.sh: no Go: the app cannot prepare a downloaded firmware"
fi

# The licenses of Turnip and libadrenotools, where the package carries them (above).
if [ -f "$STAGE/jniLibs/arm64-v8a/libvulkan_freedreno.so" ]; then
  cat build/gpu/driver/LICENSES.txt >> "$STAGE/assets/NOTICES.txt"
fi

if [ -f build/camera/ISP.mediacapture ]; then
  mkdir -p "$STAGE/assets/camera"
  cp build/camera/ISP.mediacapture "$STAGE/assets/camera/"
else
  echo "build-apk.sh: no build/camera/ISP.mediacapture: guest camera unavailable"
fi

# The speaker's driver (scripts/build-audio.sh), which the app puts into the root at every boot
# (GuestFiles.kt).
if [ -f build/guest-audio/iDroidAudio.driver/iDroidAudio ]; then
  mkdir -p "$STAGE/assets/audio"
  cp -R build/guest-audio/iDroidAudio.driver "$STAGE/assets/audio/"
else
  echo "build-apk.sh: no build/guest-audio: iOS will have no sound device"
fi

# GuestFiles installs the bundled daemons in /usr/libexec and registers their jobs.
mkdir -p "$STAGE/assets/daemons"
for daemon in build/guest-installer/idroid-installd build/guest-dns/idroid-dns; do
  if [ -f "$daemon" ]; then
    cp "$daemon" "$STAGE/assets/daemons/"
  else
    echo "build-apk.sh: no $daemon"
  fi
done
if [ -d build/guest-installer/clip ]; then
  mkdir -p "$STAGE/assets/clip"
  cp -R build/guest-installer/clip/Payload "$STAGE/assets/clip/"
fi

# Ensure Gradle finds debug.keystore on clean CI checkouts.
if [ ! -s debug.keystore ] && [ -s debug.keystore.base64 ]; then
  base64 -d debug.keystore.base64 > debug.keystore 2>/dev/null || base64 -D debug.keystore.base64 > debug.keystore 2>/dev/null || base64 --decode debug.keystore.base64 > debug.keystore
fi
if [ ! -s debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug" >/dev/null 2>&1
fi

BUILD_TYPE="${IDROID_BUILD_TYPE:-release}"
STAGE_ABS="$(cd "$STAGE" && pwd)"
if [ "$BUILD_TYPE" = "debug" ]; then
  GRADLE_TASK=":app:assembleDebug"
  GRADLE_APK="app/build/outputs/apk/debug/app-debug.apk"
else
  GRADLE_TASK=":app:assembleRelease"
  GRADLE_APK="app/build/outputs/apk/release/app-release.apk"
fi

sh ./gradlew "$GRADLE_TASK" --no-daemon \
  "-PIDROID_VERSION_CODE=$VERSION_CODE" \
  "-PIDROID_VERSION_NAME=$VERSION_NAME" \
  "-PIDROID_STAGE_DIR=$STAGE_ABS"

cp "$GRADLE_APK" "$O/raw.apk"
zip -q -d "$O/raw.apk" 'META-INF/*.SF' 'META-INF/*.RSA' 'META-INF/*.DSA' 'META-INF/*.EC' 2>/dev/null || true
"$BT/zipalign" -p -f 4 "$O/raw.apk" "$O/aligned.apk"

# One signing key for every build, so a new build installs over the last one.
KS_PASS="${IDROID_KEYSTORE_PASS:-android}"
KEY_PASS="${IDROID_KEY_PASS:-$KS_PASS}"
if [ -n "${IDROID_KEYSTORE:-}" ] && [ -f "$IDROID_KEYSTORE" ]; then
  KS="$IDROID_KEYSTORE"
elif [ -n "${IDROID_KEYSTORE_B64:-}" ]; then
  KS="$O/ci.keystore"
  printf '%s' "$IDROID_KEYSTORE_B64" | { base64 -d 2>/dev/null || base64 -D 2>/dev/null || base64 --decode; } > "$KS"
elif [ -f build/debug.keystore ]; then
  KS=build/debug.keystore
elif [ -n "${HOME:-}" ] && [ -f "$HOME/.android/idroid-debug.keystore" ]; then
  KS="$HOME/.android/idroid-debug.keystore"
else
  if [ -n "${HOME:-}" ] && mkdir -p "$HOME/.android" 2>/dev/null && [ -w "$HOME/.android" ] && [ -z "${CI:-}" ]; then
    KS="$HOME/.android/idroid-debug.keystore"
  else
    KS=build/debug.keystore
  fi
  keytool -genkeypair -keystore "$KS" -storepass "$KS_PASS" -keypass "$KEY_PASS" -alias "${IDROID_KEYSTORE_ALIAS:-debug}" -keyalg RSA \
    -keysize 2048 -validity 10000 -dname "CN=iDroid debug" >/dev/null 2>&1
fi
SIGN_ARGS=""
[ -n "${IDROID_KEYSTORE_ALIAS:-}" ] && SIGN_ARGS="--ks-key-alias $IDROID_KEYSTORE_ALIAS"
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" $SIGN_ARGS --out "$O/idroid.apk" "$O/aligned.apk"
ls -l "$O/idroid.apk"
echo "build-apk.sh: version $VERSION_NAME ($VERSION_CODE)"
