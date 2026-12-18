<div align="center">

<img src="docs/images/app-icon.png" alt="LAN Remote Control Logo" width="96" height="96" />

# LAN Remote Control (`lan-remote`)

**Ultra-Low-Latency Cross-Platform LAN Remote Control System**

*Built with Rust + Tauri v2 + Native Android (Kotlin / Jetpack Compose / Privileged DEX)*

[![Release](https://img.shields.io/badge/release-v1.0.0-22d3ee?style=flat-square&logo=github)](https://github.com/wavachao/lan-remote/releases)
[![Rust](https://img.shields.io/badge/Rust-2024%20Edition-f97316?style=flat-square&logo=rust)](https://www.rust-lang.org/)
[![Tauri](https://img.shields.io/badge/Tauri-v2%20%2B%20React%20TS-3b82f6?style=flat-square&logo=tauri)](https://v2.tauri.app/)
[![Android](https://img.shields.io/badge/Android-SDK%2035%20(min%2029)-10b981?style=flat-square&logo=android)](https://developer.android.com/)
[![Security](https://img.shields.io/badge/Security-TLS%201.3%20%2B%20TOFU%20%2B%20HMAC-6366f1?style=flat-square)](docs/protocol.md)
[![License](https://img.shields.io/badge/License-MIT-94a3b8?style=flat-square)](Cargo.toml)

[简体中文](README.md) | **English**

<br />

<img src="docs/images/desktop-app.png" alt="LAN Remote Control Desktop v1.0.0" width="92%" />

</div>

---

## ✨ Key Capabilities

`lan-remote` delivers **zero-cloud, LAN-native, commercial-grade remote control** across **Windows ↔ Android**, **Android ↔ Android**, and **Windows ↔ Windows**:

| Area | Highlights |
| :--- | :--- |
| **🖥️ Full Control Matrix** | Bidirectional **Windows ↔ Android**, **Android ↔ Android**, and **Windows ↔ Windows**. A single Android app functions as both Controller and Host. |
| **⚡ 1080p60 Hardware Pipeline** | Windows **DXGI Desktop Duplication** (with live cursor compositing & GDI fallback) + hardware H.264/HEVC encoding + Desktop **WebCodecs GPU** decoding; Android **MediaCodec** hardware pipeline with cached IDR instant first-frame delivery. |
| **🖱️ Pro Mobile-to-PC Input** | **Pointer Mode** (default: nonlinear acceleration, 60 Hz packet coalescing, auto-pan follow when zoomed) & **Touch Mode** toggle; 2-finger parallel scroll (`60`-unit detents), `1×–4×` pinch zoom, primary-monitor 1:1 multi-display alignment, and full `Ctrl`/`Alt`/`Win` modifiers. |
| **⌨️ Native IME Bridge** | Pure `View` + `BaseInputConnection` rolling shadow buffer (zero `restartInput()` stutter) for smooth CJK/Pinyin typing and Backspace; controlled Android hosts auto-hide local soft keyboards via `SoftKeyboardController.SHOW_MODE_HIDDEN` during active sessions. |
| **🔊 Real-Time Audio & Recording** | Windows **WASAPI Loopback** & Android **AudioPlaybackCapture** streamed with Web Audio jitter buffering, plus zero-reencode FFmpeg `.mp4` recording. |
| **📁 File Transfer & APK Deploy** | Chunked 64 KiB P3 priority channel with **SHA-256 verification**, path traversal protection, remote file browser, drag-and-drop transfer, and one-click APK install. |
| **📋 Loop-Free Clipboard Sync** | Bidirectional UTF-8 clipboard sync with `origin_id` + `SHA-256` echo suppression. |
| **🔒 LAN Security & Discovery** | End-to-end **TLS 1.3**, **6-digit PIN HMAC-SHA256** challenge-response, **TOFU SHA-256 certificate pinning**, UDP LAN auto-discovery, and persistent Connection Manager with one-tap reconnect. |
| **🧩 Multi-Device & Group Control** | Concurrent sessions, single/split-grid layouts, and synchronized group-control input fan-out. |

---

## 📱 Real App Screenshots (`v1.0.0`)

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/android-connections.png" alt="Android Connections Manager" width="240" /><br />
      <sub><b>Connections</b> — Saved devices &amp; PINs, pinned favorites, live LAN status, one-tap reconnect</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/android-discover.png" alt="Android LAN Discovery" width="240" /><br />
      <sub><b>LAN Discovery</b> — Automatic UDP peer scanner &amp; manual TLS 1.3 quick connect</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/android-host.png" alt="Android Host Mode" width="240" /><br />
      <sub><b>Host Mode</b> — Persistent PIN, boot auto-start, one-tap copy, guided permission checklist</sub>
    </td>
  </tr>
</table>
</div>

---

## 🏗️ Architecture & 4-Level Priority Protocol

```mermaid
flowchart LR
    subgraph WIN["Windows Desktop (Rust + Tauri v2 + React)"]
        UI["WebCodecs GPU Video / AudioWorklet / Multi-Device Grid"]
        CLI["rc-client SessionManager & ADB Manager"]
        HOSTW["rc-host-win Host (DXGI + Cursor + WASAPI + SendInput)"]
        UI <--> CLI
        UI <--> HOSTW
    end

    subgraph WIRE["Unified Binary Protocol (rc-proto · TLS 1.3 · 26 Golden Vectors)"]
        P0["P0 Realtime Input & Ping (Never Blocked)"]
        P1["P1 Realtime Audio & Clipboard"]
        P2["P2 H.264/H.265 Video (Drop P-Frames on Congestion)"]
        P3["P3 64 KiB File Transfer (SHA-256 Verified)"]
    end

    subgraph AND["Android (SDK 35 / minSdk 29)"]
        APP["Standalone App (Controller + Host)<br/>MediaCodec · TextureView · BaseInputConnection · Accessibility"]
        AGENT["Privileged ADB Agent (Lightweight DEX)<br/>Zero-Prompt Capture · InputManager · True Screen-Off Control"]
    end

    CLI <--> WIRE
    HOSTW <--> WIRE
    WIRE <--> APP
    WIRE <--> AGENT
```

See [docs/architecture.md](docs/architecture.md), [docs/protocol.md](docs/protocol.md), [docs/testing.md](docs/testing.md), and [AGENTS.md](AGENTS.md) for full technical specifications.

---

## 🚀 Quick Start & Build from Source

```bash
git clone git@github.com:wavachao/lan-remote.git
cd lan-remote
```

### Build Windows Desktop App (Tauri v2 + Local Windows Host)

```powershell
cd apps/desktop
npm install
npm run build
cd ../..

cargo build --release --bin rc-desktop
.\target\release\rc-desktop.exe
```

### Build Privileged Android Agent DEX & Android App

```powershell
# Requires JDK 17 (JAVA_HOME) & Android SDK 35 (ANDROID_HOME)
pwsh -File apps/android-agent/build.ps1

cd apps/android
.\gradlew.bat testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Run Full Workspace Verification

```powershell
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
```

---

## 📄 License

Licensed under the [MIT License](Cargo.toml).
