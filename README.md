# 糖心唤醒 · CandyWake

**极速唤醒 · 轻量小巧 · 用完即走**

[简体中文](README.md) | [English](README_EN.md)

![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84) ![APK](https://img.shields.io/badge/APK-4.59%20MiB-blue) ![License](https://img.shields.io/badge/License-Apache--2.0-blue) ![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF)

CandyWake 是一款轻量的 Android 网络唤醒工具。无论在家中使用局域网，还是在外通过移动网络连接路由器，只需轻点首页熊猫，即可向已选设备发送唤醒请求。

支持传统 Wake-on-LAN（WOL）和 SSH 远程唤醒，专注于快速响应、简洁操作、低资源占用和安全连接，不依赖常驻后台服务。

糖心唤醒是开源的 Android WOL 工具，支持 Wake on LAN 局域网唤醒、手机远程开机、批量唤醒及定时唤醒。应用在本机管理设备和凭据，无需注册或云端服务。局域网扫描支持发现设备和 MAC 地址，UDP 唤醒使用魔术包，也可通过 SSH 让 OpenWrt 路由器代发。1.1 支持 IPv4、IPv6 和域名，同一 SSH 主机可配置多个入口，各地址独立验证主机指纹。SSH 私钥认证支持手动录入和文件导入。

**[下载 1.1 正式 APK](https://github.com/forMoneyUp/CandyWake/releases/download/v1.1/CandyWake-1.1-release.apk)** · [历史版本](https://github.com/forMoneyUp/CandyWake/releases) · [官方网站](https://aibit.ltd/) · [问题反馈](https://github.com/forMoneyUp/CandyWake/issues)

## 核心特性

### ⚡ 极速唤醒

精简执行链路，按需建立网络连接。支持局域网 UDP 广播、单播，以及通过 SSH 让路由器或 Linux 主机代发唤醒请求。

在开发者的特定实测环境中，通过移动网络、IPv6 和域名解析连接远端 OpenWrt 路由器，SSH 唤醒请求曾在约 **0.1 秒**内完成。

### 🪶 轻量小巧

1.0 正式签名 APK 仅 **4.53 MiB（4.75 MB）**。基于 Kotlin 和 Jetpack Compose 原生开发，经过代码精简、R8 优化和性能回归验证，尽量减少不必要的内存及系统资源消耗。

### 🚪 用完即走

支持启动自动唤醒、前台无操作自动退出及离开退出。开启离开退出后，返回桌面且无任务运行时，应用会尝试完全退出，而非仅关闭界面。无需为了下一次唤醒而长期驻留后台。实际进程退出和回收效果受 Android 系统及厂商策略影响，可能短暂显示通知。

### ⏰ 系统级定时唤醒

使用 Android AlarmManager 进行系统级调度，定时任务在独立进程中按需执行。由系统负责等待，任务结束后及时停止服务并释放资源，无需保持应用界面开启。

可选系统闹钟模式，提高部分受后台限制设备上的执行可靠性。应用不会擅自修改系统节电设置。定时执行期间可能短暂显示前台服务通知，系统闹钟模式可能显示闹钟图标。

### 🔒 安全与隐私

支持 SSH 密码和私钥认证。记住的密码使用 Android Keystore 管理的密钥加密保存，未知或变化的主机指纹须经用户确认，后台任务不会自动信任新密钥。配置和计划保存在本机，不依赖 CandyWake 云端中转服务。

## 应用截图

<p align="center">
  <img src="docs/images/29474.jpg" width="30%">
  <img src="docs/images/29475.jpg" width="30%">
  <img src="docs/images/29477.jpg" width="30%">
  <img src="docs/images/29478.jpg" width="30%">
  <img src="docs/images/29479.jpg" width="30%">
  <img src="docs/images/29480.jpg" width="30%">
  <img src="docs/images/29481.jpg" width="30%">
</p>

## 实测体验

| 项目 | 1.0 实测或发布数据 |
| --- | --- |
| SSH 远程唤醒 | 特定环境下约 0.1 秒 |
| 正式签名 APK | 4,752,341 字节（约 4.53 MiB） |
| 发布前自动化回归测试 | 195/195 项通过 |
| 最低系统版本 | Android 7.0（API 24） |

**约 0.1 秒的实测条件：** Redmi 5G 手机使用移动网络，手机与远端路由器具备 IPv6 连通性，通过域名解析连接 OpenWrt 路由器，由 `etherwake` 执行唤醒请求。

该数据是开发者在特定真实设备和网络环境中的实际体验，非标准化基准测试、平均值或性能承诺。它描述应用侧唤醒请求的完成耗时，而不是目标电脑开机耗时。手机性能、网络信号、DNS、IPv4/IPv6 路由、SSH 认证和路由器性能等均可能影响结果。

## 主要功能

| 模块 | 功能 |
| --- | --- |
| 设备管理 | 局域网扫描、MAC 地址发现、添加与编辑设备、即时保存勾选状态、单台及批量唤醒 |
| 网络唤醒 | UDP 广播与单播、SSH 远程唤醒、远端程序扫描、命令实时预览、设备诊断 |
| 快捷操作 | 桌面快捷方式、快捷设置磁贴、启动自动唤醒、震动反馈、唤醒优化、自动退出及离开退出 |
| 定时计划 | 仅一次、指定多个日期、每天、工作日、自定义星期、下次时间及最近结果、可选系统闹钟模式 |
| 界面体验 | 极简熊猫首页、中英文、横竖屏、浅色、深色及跟随系统主题 |

### 支持的 SSH 平台

| 平台 | 远端程序 |
| --- | --- |
| OpenWrt | `etherwake` |
| 华硕梅林 | `ether-wake` |
| VyOS | `execute wake-on-lan` |
| WOL | `wol` |
| Ubuntu | `wakeonlan` |

## 快速开始

1. 在目标电脑的 BIOS / UEFI 和网卡设置中启用 Wake-on-LAN，确认关机或睡眠时仍具备唤醒条件。
2. 在 CandyWake 的设备管理中添加设备，填写 MAC 地址，选择 UDP 或 SSH 唤醒方式。
3. 使用 SSH 时，先通过可信渠道核对远端主机指纹，并确认远端主机具备相应的唤醒程序及网络访问条件。
4. 保存配置后，通过设备行的唤醒按钮进行单台测试；需要批量唤醒时，勾选设备后点击首页熊猫。
5. 手动验证网络和凭据后，即可按需设置定时计划。定时任务独立于首页勾选状态。

**1.1 多地址设置**

每台设备最多填写 5 个地址，仅用于**同一台路由器或 SSH 主机**的不同入口，例如局域网 IPv4、IPv6、域名及 EasyTier 地址。所有地址共用端口、用户名、认证凭据及唤醒参数，请勿混填不同主机。每个地址独立核验主机指纹。优先尝试上次成功的地址，连接失败时才回退，命令一旦尝试发送就不会切换地址重发。建议设置定时唤醒前先手动唤醒，通过可信渠道核对各地址的 SHA-256 指纹。后台任务不会自动信任新地址。

> 发送成功或远端命令成功，不代表目标电脑已经开机。定时执行也受 Android 后台限制、厂商节电策略、重启后首次解锁及网络可用性影响，不保证所有环境均能准时执行。

## 权限与隐私

| 权限或授权 | 用途 |
| --- | --- |
| 网络、网络状态、本地网络 | 网络检查、设备扫描、UDP 与 SSH 通信 |
| 精确闹钟、开机广播 | 定时调度、重启解锁后恢复有效计划 |
| 前台服务、唤醒锁 | 定时任务短时运行并降低休眠中断风险 |
| 震动 | 操作反馈 |
| 用户选择的文件 | 通过系统文件选择器授权读取 SSH 私钥 |

请仅连接有权使用的主机，并为远端账户配置最小必要权限。

## 下载与构建

- 应用包名：`ltd.aibit.candywake`
- 最低系统：Android 7.0（API 24）
- 开发者：AiBit
- [v1.0 发布页及 SHA-256 校验文件](https://github.com/forMoneyUp/CandyWake/releases/tag/v1.0)

Windows 用户可通过 PowerShell 校验 APK，并与发布页的校验文件比较：

```powershell
Get-FileHash .\CandyWake-1.0.apk -Algorithm SHA256
```

使用 JDK 25、Android SDK 37 和仓库中的 Gradle Wrapper。通过 Android Studio 打开工程，或设置 `ANDROID_HOME` 指向本地 SDK。

Linux / macOS：

```bash
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Windows：

```bat
gradlew.bat :app:assembleDebug
gradlew.bat :app:assembleRelease
```

产物位于 `app/build/outputs/apk/`。Debug 包名带 `.debug` 后缀；Release 开启 R8 和资源压缩，需自行签名。可选 `fullDebugInstall` 任务需要本地 `local.properties` 中的 `sdk.dir`。

## 开发理念

不追求大而全，让工具回归工具本身。能少一步操作，就少一步；能按需运行，就不长期驻留。在追求效率的同时，保留必要的安全保护。

**轻轻一点，即刻唤醒；用完即走，不多打扰。**

欢迎通过 [GitHub Issues](https://github.com/forMoneyUp/CandyWake/issues) 分享使用体验、报告问题或提出建议。

## 许可

Copyright 2026 AiBit

本项目采用 [Apache License 2.0](LICENSE)。第三方组件按各自许可证分发，详见 [NOTICE](NOTICE)、[组件索引](licenses/index.tsv) 和[完整声明](licenses/)。
