<p align="center">
  <img src="assets/idroid-logo.svg" alt="iDroid" width="96" height="96">
</p>

<h1 align="center">iDroid</h1>

<p align="center">
  Run unmodified iOS natively on Android, inside an ordinary app.<br>
  No flashing. No root. No CPU emulation.
</p>

<p align="center">
  <a href="https://idroid.run/">Website</a> ·
  <a href="KNOWN-ISSUES.md">Known Issues</a>
</p>

---

iDroid runs an unmodified iOS system on Android — up to the Home Screen and apps — natively
on your phone's arm64 CPU, inside an ordinary Android application, without root or flashing.
There is no CPU emulation and no hypervisor: `ikernel` stands in for Apple's XNU kernel.

> **Work in progress.** Expect rough edges and missing features. iDroid contains no Apple
> software: the app downloads the firmware directly from Apple's servers onto your device.

## Android App (Kotlin & Jetpack Compose)

The Android host application under `app/src/main/` is built with **Kotlin**, **Jetpack Compose (Material 3)**, and **Gradle (Kotlin DSL)**:

- **Setup & Firmware Pipeline (`SetupActivity`, `Setup`, `FirmwareDownload`, `DownloadService`, `FirmwareArchive`, `FirmwareInstall`)**: Checks processor/kernel/RAM/storage/GPU compatibility, guides through background/phantom-process setup, downloads or imports local IPSW firmware files, and extracts/prepares the root filesystem via `fwprep`.
- **Interactive Panel & Hardware Bridges (`MainActivity`, `PanelView`, `PanelLink`, `DisplayLink`, `AudioLink`, `HapticLink`, `CameraLink`, `BatteryLink`, `MotionSensors`, `TorchLink`, `VolumeLink`, `NetworkLink`)**: Renders guest display frames (with zero-copy `DisplayLink` when native libraries are bundled and bitmap fallback otherwise), forwards multi-touch/edge swipes, audio, haptics, camera, sensors, clipboard, and keyboard/controller input.
- **Device Personalization & Overlays (`PhoneDisplay`, `WatchCase`, `MacControls`, `WindowBrightness`, `PerformanceProfile`)**: Supports iPhone, Apple Watch (with interactive digital crown/side button case overlay), and Mac modes with keyboard/trackpad overlays and PiP support.
- **Guest Quick Actions & IPA Management (`GuestQuickActions`, `InstallActivity`, `Installer`, `InstallHistory`, `GuestShareActivity`, `ShareToGuestActivity`)**: Provides Control Center, App Switcher, AssistiveTouch, Wi-Fi/Location toggles, `.ipa` installation/history tracking, and bidirectional host-guest file sharing via `FileProvider`.
- **Settings & Diagnostics (`SettingsActivity`, `SettingsDialogs`, `BootDiagnostics`, `ExitReport`, `LogShare`, `UpdateCheck`)**: Material 3 Navigation Compose settings screens for performance profiles, guest files/storage, boot diagnostics, log sharing, and update checks.

### Building with Gradle

```sh
./gradlew :app:assembleDebug
```

Native guest/kernel subsystems (`kernel/`, `tools/fwprep/`, `gpu/`, `guest/`) are built separately with the repository's native build scripts (`scripts/build.sh`, `scripts/build-fwprep.sh`) and packaged under `jniLibs` when deploying full native runtime binaries.

## Requirements

The in-app setup guide checks your device automatically. See
[KNOWN-ISSUES.md](KNOWN-ISSUES.md) for current device and GPU compatibility.

| Requirement | Details |
| --- | --- |
| **Processor** | arm64 with LSE atomics |
| **Kernel** | Linux 5.13 or later (5.10 on some devices) |
| **Memory** | 8 GB RAM |
| **Free storage** | 50 GB free (less when using a local IPSW file) |
| **GPU** | Optional — Vulkan hardware rendering on supported GPUs (Qualcomm Adreno); falls back to CPU rendering otherwise |
| **Firmware** | iOS 27.2.1 for iPhone 14, downloaded from Apple's servers during setup (Apple's software, under Apple's license; complying with that license is up to you) |

## Documentation

| Document | Contents |
| --- | --- |
| [docs/building.md](docs/building.md) | Building native components from source and host-side firmware setup |
| [docs/development.md](docs/development.md) | Running tests, `ikernel` options, remote panel/audio tools, and debugging |
| [docs/architecture.md](docs/architecture.md) | System internals, host links, and repository layout |
| [gpu/README.md](gpu/README.md) | Hardware rendering, GPU build, tests, and frame-rate benchmarks |
| [docs/gpu/README.md](docs/gpu/README.md) | GPU engineering notes and driver workarounds |
| [KNOWN-ISSUES.md](KNOWN-ISSUES.md) | Known issues, device requirements, and GPU support status |
| [CONTRIBUTING.md](CONTRIBUTING.md) | Licensing rules, DCO sign-off, and clean-room policy |

## Legal

iDroid is an independent project, not affiliated with or endorsed by Apple or Google.
iOS and iPhone are trademarks of Apple Inc.; Android is a trademark of Google LLC.

This repository contains no firmware and no code of Apple's. `kernel/gen/` holds names of
system calls and MIG routines taken from the tables in Apple's open-source XNU;
`gpu/bundle/compat/` declares a few calls and records as those sources give them, and names
one class of the firmware's IOGPU framework, for the link.

The Android robot in the app's icon and boot picture is reproduced or modified from work
created and shared by Google and used according to terms described in the
[Creative Commons 3.0 Attribution License](https://creativecommons.org/licenses/by/3.0/).
The apple is the project's own drawing.

## License

Copyright (C) 2026 the iDroid authors (each commit's author, in the git history).

iDroid is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3
of the License, or (at your option) any later version ([LICENSE](LICENSE)). It is
distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the
implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. Each source file
names its license on its first line (`SPDX-License-Identifier`).

As section 7(e) of the GPL allows, the license grants no rights under trademark law to the
name "iDroid" or to the project's picture: a changed version takes a name and an icon of its
own ([TRADEMARKS.md](TRADEMARKS.md)).

Other people's work in the repository and in the app stays under its own license:

- `gpu/patches/` holds changes to `reims-vgpu` and `metal2vulkan`, which are their authors'
  under the GNU GPL (version 2 or later) or LGPL (version 3 or later); the patches, and
  `gpu/bundle/compat/` that the bundle's build uses, carry those licenses
  (`GPL-2.0-or-later OR LGPL-3.0-or-later`).
- `tools/fwprep/aea/` is blacktop's, under the MIT license
  ([its LICENSE](tools/fwprep/aea/LICENSE)).

Contributions are under the license of the files they change, signed off under the
Developer Certificate of Origin: [CONTRIBUTING.md](CONTRIBUTING.md).
