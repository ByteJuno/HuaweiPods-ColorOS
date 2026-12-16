<div align="center">

<img src="docs/public/huaweipods-logo.png" width="120" height="120" alt="HuaweiPods Icon"/>

# HuaweiPods ColorOS

**An LSPosed module that brings Huawei earphones into ColorOS system UI**

[![Android 15+](https://img.shields.io/badge/Android-15%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](https://www.android.com/)
[![ColorOS](https://img.shields.io/badge/ROM-ColorOS-1BA784?style=flat-square)](https://www.coloros.com/)
[![LSPosed](https://img.shields.io/badge/Framework-LSPosed-6F42C1?style=flat-square)](https://github.com/LSPosed/LSPosed)
[![License](https://img.shields.io/github/license/ByteJuno/HuaweiPods-ColorOS?style=flat-square)](LICENSE)

[Releases](https://github.com/ByteJuno/HuaweiPods-ColorOS/releases) ·
[Documentation](https://huaweipods.npiter.de/) ·
[Support the project](docs/sponsor/index.md) ·
[Report an issue](https://github.com/ByteJuno/HuaweiPods-ColorOS/issues) ·
[Telegram updates](https://t.me/ByteJuno)

**[简体中文](README.md)** · **English**

</div>

HuaweiPods ColorOS brings Huawei earphone battery and controls to ColorOS Quick Device Connect, My Devices, Device Space, system Bluetooth settings and Fluid Cloud. It uses the independent application ID `io.github.artifical0.huaweipods.coloros`, so the original HuaweiPods LSPosed entry cannot replace it.

This fork targets ColorOS only and removes the Xiaomi / HyperOS integrations. HyperOS users should use upstream [HuaweiPods](https://github.com/Nshpiter/HuaweiPods).

## Current release: 1.9.4.2

- Adds **ColorOS 17 Control Center volume slider detail page integration** (PR #23 / #22): injects noise-control and spatial-audio tiles into the `com.android.systemui` expanded volume panel, fixes buttons disappearing on subsequent expansions and missing-method crashes on newer builds, and keeps state synchronized with the app detail page and Fluid Cloud.
- Fixes **HUAWEI FreeBuds 7i** four-level ANC byte mapping and transparency voice-enhancement toggle (#17), plus serialized Bluetooth-host spatial audio writes with readback verification and reconnect-once retry (#22).
- Fixes **L2HC 2.0** forcing back over manual codec selections (such as AAC) in Developer Options, and notes in L2HC settings that some models (e.g., FreeClip 2) disable onboard spatial audio under L2HC unless temporarily switched to AAC (#16).
- Fixes **Fluid Cloud** expanded ANC button cycling (PR #20 / #19) and **FreeClip 2 Blue** official CDN resource download verification (#21); updates in-app prompts and docs to recommend rebooting the phone after updates or SystemUI/L2HC changes.

Community-verified on ColorOS 17 with `HUAWEI FreeBuds 7i` (#17/#19/#22) and `HUAWEI FreeClip 2` (#16/#21). See the [1.9.4.2 release notes](.github/release-notes/1.9.4.2.md) for details and the [release notes directory](.github/release-notes/) for older versions.

## Features

- Shows earphone images and battery in ColorOS Quick Device Connect, My Devices, Device Space, home-screen widgets, Control Center tiles, and seedling cards.
- Publishes left / right / case battery to the ColorOS earphone battery channel for the status bar, Bluetooth settings and other system UI.
- Experimentally injects Huawei **L2HC 2.0** audio codec with bitrate/sample-rate settings, adaptive ABR anti-stutter control, and `L2HC` display in system Bluetooth & Developer Options.
- Provides quick ANC, spatial audio, low-latency or wear-detection controls in My Devices, the module popup, Fluid Cloud, and the Control Center volume slider detail page.
- Offers model-specific ANC, transparency, ANC level, gesture, sound preset and EQ settings.
- Identifies modern models and colors over Bluetooth and downloads images from Huawei's CDN, falling back to cached or bundled images.
- Includes low-battery reminders, manual model binding by Bluetooth address, in-app APK update installation, release changelog history, and a scope restart prompt.

## Supported models

One APK supports the 21 models below. The table lists integrated capabilities only; behavior may vary with earphone firmware and ColorOS component versions.

| Model | Status | Main capabilities |
| --- | --- | --- |
| HUAWEI FreeBuds 3 | Stable | Battery, ANC on/off, nine-position spatial ANC, double-tap |
| HUAWEI FreeBuds 4E | Extended | Battery, two ANC levels with readback, double-tap / press-and-hold, wear detection, 3 sound presets |
| HUAWEI FreeBuds 4 | Extended, not tested on ColorOS | Separate model and image identity with shared 4E-family controls |
| HUAWEI FreeBuds 5 | Extended | Battery, three ANC levels with readback, wear detection, 4 sound presets, high-quality audio, low latency |
| HUAWEI FreeBuds 5i | Extended | Battery, transparency / ANC readback, four ANC levels, double-tap, wear detection, 4 sound presets, high-quality audio, low latency |
| HUAWEI FreeBuds SE 4 ANC | Extended | Battery, transparency / ANC readback, three ANC levels, wind-noise reduction, 4 sound presets, 10-band EQ, low latency |
| HUAWEI FreeBuds 6i | Extended | Battery, transparency / ANC, four ANC levels, voice transparency, double / triple-tap, 4 sound presets, 10-band EQ, low latency |
| HUAWEI FreeBuds 6 | Extended, not tested on ColorOS | Battery, three ANC levels with readback, adaptive volume, drop alerts, wear detection, sound presets, low latency |
| HUAWEI FreeBuds Pro | First generation, Frost Silver hardware tested; four official color resources | Three battery levels, official colors (Frost Silver / Ceramic White / Carbon Black / Ink Rhyme White), ANC / awareness / off with readback, four ANC levels, voice enhancement, per-ear long press, shared noise cycle, wear detection and dual connection switch |
| HUAWEI FreeBuds Pro 3 | Extended | Battery, three-mode control with readback, four ANC levels, voice transparency, long-press / pinch / swipe, low latency |
| HUAWEI FreeBuds Pro 4 | Basic | Battery, ANC on/off |
| HUAWEI FreeBuds Pro 5 | Extended | Battery, three-mode readback, four ANC levels, transparency modes, gestures, wear detection, head and voice controls, spatial audio, 9 sound presets, 10-band EQ, high-quality audio, low latency, dual-device connection |
| HUAWEI FreeBuds 7 | Extended, not tested on ColorOS | Battery, three-mode readback and three ANC levels, spatial audio, gestures, wear detection, 8 sound presets, 10-band EQ, high-quality audio, low latency; protocol verified upstream on HyperOS ([notes](docs/FREEBUDS7_ADAPTATION.md), Chinese) |
| HUAWEI FreeBuds 7i | Extended | Battery, transparency / ANC readback, four ANC levels, gestures, wear detection, head control, spatial audio, 4 sound presets, 10-band EQ, high-quality audio, low latency, dual-device management |
| HUAWEI FreeClip | Extended | Three-part battery, double / triple-tap, wear detection, adaptive left/right earbuds, drop reminder, 4 sound presets, low latency |
| HUAWEI FreeClip 2 | Extended | Battery, double / triple-tap and swipe, spatial audio, low latency, nod / shake actions, noisy-environment volume boost |
| HUAWEI FreeClip 2 Collector Edition | Extended, not tested on ColorOS | Separate model and color image identity with shared FreeClip 2 controls |
| HUAWEI FreeArc | Extended | Three-part battery, double / triple-tap, press-and-hold and swipe, 5 sound presets, 10-band EQ |
| HUAWEI Eyewear (1st generation) | Basic | Left / right temple battery |
| HUAWEI Eyewear 2 | Basic | Left / right temple battery, double-tap / swipe, low latency |
| HUAWEI Eyewear 3 | Basic | Model identification, left / right temple battery, color images |

## Requirements

- OPPO / OnePlus / realme device running ColorOS 16 or 17
- Android 15+
- LSPosed API 101+ (starting with 1.9.4.1, automatic hot-reload is disabled due to the L2HC native hook; after installing, updating, or toggling L2HC, rebooting the phone is recommended for complete effect)
- A paired model from the table

## Quick start

1. Install the APK from [GitHub Releases](https://github.com/ByteJuno/HuaweiPods-ColorOS/releases) and follow the first-run guide to check LSPosed and scopes.
2. Enable the module in LSPosed and select scopes:
   - Required: `com.android.bluetooth`, `com.heytap.mydevices`, `com.heytap.accessory`
   - Optional: `com.oplus.wirelesssettings` (battery, `L2HC` label, and earphone-settings entry in system Bluetooth settings)
   - Optional: `com.android.settings` (three-part battery on device details and `L2HC` codec display/selection in Developer Options)
   - Optional: `com.android.systemui` (three-part battery on the Control Center Bluetooth tile, Fluid Cloud capsule, and Control Center volume slider detail page ANC / spatial audio controls)
   - Optional: `com.huawei.smartaudio` (FreeClip 2 / FreeBuds 7i spatial-audio and sound-preset sync when Huawei AI Life/Smart Audio is installed)
3. After installing, updating, or toggling L2HC, rebooting the phone is recommended for complete effect (or restart the scoped apps from HuaweiPods for quick iteration).
4. For Fluid Cloud, enable **ColorOS Fluid Cloud** in HuaweiPods settings and **Live alerts** in system notification settings.
5. Connect your earphones. If a renamed or legacy device is not identified, select its model once in HuaweiPods.

If Fluid Cloud appears only after opening the app, enable HuaweiPods ColorOS in system auto-launch settings and allow all background activity under App info → Battery management. Recheck these settings after reinstalling.

Versions from 1.8.1-coloros.2 use a fixed signing key and support in-place updates. Earlier versions require reinstalling. See [getting started](docs/guide/getting-started.md) for more details.

## Adding models

New models need captured communication between Huawei AI Life/Smart Audio (`com.huawei.smartaudio`) and the earphones. Remove device addresses, account data and other personal information before sharing captures. See the [Huawei earphone capture guide](docs/DEBUG_CAPTURE_GUIDE.md) (Chinese).

For a new ColorOS version, connect the phone and run `./tools/capture-coloros-environment.ps1` in Windows PowerShell to create a host environment package without logs, account data or Bluetooth addresses.

## Build

```bash
# Release build (LSPosed API 102, compatible with 101)
./gradlew :app:assembleRelease

# Debug build (LSPosed API 101, includes protocol capture UI)
./gradlew :app:assembleDebug
```

Both builds use the same application ID and cannot be installed side by side.

## Credits

- [HuaweiPods](https://github.com/Nshpiter/HuaweiPods) by Nshpiter (direct upstream)
- [CodecInjectorL2HC](https://github.com/LostMyMind/CodecInjectorL2HC) by LostMyMind (L2HC 2.0 codec injection reference)
- [CodecInjector](https://github.com/wxxsfxyzm/CodecInjector) by wxxsfxyzm (original codec injection framework)
- [OppoPods](https://github.com/1812z/OppoPods) by 1812z (base of HuaweiPods)
- [OppoPods](https://github.com/Leaf-lsgtky/OppoPods) by Leaf-lsgtky (original project)
- [HyperPods](https://github.com/Art-Chen/HyperPods) by Art_Chen (system earphone integration reference)
- [OpenFreebuds](https://github.com/melianmiko/OpenFreebuds) by melianmiko (Huawei earphone protocol reference)
- [HyperIsland](https://github.com/1812z/HyperIsland) by 1812z (About page, update and onboarding reference)
- [HyperLight](https://github.com/KiminonawaResa/HyperLight) by KiminonawaResa (material hierarchy and motion reference)
- [Miuix](https://github.com/compose-miuix-ui/miuix) by YuKongA (Compose UI components)

## License

[GPL-3.0](LICENSE)
