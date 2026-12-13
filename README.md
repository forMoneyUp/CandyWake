[English](README_EN.md) · [官方网站](https://aibit.ltd/) · [下载 CandyWake 1.0](https://github.com/forMoneyUp/CandyWake/releases/download/v1.0/CandyWake-1.0.apk)

# 糖心唤醒 · CandyWake

一款轻量的 Android 网络唤醒工具。点一下熊猫，向已选设备发送唤醒请求。既可以在局域网内直接发送魔术包，也可以通过 SSH 让远端主机代发。

**Android 7.0+（API 24）** · `ltd.aibit.candywake` · [Apache-2.0](LICENSE)

## 主要功能

- **设备管理**　扫描局域网、添加和编辑设备，勾选状态即时保存。可单独唤醒一台设备，也可以批量操作。
- **两种唤醒路径**　传统 UDP 广播或单播，以及 SSH 远程唤醒。支持扫描远端程序、预览命令和单台设备诊断。
- **快捷操作**　桌面快捷方式、快捷设置磁贴、启动自动唤醒、震动反馈、自动退出和离开退出。
- **定时唤醒**　每台设备独立设置仅一次、指定多个日期、每天、工作日或自定义星期。可查看下次时间和最近结果。
- **界面**　中文与英文、横竖屏、浅色、深色及跟随系统。

| SSH 平台 | 远端程序 |
|---|---|
| OpenWrt | `etherwake` |
| 华硕梅林 | `ether-wake` |
| VyOS | `execute wake-on-lan` |
| WOL | `wol` |
| Ubuntu | `wakeonlan` |

## 第一次使用

1. 在目标电脑的固件和网卡设置中启用 Wake-on-LAN，确认网卡在关机或睡眠时仍供电。
2. 在设置的设备管理中添加设备，填写 MAC 地址，选择 UDP 或 SSH。使用 SSH 时，请先通过可信渠道核对主机指纹。
3. 保存后用设备行的唤醒按钮试发。需要批量唤醒时，勾选设备后点击首页熊猫。发送成功或命令成功不代表电脑已经开机。

定时任务独立于首页勾选状态。建议先手动验证网络和凭据，再启用计划。系统负责等待，应用仅在需要时短时执行，无需常驻后台。可选系统闹钟模式可能显示闹钟图标。后台自启动、节电限制、重启后首次解锁及网络可用性均可能影响执行。

## 权限与隐私

| 权限或授权 | 用途 |
|---|---|
| 网络、网络状态、本地网络 | 检查网络、扫描设备、发送 UDP 和连接 SSH |
| 精确闹钟、开机广播 | 按计划调度，重启解锁后恢复有效计划 |
| 前台服务、唤醒锁 | 在定时执行期间短时运行并降低设备休眠导致中断的风险 |
| 震动 | 操作反馈 |
| 用户选择的文件 | 通过系统文件选择器授权读取 SSH 私钥 |

设备和计划保存在本机。记住的 SSH 密码使用 Android Keystore 管理的密钥加密。首次连接或主机密钥变化时需要用户确认，后台任务不会自动信任新密钥。仅连接有权使用的主机，请为远端账户配置最小必要权限。

## 下载与构建

在 [v1.0 发布页](https://github.com/forMoneyUp/CandyWake/releases/tag/v1.0) 下载 APK 和 SHA-256 校验文件。可用 PowerShell 的 `Get-FileHash .\CandyWake-1.0.apk -Algorithm SHA256` 核对。

使用 JDK 25、Android SDK 37 和仓库中的 Gradle Wrapper。用 Android Studio 打开项目，或设置 `ANDROID_HOME` 指向本地 SDK。

```sh
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Windows 使用 `gradlew.bat`。产物位于 `app/build/outputs/apk/`。Debug 包名带 `.debug` 后缀。Release 开启 R8 和资源压缩，需自行签名。可选的 `fullDebugInstall` 任务需要本地 `local.properties` 中的 `sdk.dir`。

## 许可

Copyright 2026 AiBit

项目采用 [Apache License 2.0](LICENSE)。第三方组件按各自许可证分发，详见 [NOTICE](NOTICE)、[组件索引](licenses/index.tsv) 和[完整声明](licenses/)。
