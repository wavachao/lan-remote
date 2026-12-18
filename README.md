<div align="center">

<img src="docs/images/app-icon.png" alt="LAN Remote Control Logo" width="96" height="96" />

# LAN Remote Control (`lan-remote`)

**次世代低延迟、全双向跨平台局域网远程控制系统**

*基于 Rust + Tauri v2 + Native Android (Kotlin / Jetpack Compose / Privileged DEX) 构建*

[![Release](https://img.shields.io/badge/release-v1.0.0-22d3ee?style=flat-square&logo=github)](https://github.com/wavachao/lan-remote/releases)
[![Rust](https://img.shields.io/badge/Rust-2024%20Edition-f97316?style=flat-square&logo=rust)](https://www.rust-lang.org/)
[![Tauri](https://img.shields.io/badge/Tauri-v2%20%2B%20React%20TS-3b82f6?style=flat-square&logo=tauri)](https://v2.tauri.app/)
[![Android](https://img.shields.io/badge/Android-SDK%2035%20(min%2029)-10b981?style=flat-square&logo=android)](https://developer.android.com/)
[![Security](https://img.shields.io/badge/Security-TLS%201.3%20%2B%20TOFU%20%2B%20HMAC-6366f1?style=flat-square)](docs/protocol.md)
[![License](https://img.shields.io/badge/License-MIT-94a3b8?style=flat-square)](Cargo.toml)

**简体中文** | [English](README_EN.md)

<br />

<img src="docs/images/desktop-app.png" alt="LAN Remote Control Desktop v1.0.0" width="92%" />

</div>

---

## ✨ 为什么选择 LAN Remote Control？

`lan-remote` 专为**纯局域网、零云端中转、商业级手感**设计，完整打通 **Windows ↔ Android**、**Android ↔ Android** 与 **Windows ↔ Windows** 全双向高清屏幕投射与输入控制：

| 维度 | 核心能力 |
| :--- | :--- |
| **🖥️ 全双向互联矩阵** | 支持 **Windows → Android**、**Android → Windows**、**Android ↔ Android**、**Windows ↔ Windows**，单个 Android App 同时内置「控制端」与「被控端」。 |
| **⚡ 1080p60 硬件低延迟** | Windows 端 **DXGI Desktop Duplication**（含实时光标合成与 GDI 降级）+ 硬件 H.264/HEVC 编码 + 桌面端 **WebCodecs GPU** 硬解；Android 端 **MediaCodec** 硬编硬解 + 关键帧缓存毫秒首帧。 |
| **🖱️ 专业级跨端操控** | 手机控电脑提供 **指针模式（默认，非线性加速 + 60Hz 合并发包 + 放大自动跟随）** 与 **触屏模式** 双模式切换，双指平行滑动滚轮、捏合 `1×–4×` 缩放；支持多显示器主屏 1:1 精准坐标映射与 `Ctrl`/`Alt`/`Win` 组合键。 |
| **⌨️ 原生输入法直通** | 手机端采用纯 `View` + `BaseInputConnection` 影子缓冲区（零 `restartInput()` 闪烁），兼容搜狗/vivo/Gboard 中文拼音与连续退格；被控 Android 端在远控期间自动通过 `SoftKeyboardController` 隐藏黑屏软键盘。 |
| **🔊 实时音频 & 零重编码录屏** | Windows **WASAPI Loopback** 与 Android **AudioPlaybackCapture** 实时内录串流；桌面端支持 Web Audio 抖动缓冲播放与 FFmpeg 零重编码 `.mp4` 录制。 |
| **📁 双向文件传输 & APK 一键部署** | 独立 P3 通道 64 KiB 分块传输 + **SHA-256 校验** + 路径穿越防护，支持远程目录浏览、拖拽上传下载与一键安装 APK。 |
| **📋 双向剪贴板同步** | `origin_id` + `SHA-256` 哈希去重，彻底杜绝回环抖动，复制即同步。 |
| **🔒 端到端局域网安全** | 全链路 **TLS 1.3** 加密、**6 位配对 PIN (HMAC-SHA256)** 挑战-响应、**TOFU 证书指纹钉扎**，外加 UDP 局域网自动发现与「连接管理」一键重连。 |
| **🧩 多机分屏与群控** | 桌面端支持单屏/多机标签与网格分屏同屏管理，支持将触控、键盘与中文输入实时同步广播至多台设备。 |

---

## 📱 实机界面预览 (`v1.0.0`)

### Windows 桌面端（Tauri v2 · 深/浅自适应 · 中英文双语）
- 左侧集成 **快速连接**、**活动会话**、**常用设备**、**ADB 特权设备（支持一键免 ADB 常驻与无线 5555 固定）**、**局域网自动发现** 与 **本机 Windows 被控开关**；顶部支持一键切换单屏/分屏、主题、语言与本地保存路径。

### Android 客户端（Jetpack Compose · 三栏导航 · 沉浸式横竖屏远控）

<div align="center">
<table>
  <tr>
    <td align="center" width="33%">
      <img src="docs/images/android-connections.png" alt="Android Connections Manager" width="240" /><br />
      <sub><b>连接管理</b> — 自动保存设备与 PIN，置顶常用设备、在线绿点感知、一键重连</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/android-discover.png" alt="Android LAN Discovery" width="240" /><br />
      <sub><b>局域网发现</b> — 自动扫描同 Wi-Fi 下的电脑与手机，支持手动连接与 TLS 1.3</sub>
    </td>
    <td align="center" width="33%">
      <img src="docs/images/android-host.png" alt="Android Host Mode" width="240" /><br />
      <sub><b>本机被控端</b> — 固定 PIN 与开机自启、一键复制地址/PIN、免 ADB 权限向导</sub>
    </td>
  </tr>
</table>
</div>

---

## 🏗️ 系统架构与 4 级优先级传输协议

### 1. 跨平台整体拓扑

```mermaid
flowchart LR
    subgraph WIN["Windows 桌面端 (Rust + Tauri v2 + React)"]
        UI["WebCodecs GPU 渲染 / AudioWorklet / 群控分屏"]
        CLI["rc-client 多设备会话引擎 & ADB 管理"]
        HOSTW["rc-host-win 被控服务 (DXGI + 光标合成 + WASAPI + SendInput)"]
        UI <--> CLI
        UI <--> HOSTW
    end

    subgraph WIRE["统一二进制协议 (rc-proto · TLS 1.3 · 26 项黄金向量校验)"]
        P0["P0 实时输入 / 心跳 (绝不阻塞)"]
        P1["P1 实时音频 / 剪贴板"]
        P2["P2 H.264/H.265 视频 (拥塞智能丢 P 帧保 IDR)"]
        P3["P3 64 KiB 分块文件传输 (SHA-256)"]
    end

    subgraph AND["Android 端 (SDK 35 / minSdk 29)"]
        APP["Standalone App (控制端 + 被控端)<br/>MediaCodec · TextureView · BaseInputConnection · Accessibility"]
        AGENT["Privileged ADB Agent (轻量 DEX)<br/>零弹窗抓屏 · InputManager · 真熄屏控机 · 内录音频"]
    end

    CLI <--> WIRE
    HOSTW <--> WIRE
    WIRE <--> APP
    WIRE <--> AGENT
```

### 2. TLS 1.3 + TOFU + PIN 安全握手流程

```mermaid
sequenceDiagram
    participant C as 控制端 (Desktop / Android)
    participant H as 被控端 (Windows / Android)
    C->>H: TLS 1.3 握手 (自签 ECDSA P-256 证书)
    Note over C: 校验或首次信任 (TOFU) 服务端 SHA-256 证书指纹
    C->>H: Hello (device_id, platform, capabilities, screen)
    H->>C: Hello + AuthChallenge (32-byte 随机 Nonce)
    C->>H: AuthResponse (HMAC-SHA256(PIN / SessionToken, Nonce))
    H->>C: AuthResult (ok, session_id, issued_session_token)
    C->>H: StreamConfig (1080p60 · 12 Mbps · H.264/H.265 · Audio)
    H-->>C: SPS/PPS + 缓存 IDR 关键帧 (毫秒级首帧) + 持续音视频流
```

> 详细协议帧格式、消息类型及跨语言二进制黄金向量参见 [docs/protocol.md](docs/protocol.md) 与 [docs/architecture.md](docs/architecture.md)。

---

## 🎮 原生手势与操控指南

### 手机控制 Windows 电脑（自动横屏原比例渲染）

右上角可拖动极简悬浮胶囊 `[● 🖱️ | ⌨️ | ≡]` 支持一键切换模式、拉起系统键盘与展开工具菜单：

| 操作 | 指针模式（默认，推荐） | 触屏模式（一键切换） |
| :--- | :--- | :--- |
| **单指滑动** | 丝滑移动鼠标指针（非线性速度加速 + 60Hz 合并发包） | 光标定位到手指处并 **按住左键拖拽** |
| **单指轻点 / 双击** | 当前指针处 **左键单击 / 双击** | 手指位置 **左键单击 / 双击** |
| **单指长按（震动）** | 不动松手 = **右键**；震动后拖动 = **左键拖拽** | 手指位置 **鼠标右键** |
| **双击按住拖动** | **左键拖拽**（拖窗口、选文字、拉滚动条） | **左键拖拽** |
| **双指轻点** | 极速 **鼠标右键** | 极速 **鼠标右键** |
| **双指同向平行滑动** | 平滑 **鼠标滚轮**（纵向 / 横向，60 单位标准步进） | 手指位置 **鼠标滚轮** |
| **双指反向捏合** | `1.0× – 4.0×` **画面无极缩放**（放大后移光标自动跟随平移） | `1.0× – 4.0×` **画面无极缩放与平移** |
| **快捷键与中文输入** | 点 `⌨️` 唤起单行紧凑键盘栏：支持中文实时上屏、`Ctrl+C/V/A/Z`、`Esc`/`Tab`/方向键 | 同左 |

### Android 被控两种模式对比

| 特性 | 独立 Android App 被控（免 ADB） | ADB 特权 Agent 模式（`android-agent.dex`） |
| :--- | :---: | :---: |
| **是否需要连接电脑 / ADB** | 无需 ADB，局域网开箱即用 | 首次需 USB / 无线 ADB 推送启动 |
| **投屏与触控机制** | `MediaProjection` + `AccessibilityService` | `SurfaceControl` + `InputManager`（零弹窗） |
| **真熄屏控机** | 支持锁屏 | ✅ 支持底层物理熄屏并持续投屏操控 |
| **被控端软键盘防遮挡** | ✅ 远控期间自动 `SHOW_MODE_HIDDEN` 隐藏黑屏键盘 | ✅ 系统级输入注入 |
| **开机自启保底** | ✅ `BootCompletedReceiver` 固定 PIN 自动广播 | 可配合常驻免 ADB 模式 |

---

## 🚀 快速开始与源码编译

### 环境要求

| 目标平台 | 依赖工具 |
| :--- | :--- |
| **Rust 核心 & Windows Host** | Rust stable（Edition 2024）、Windows 10/11、MSVC Build Tools |
| **Desktop 桌面端** | Node.js 20+、WebView2 Runtime（Windows 11 已内置）、可选 FFmpeg（用于 `.mp4` 零重编码录制） |
| **Android App & Agent** | JDK 17、Android SDK 35（含 Build-Tools `d8` 与 Platform-Tools `adb`） |

### 1. 克隆仓库

```bash
git clone git@github.com:wavachao/lan-remote.git
cd lan-remote
```

### 2. 编译并运行 Windows 桌面端（含本机 Windows 被控端）

```powershell
# 构建前端资源（TypeScript 严格检查 + Vite 打包）
cd apps/desktop
npm install
npm run build
cd ../..

# 编译 Windows Release 可执行文件
cargo build --release --bin rc-desktop

# 启动桌面端
.\target\release\rc-desktop.exe
```

> 如需单独运行命令行版 Windows 被控服务，也可运行 `cargo run --release --bin rc-host-win -- --port 29877 --pin 123456`。

### 3. 编译 Android 端与特权 DEX Agent

```powershell
# 确保已设置 JAVA_HOME (JDK 17) 与 ANDROID_HOME (Android SDK 35)

# 1) 编译轻量特权 DEX 并验证 26 项跨语言黄金协议向量
pwsh -File apps/android-agent/build.ps1

# 2) 运行 Android 单元测试并构建 APK
cd apps/android
.\gradlew.bat testDebugUnitTest assembleDebug

# 3) 通过 ADB 安装到手机
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 4. 运行全工作区测试与代码门禁

```powershell
cargo fmt --all -- --check
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
```

---

## 📦 仓库目录结构

```text
lan-remote/
├── crates/
│   ├── rc-proto/           # 统一二进制线协议、HID 键码映射、发现信标与 26 项黄金向量
│   ├── rc-security/        # TLS 1.3 自签证书 (rcgen)、TOFU 指纹存储、6 位 PIN HMAC-SHA256
│   ├── rc-transport/       # 异步 TLS/TCP 帧传输、P0..P3 优先级调度器、拥塞丢帧与 RTT 统计
│   ├── rc-discovery/       # 局域网 UDP 广播/多播发现服务与扫描器
│   ├── rc-adb/             # USB/无线 ADB 设备发现、端口转发、Agent DEX 推送与 APK 安装
│   ├── rc-media/           # OpenH264 软编解兜底、FFmpeg 零重编码 MP4 封装与音频工具
│   ├── rc-host-win/        # Windows 被控端：DXGI+实时光标合成、GDI 兜底、WASAPI、SendInput
│   ├── rc-client/          # 多设备控制引擎：SessionManager、群控扇出、文件与剪贴板 API
│   └── rc-cli/             # 开发/QA 命令行工具（端到端联调、黄金向量生成）
├── apps/
│   ├── desktop/            # Tauri v2 + React/TS 商业级桌面端（WebCodecs GPU 解码）
│   ├── android/            # Kotlin + Compose 独立 Android App（控制端 + 被控端）
│   └── android-agent/      # 零 Gradle 依赖的轻量特权 ADB app_process DEX 守护进程
├── protocol/golden/        # Rust ↔ Kotlin ↔ Java 跨语言二进制协议黄金测试向量
├── docs/                   # 架构文档、协议规范、测试手册与界面截图
└── AGENTS.md               # 工程规范、跨端不变量与 SemVer 发布准则
```

---

## 📚 更多文档

- [系统架构设计 (`docs/architecture.md`)](docs/architecture.md)
- [二进制线协议规范 (`docs/protocol.md`)](docs/protocol.md)
- [测试与端到端验证手册 (`docs/testing.md`)](docs/testing.md)
- [工程规范与版本发布准则 (`AGENTS.md`)](AGENTS.md)

---

## 📄 开源协议

本项目基于 [MIT License](Cargo.toml) 开源。欢迎提交 Issue 与 Pull Request！
