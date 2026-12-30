<div align="center">

<img src="docs/public/huaweipods-logo.png" width="120" height="120" alt="HuaweiPods OriginOS Icon"/>

# HuaweiPods OriginOS

**LSPosed module bringing Huawei earphones, L2HC 2.0, and HVS 1.5 Spatial Audio natively into OriginOS 7 (vivo / Android 17 MTK)**

[![Android 17](https://img.shields.io/badge/Android-17%20(OriginOS%207)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://www.android.com/)
[![OriginOS 7](https://img.shields.io/badge/ROM-OriginOS%207%20(vivo%20MTK)-415FFF?style=flat-square)](https://www.vivo.com.cn/)
[![LSPosed](https://img.shields.io/badge/Framework-LSPosed%20API%20102-6F42C1?style=flat-square)](https://github.com/LSPosed/LSPosed)
[![License](https://img.shields.io/github/license/Aca233/HuaweiPods-OriginOS?style=flat-square)](LICENSE)

[Releases](https://github.com/Aca233/HuaweiPods-OriginOS/releases) ·
[Issues](https://github.com/Aca233/HuaweiPods-OriginOS/issues) ·
[Developer (Aca233)](https://github.com/Aca233)

**[简体中文](README.md)** · **English**

</div>

**HuaweiPods OriginOS** (by **Aca233**) adapts [ByteJuno/HuaweiPods-ColorOS](https://github.com/ByteJuno/HuaweiPods-ColorOS) and [Nshpiter/HuaweiPods](https://github.com/Nshpiter/HuaweiPods) for **vivo OriginOS 7 / Android 17 (MediaTek MTK)**, live-verified end-to-end on **vivo X300 (`V2509A` / `PD2509`, `mt6993`) + HUAWEI FreeClip 2**.

> [!NOTE]
> This is an all-in-one OriginOS 7 build with bundled **L2HC 2.0** codec injection and **HVS 1.5** spatial audio. **Do not enable the standalone `CodecInjectorL2HC` module at the same time.**

## Highlights (`v1.9.5-originos-aca233`)

- **OriginOS 7 Atomic Island (SuperX)**: Native connection banner and persistent live capsule with 3-segment battery and quick controls.
- **Native 3-Segment Battery**: Publishes L / R / Case battery metadata (keys `10/11/12/19`) via `VivoBatteryHelper` to status bar, Bluetooth settings, and `com.vivo.devicepower` widgets.
- **Control Center Expanded Volume Panel**: Hooks `com.vivo.systemuiplugin` (`NoiseReductionTile` & `SpatialVoiceTile`) directly inside `com.android.systemui` via `OriginOsSystemUiPluginHostHook`.
- **Bluetooth Settings Integration**: Displays 3-segment battery, L2HC codec quality options, and quick earbud detail entry in `com.android.settings`.
- **Reboot-Free `L2HC 2.0 ↔ Original AAC` Switching**: Seamlessly toggle between **L2HC 2.0** (MTK slot `5`, 48/96 kHz, 24-bit, SW routing + adaptive bitrate) and **hardware-offload AAC** in-app or in Developer Options without reboot or bounce-back.
- **Bundled HVS 1.5 Spatial Audio & Head Tracking**: Auto-extracts 28 `assets/hvs/*` assets with `hvs_hid_hook`, target-isolated `L2hcHidGuard`, fixed/head-tracking modes, and clean state sync across codec switches and reconnects.
- **Huawei Smart Audio (`com.huawei.smartaudio` v2.0.8.343) Coexistence**: Passive battery/state relay, bounded official SPP lease negotiation without deadlocks, and non-MBB RFCOMM service exclusion.
- **WearGate Protection**: Bluetooth wear-detection routing protection tuned for OriginOS 7.

## Required LSPosed Scopes (4 Scopes)

1. `com.android.bluetooth` — Bluetooth protocol, 3-segment battery metadata, L2HC 2.0, HVS 1.5, WearGate
2. `com.android.systemui` — Atomic Island capsule & Control Center expanded volume tiles (`OriginOsSystemUiPluginHostHook` hosts `com.vivo.systemuiplugin`)
3. `com.android.settings` — Bluetooth Settings 3-segment battery, device entry, Developer Options L2HC codec/quality selector
4. `com.huawei.smartaudio` — Optional coexistence hook for Huawei Smart Audio v2.0.8.343 (passive battery relay & SPP lease)

Reboot after enabling or updating the module so Bluetooth native hooks and SystemUI plugin host hooks load cleanly.

## Build

Requires **JDK 21**, Android SDK, NDK `27.2.12479018`, and CMake `3.22.1`:

```bash
./gradlew :app:testDebugUnitTest :app:assembleRelease --no-daemon
```

## Upstream Credits (GPL-3.0)

- [HuaweiPods-ColorOS](https://github.com/ByteJuno/HuaweiPods-ColorOS) by ByteJuno
- [HuaweiPods](https://github.com/Nshpiter/HuaweiPods) by Nshpiter
- [CodecInjectorL2HC](https://github.com/LostMyMind/CodecInjectorL2HC) by LostMyMind
- [CodecInjector](https://github.com/wxxsfxyzm/CodecInjector) by wxxsfxyzm
- [OppoPods](https://github.com/1812z/OppoPods) by 1812z & [OppoPods](https://github.com/Leaf-lsgtky/OppoPods) by Leaf-lsgtky
- [HyperPods](https://github.com/Art-Chen/HyperPods) by Art_Chen
- [OpenFreebuds](https://github.com/melianmiko/OpenFreebuds) by melianmiko
- [HyperIsland](https://github.com/1812z/HyperIsland) by 1812z
- [HyperLight](https://github.com/KiminonawaResa/HyperLight) by KiminonawaResa
- [Miuix](https://github.com/compose-miuix-ui/miuix) by YuKongA

## License

Licensed under [GPL-3.0](LICENSE).
