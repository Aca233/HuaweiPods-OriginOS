<div align="center">

<img src="docs/public/huaweipods-logo.png" width="120" height="120" alt="HuaweiPods OriginOS Icon"/>

# HuaweiPods OriginOS

**让华为耳机原生接入 OriginOS 7 系统界面与 L2HC 2.0 / HVS 1.5 高清空间音频的 LSPosed 模块**

[![Android 17](https://img.shields.io/badge/Android-17%20(OriginOS%207)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://www.android.com/)
[![OriginOS 7](https://img.shields.io/badge/ROM-OriginOS%207%20(vivo%20MTK)-415FFF?style=flat-square)](https://www.vivo.com.cn/)
[![LSPosed](https://img.shields.io/badge/Framework-LSPosed%20API%20102-6F42C1?style=flat-square)](https://github.com/LSPosed/LSPosed)
[![License](https://img.shields.io/github/license/Aca233/HuaweiPods-OriginOS?style=flat-square)](LICENSE)

[下载安装](https://github.com/Aca233/HuaweiPods-OriginOS/releases) ·
[问题反馈](https://github.com/Aca233/HuaweiPods-OriginOS/issues) ·
[开发者主页 (Aca233)](https://github.com/Aca233)

**简体中文** · **[English](README_EN.md)**

</div>

**HuaweiPods OriginOS**（by **Aca233**）是基于 [ByteJuno/HuaweiPods-ColorOS](https://github.com/ByteJuno/HuaweiPods-ColorOS) 与 [Nshpiter/HuaweiPods](https://github.com/Nshpiter/HuaweiPods) 深度移植适配 **vivo OriginOS 7 / Android 17（联发科 MTK 平台）** 的一体整合版 LSPosed 模块，已在 **vivo X300（`V2509A` / `PD2509`，`mt6993`，OriginOS 7 / Android 17）+ HUAWEI FreeClip 2** 真机全链路实测通过。

> [!NOTE]
> 本模块为 OriginOS 7 一体整合版，已内置 **L2HC 2.0** 编码注入与 **HVS 1.5** 高清空间音频引擎。**请勿同时启用独立版 `CodecInjectorL2HC` 模块**，避免重复 Hook 蓝牙进程。

## 当前版本：`v1.9.5-originos-aca233`

- **OriginOS 7 原子岛（SuperX Live Capsule）**：通过系统 SuperX 协议实现耳机连接横幅弹窗与常驻原子岛胶囊，支持三段电量与降噪 / 空间音频快捷状态联动。
- **原生三段电量与组件接入**：通过 `VivoBatteryHelper` 写入原生 BluetoothDevice 元数据（Key `10/11/12/19`），原生接入状态栏、系统蓝牙设置以及桌面电量组件（`com.vivo.devicepower`）。
- **控制中心展开音量条控制**：通过 `OriginOsSystemUiPluginHostHook` 在 `com.android.systemui` 宿主内无缝挂载 `com.vivo.systemuiplugin` 的 `NoiseReductionTile` 与 `SpatialVoiceTile`，支持控制中心音量条展开页直接切换降噪与空间音频。
- **蓝牙设置三段电量与耳机详情入口**：在系统蓝牙设置设备详情页显示左耳 / 右耳 / 充电盒三段电量、L2HC 编码标识及快捷管理入口。
- **免重启 `L2HC 2.0 ↔ 原版 AAC` 往返切换**：支持在模块设置页、耳机详情页及系统开发者选项中无重启、无回弹、无静音往返切换 **L2HC 2.0（槽位 5，48/96 kHz，24-bit，软件路由 + ABR 自适应码率）** 与 **原版硬件卸载 AAC**。
- **内置 HVS 1.5 高清空间音频与头部追踪**：自动释放 28 个 `assets/hvs/*` 资产并启用 `hvs_hid_hook` + 精准目标隔离的 `L2hcHidGuard`，支持固定与头部追踪模式、暂停/单耳佩戴状态防挂起，以及 L2HC ↔ AAC 切换与重连自动同步。
- **华为智慧音频 `com.huawei.smartaudio`（`2.0.8.343`）和平共存**：支持被动电量/状态中继（`SmartAudioBatteryRelayHook`）、官方 SPP 租约协商与防死锁限时回收（`SmartAudioHvsHook` / `SmartAudioSppLease`），并自动排除非 MBB RFCOMM 服务冲突。
- **WearGate 佩戴检测路由保护**：在蓝牙协议栈中适配 OriginOS 佩戴检测与音频路由保护，减少误暂停与异常切回外放。

## 运行环境要求

- **设备与系统**：vivo / iQOO 设备，运行 **OriginOS 7 / Android 17（API 37）**（已在 vivo X300 `mt6993` 真机验证）
- **Root 与 Hook 框架**：KernelSU / Magisk + Zygisk + **LSPosed v2.2.3+（API 101/102）**
- **支持机型**：支持上游全部 21 款华为耳机 / 智能眼镜协议（FreeClip 2 真机全链路实测通过；FreeBuds Pro 3/4/5、FreeBuds 4/4E/5/5i/6/6i/7/7i、FreeBuds SE 4 ANC、FreeClip、FreeArc、Eyewear 1/2/3 等详见下文）

## LSPosed 作用域配置（仅需 4 项）

在 LSPosed 管理器中启用 **HuaweiPods OriginOS**，勾选以下 **4 个作用域**：

| 作用域包名 | 说明 |
| --- | --- |
| `com.android.bluetooth` | **必选**：蓝牙协议通信、三段电量元数据写入、L2HC 2.0 编码注入、HVS 1.5 空间音频、WearGate 佩戴路由保护 |
| `com.android.systemui` | **必选**：OriginOS 7 原子岛胶囊、控制中心插件宿主（`OriginOsSystemUiPluginHostHook` 托管 `com.vivo.systemuiplugin` 音量条展开页降噪/空间音频控制） |
| `com.android.settings` | **推荐**：系统蓝牙设置三段电量、耳机详情入口、开发者选项 L2HC 编码与音质档位选择 |
| `com.huawei.smartaudio` | **按需**：已安装华为智慧音频（`2.0.8.343`）时勾选，用于 SPP 共存租约、被动电量中继与空间音频状态同步 |

> [!TIP]
> OriginOS 7 下 **`com.vivo.systemuiplugin`** 由 `com.android.systemui` 进程动态加载，已在模块内通过 `OriginOsSystemUiPluginHostHook` 自动挂载，**无需也不要在 LSPosed 中单独勾选 `com.vivo.systemuiplugin`**。

## 快速开始

1. 从 [GitHub Releases](https://github.com/Aca233/HuaweiPods-OriginOS/releases) 下载最新 `HuaweiPods-OriginOS-release.apk` 并安装。
2. 在 LSPosed 中启用模块并勾选上述 4 个作用域。
3. **重启手机**（推荐，以确保蓝牙原生 L2HC / HVS 钩子与 SystemUI 插件宿主完整加载）。
4. 在系统设置中授予 **HuaweiPods OriginOS** 自启动、后台高耗电允许与通知 / 原子岛相关权限。
5. 连接华为耳机，即可在原子岛、桌面电量组件、控制中心展开音量条及 App 内查看三段电量并控制降噪、空间音频与 `L2HC 2.0 ↔ 原版 AAC` 编码切换。

## 支持型号（21 款）

| 系列 | 支持型号 |
| --- | --- |
| **FreeClip / FreeArc** | HUAWEI FreeClip 2（vivo X300 实机全链路验证）、HUAWEI FreeClip 2 典藏版、HUAWEI FreeClip、HUAWEI FreeArc |
| **FreeBuds Pro** | HUAWEI FreeBuds Pro、Pro 3、Pro 4、Pro 5 |
| **FreeBuds 数字 / i / SE** | HUAWEI FreeBuds 3、4、4E、5、5i、6、6i、7、7i、SE 4 ANC |
| **Eyewear 智能眼镜** | 华为智能眼镜（第一代）、HUAWEI Eyewear 2、HUAWEI Eyewear 3 |

## 从源码构建

需要 **JDK 21**、Android SDK（含 NDK `27.2.12479018` 与 CMake `3.22.1`）：

```bash
# 运行全部单元测试（1022 tests）并构建 Release APK
./gradlew :app:testDebugUnitTest :app:assembleRelease --no-daemon
```

Windows PowerShell 示例：

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21"
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease --no-daemon
```

## 上游致谢（GPL-3.0）

本项目严格遵循 **GNU General Public License v3.0 (GPL-3.0)** 开源协议，衷心感谢以下上游与参考项目：

- [HuaweiPods-ColorOS](https://github.com/ByteJuno/HuaweiPods-ColorOS) by ByteJuno（直接上游）
- [HuaweiPods](https://github.com/Nshpiter/HuaweiPods) by Nshpiter（原始 HuaweiPods 上游）
- [CodecInjectorL2HC](https://github.com/LostMyMind/CodecInjectorL2HC) by LostMyMind（L2HC 2.0 编码注入与 HVS 1.5 参考）
- [CodecInjector](https://github.com/wxxsfxyzm/CodecInjector) by wxxsfxyzm（原始编解码注入框架）
- [OppoPods](https://github.com/1812z/OppoPods) by 1812z & [OppoPods](https://github.com/Leaf-lsgtky/OppoPods) by Leaf-lsgtky
- [HyperPods](https://github.com/Art-Chen/HyperPods) by Art_Chen
- [OpenFreebuds](https://github.com/melianmiko/OpenFreebuds) by melianmiko
- [HyperIsland](https://github.com/1812z/HyperIsland) by 1812z
- [HyperLight](https://github.com/KiminonawaResa/HyperLight) by KiminonawaResa
- [Miuix](https://github.com/compose-miuix-ui/miuix) by YuKongA

## 许可证

本项目基于 [GPL-3.0](LICENSE) 开源。
