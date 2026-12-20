# CandyWake · 糖心唤醒

**Fast Wake-ups. Small Footprint. Run Only When Needed.**

[简体中文](README.md) | [English](README_EN.md)

![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84) ![APK](https://img.shields.io/badge/APK-4.59%20MiB-blue) ![License](https://img.shields.io/badge/License-Apache--2.0-blue) ![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF)

CandyWake is a lightweight Android network wake-up utility. Whether you are on your home network or connecting to your router remotely over mobile data, simply tap the panda to send wake-up requests to your selected devices.

It supports traditional Wake-on-LAN (WOL) and SSH-based remote wake-up, with a focus on fast responses, simple operation, low resource usage, and secure connections, without relying on permanently running background services.

CandyWake is an open-source Android WOL app for local and remote wake-up. It includes a LAN scanner for discovering devices and MAC addresses, UDP magic packets, batch wake and scheduled wake. SSH Wake on LAN supports OpenWrt and other compatible hosts over IPv4, IPv6 or DNS names. Version 1.1 supports multiple addresses for the same SSH host, independent host-key verification, and SSH private-key authentication with pasted or imported keys. Configuration stays on the device and requires no account or cloud service.

**[Download the 1.1 APK](https://github.com/forMoneyUp/CandyWake/releases/download/v1.1/CandyWake-1.1-release.apk)** · [Release history](https://github.com/forMoneyUp/CandyWake/releases) · [Official Website](https://aibit.ltd/) · [Report an Issue](https://github.com/forMoneyUp/CandyWake/issues)

## Highlights

### ⚡ Ultra-Fast Wake-ups

A streamlined execution path and on-demand network connections minimize unnecessary waiting. Send UDP broadcast or unicast magic packets locally, or use SSH to let a remote router or Linux host send wake-up requests.

In the developer's specific real-world test environment, an SSH wake-up request through a mobile network to an OpenWrt router using IPv6 and domain-name resolution completed in approximately **0.1 seconds**.

### 🪶 Lightweight by Design

The signed 1.0 APK is just **4.53 MiB (4.75 MB)**. Built natively with Kotlin and Jetpack Compose, CandyWake has undergone code refinement, R8 optimization, and performance regression testing to minimize unnecessary memory and system resource usage.

### 🚪 Tap, Wake, Exit

Supports automatic wake-up on launch, automatic exit after inactivity in the foreground, and exit on leaving. With exit on leaving enabled, CandyWake attempts to terminate itself when you return to the home screen and no task is running, rather than merely closing its interface. There is no need to keep it running continuously for the next wake-up. Actual process termination and reclamation depend on Android and device manufacturer policies. A brief notification may appear.

### ⏰ System-Level Scheduled Wake-ups

CandyWake uses Android AlarmManager for system-level scheduling. Scheduled tasks run on demand in a dedicated process. The operating system handles the waiting period, and CandyWake stops its service and releases resources after execution, without requiring its interface to remain open.

An optional system alarm mode can improve scheduling reliability on certain devices subject to background restrictions. CandyWake does not change battery-saving settings without authorization. A foreground service notification may appear briefly during execution, and system alarm mode may display an alarm icon.

### 🔒 Security and Privacy


Supports SSH password and private-key authentication. Remembered passwords are encrypted using keys managed by Android Keystore. Unknown or changed SSH host keys require explicit user confirmation, and background tasks never automatically trust new keys. Device configurations and schedules are stored locally, without relying on a CandyWake cloud relay.

## Screenshots

<p align="center">
  <img src="docs/images/29474.jpg" width="30%">
  <img src="docs/images/29475.jpg" width="30%">
  <img src="docs/images/29477.jpg" width="30%">
  <img src="docs/images/29478.jpg" width="30%">
  <img src="docs/images/29479.jpg" width="30%">
  <img src="docs/images/29480.jpg" width="30%">
  <img src="docs/images/29481.jpg" width="30%">
</p>
## Real-World Performance

| Metric | 1.0 observation or release data |
| --- | --- |
| SSH remote wake-up | Approximately 0.1 s under specific conditions |
| Signed APK size | 4,752,341 bytes (approx. 4.53 MiB) |
| Pre-release automated regression tests | 195/195 passed |
| Minimum Android version | Android 7.0 (API 24) |

**Test conditions for the approximately 0.1-second observation:** a Redmi 5G smartphone on a mobile network, with IPv6 connectivity between the phone and remote router, connecting to an OpenWrt router via SSH using domain-name resolution and invoking `etherwake`.

This observation reflects the developer's experience with specific real hardware and network conditions. It is not a standardized benchmark, an average, or a performance guarantee. It refers to completion of the app-side wake-up request, not the target computer's boot time. Results vary with phone performance, network signal, DNS resolution, IPv4/IPv6 routing, SSH authentication, and router performance.

## Features

| Module | Capabilities |
| --- | --- |
| Device management | LAN scanning, MAC address discovery, add and edit devices, persist device selection immediately, individual and batch wake-up |
| Network wake-up | UDP broadcast and unicast, SSH remote wake-up, remote utility detection, live command preview, device diagnostics |
| Quick actions | Launcher shortcuts, Quick Settings tile, automatic wake-up on launch, vibration feedback, wake-up optimization, automatic exit, exit on leaving |
| Scheduling | One-time, multiple specified dates, daily, weekdays, custom days of the week, next execution time and latest result, optional system alarm mode |
| Interface | Minimalist panda home screen, Chinese and English, portrait and landscape, light, dark, and system-default themes |

### Supported SSH Platforms

| Platform | Remote utility |
| --- | --- |
| OpenWrt | `etherwake` |
| ASUS Merlin | `ether-wake` |
| VyOS | `execute wake-on-lan` |
| WOL | `wol` |
| Ubuntu | `wakeonlan` |

## Getting Started

1. Enable Wake-on-LAN in the target computer's BIOS / UEFI and network adapter settings. Ensure the adapter remains capable of receiving wake-up requests while powered off or asleep.
2. Add a device in CandyWake, enter its MAC address, and select UDP or SSH wake-up.
3. For SSH, verify the remote host fingerprint through a trusted channel and ensure the host has the required wake-up utility and network access.
4. Save the configuration and test the individual device wake-up action. For batch wake-up, select devices and tap the panda on the home screen.
5. After verifying your network and credentials manually, create schedules as needed. Scheduled tasks operate independently of home-screen device selection.

**Multiple addresses in 1.1**

Enter up to five addresses for **the same router or SSH host**, such as a LAN IPv4 address, IPv6 address, domain name or EasyTier address. They share the port, username, credentials and wake parameters. Never mix different hosts. Each address requires independent host key verification. CandyWake tries the last successful address first and falls back only on connection failure. Once a command has been attempted, it is never resent through a different address. Before scheduling a wake, run a manual wake and verify each SHA-256 fingerprint through a trusted channel. Background tasks never trust new addresses automatically.

> Successful packet transmission or remote command execution does not necessarily mean the target computer has powered on. Scheduled execution is subject to Android background restrictions, manufacturer battery policies, the first unlock after reboot, and network availability. Timely execution is not guaranteed in every environment.

## Permissions and Privacy

| Permission or authorization | Purpose |
| --- | --- |
| Network, network state, local network | Network checks, device discovery, UDP and SSH communication |
| Exact alarms, boot broadcasts | Scheduling and restoring valid schedules after reboot and unlock |
| Foreground service, wake lock | Short-lived scheduled execution and reduced interruption from sleep |
| Vibration | Interaction feedback |
| User-selected files | Authorized access to SSH private keys through the system file picker |

Connect only to systems you are authorized to access, and configure remote accounts with the minimum necessary privileges.

## Download and Build

- Package name: `ltd.aibit.candywake`
- Minimum Android version: Android 7.0 (API 24)
- Developer: AiBit
- [v1.0 release and SHA-256 checksum file](https://github.com/forMoneyUp/CandyWake/releases/tag/v1.0)

Windows users can verify the APK with PowerShell and compare the result with the published checksum:

```powershell
Get-FileHash .\CandyWake-1.0.apk -Algorithm SHA256
```

Use JDK 25, Android SDK 37, and the bundled Gradle Wrapper. Open the project in Android Studio, or set `ANDROID_HOME` to your local Android SDK.

Linux / macOS:

```bash
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Windows:

```bat
gradlew.bat :app:assembleDebug
gradlew.bat :app:assembleRelease
```

Build outputs are located in `app/build/outputs/apk/`. Debug builds use the `.debug` application ID suffix. Release builds enable R8 and resource shrinking and require signing. The optional `fullDebugInstall` task requires `sdk.dir` in the local `local.properties` file.

## Design Philosophy

A utility should do its job without getting in your way. Fewer unnecessary steps, on-demand execution instead of permanent background activity, and performance without sacrificing essential security protections.

**Tap. Wake. Exit.**

Feedback, bug reports, and suggestions are welcome through [GitHub Issues](https://github.com/forMoneyUp/CandyWake/issues).

## License

Copyright 2026 AiBit

Licensed under the [Apache License 2.0](LICENSE). Third-party components are distributed under their respective licenses. See [NOTICE](NOTICE), the [component index](licenses/index.tsv), and [complete license declarations](licenses/).
