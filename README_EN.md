[中文](README.md) · [Website](https://aibit.ltd/) · [Download CandyWake 1.0](https://github.com/forMoneyUp/CandyWake/releases/download/v1.0/CandyWake-1.0.apk)

# CandyWake · 糖心唤醒

A lightweight Wake-on-LAN app for Android. Tap the panda to wake selected computers on your local network, or send a wake command through a trusted SSH host.

**Android 7.0+ (API 24)** · `ltd.aibit.candywake` · [Apache-2.0](LICENSE)

## Features

- **Devices** — Discover local devices, edit saved profiles and wake individual or selected devices. Selections are saved immediately.
- **Wake methods** — Send UDP broadcasts or unicasts, or use SSH. Discover remote wake tools, preview commands and diagnose a device without waking it.
- **Quick access** — Home screen shortcuts, a Quick Settings tile, wake on launch, vibration feedback, automatic exit and exit on leave.
- **Schedules** — Give each device a one-time, specific dates, daily, weekdays or custom weekly schedule. Review the next run and the latest result.
- **Display** — English and Chinese, portrait and landscape, light, dark and system appearance.

| SSH platform | Remote program |
|---|---|
| OpenWrt | `etherwake` |
| Asuswrt-Merlin | `ether-wake` |
| VyOS | `execute wake-on-lan` |
| WOL | `wol` |
| Ubuntu | `wakeonlan` |

## Getting started

1. Enable Wake-on-LAN in the target computer’s firmware and network adapter settings. Make sure the adapter remains powered during sleep or shutdown.
2. Open device management in Settings. Add a MAC address and choose UDP or SSH. For SSH, verify the host key fingerprint through a trusted channel.
3. Save the profile and try the wake button on its row. For batch wake, select devices and tap the panda. A sent packet or successful command does not confirm that a computer has started.

Schedules work independently of device selection. Test connectivity and credentials manually first. Android schedules alarms and the app runs briefly on demand without a persistent background service. Optional system alarm mode may display an alarm icon. Vendor power management, autostart restrictions, first unlock after reboot and network availability can affect delivery.

## Permissions and privacy

| Access | Purpose |
|---|---|
| Internet, network state and local network | Check connectivity, discover devices, send UDP packets and connect over SSH |
| Exact alarms and boot broadcasts | Schedule wake requests and restore eligible plans after reboot and unlock |
| Foreground service and wake lock | Keep scheduled work running briefly while it completes |
| Vibration | Interaction feedback |
| Selected files | Read SSH private keys through the Android system file picker |

Device details and schedules are stored locally. Saved SSH passwords are encrypted using a key managed by Android Keystore. First connections and changed host keys require confirmation. Unattended tasks never automatically trust a new host key. Use only authorized hosts and grant remote accounts the minimum permissions needed.

## Download and build

Download the APK and SHA-256 checksum from [v1.0](https://github.com/forMoneyUp/CandyWake/releases/tag/v1.0). In PowerShell, verify the file with `Get-FileHash .\CandyWake-1.0.apk -Algorithm SHA256`.

Use JDK 25, Android SDK 37 and the included Gradle Wrapper. Open the project in Android Studio or point `ANDROID_HOME` at your SDK.

```sh
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Use `gradlew.bat` on Windows. APKs are written to `app/build/outputs/apk/`. Debug uses the `.debug` application ID suffix. Release uses R8 and resource shrinking and requires your own signing key. The optional `fullDebugInstall` task reads `sdk.dir` from a local `local.properties`.

## License

Copyright 2026 AiBit

Released under the [Apache License 2.0](LICENSE). Third-party components retain their respective licenses. See [NOTICE](NOTICE), the [component index](licenses/index.tsv) and [full notices](licenses/).
