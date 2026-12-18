# AGENTS.md — LAN Remote Control Engineering Handbook

This repository implements a **commercial-grade, cross-platform LAN remote control system** supporting **Windows ↔ Android** and **Android ↔ Android** (plus Windows ↔ Windows) low-latency screen streaming, full input injection, real-time audio, bidirectional file transfer + APK installation, clipboard sync, LAN discovery, multi-device management, and group control.

Every AI agent and human contributor **MUST** follow the rules in this document without exception.

---

## 1. Repository Architecture & Module Ownership

| Path | Language | Responsibility | Allowed Dependencies |
| --- | --- | --- | --- |
| `crates/rc-proto` | Rust | Single source of truth for wire framing, message codecs, keycode maps, discovery beacons, and binary golden vectors | `bytes`, `thiserror`, `serde`, `serde_json`, `sha2` |
| `crates/rc-security` | Rust | TLS 1.3 cert generation (`rcgen`), SHA-256 fingerprint TOFU store, 6-digit PIN HMAC-SHA256 challenge-response | `rc-proto`, `rustls`, `tokio-rustls`, `rcgen`, `hmac`, `sha2`, `rand` |
| `crates/rc-transport` | Rust | Async TLS/TCP framed transport, 4-level priority scheduler (`P0..P3`), congestion-aware video frame dropping, RTT/bitrate telemetry | `rc-proto`, `rc-security`, `tokio`, `bytes` |
| `crates/rc-discovery` | Rust | LAN UDP broadcast/multicast beacon advertiser & scanner | `rc-proto`, `tokio` |
| `crates/rc-adb` | Rust | ADB discovery (USB + wireless TCP), port forwarding, privileged `android-agent` DEX push & launch, APK install | `rc-proto`, `tokio` |
| `crates/rc-media` | Rust | Software H.264 encode/decode fallback (`openh264`), FFmpeg `.mp4` zero-reencode muxer, PCM/Opus audio helpers | `rc-proto`, `openh264` |
| `crates/rc-host-win` | Rust | Windows Host: DXGI Desktop Duplication (+ GDI fallback), Media Foundation hardware H.264/HEVC (+ OpenH264 fallback), WASAPI Loopback audio, Win32 `SendInput`, file & clipboard services | `rc-proto`, `rc-security`, `rc-transport`, `rc-discovery`, `rc-media`, `windows` |
| `crates/rc-client` | Rust | Multi-device Controller engine: `SessionManager`, group-control fan-out, video/audio/file/clipboard APIs | `rc-proto`, `rc-security`, `rc-transport`, `rc-discovery`, `rc-adb`, `rc-media` |
| `crates/rc-cli` | Rust | Developer/QA CLI for host/client smoke tests, golden vector generation, E2E automation | `rc-client`, `rc-host-win`, `rc-adb`, `rc-proto` |
| `apps/desktop` | Rust (Tauri v2) + React/TS | Commercial desktop app: multi-device sidebar, split/tab/group control, WebCodecs GPU video, AudioWorklet playback, file browser, APK drop, local Windows Host toggle | `rc-client`, `rc-host-win`, `tauri` |
| `apps/android` | Kotlin + Compose | Standalone Android App acting as **both Host & Controller** (MediaCodec, MediaProjection, AccessibilityService, AudioPlaybackCapture, AudioTrack, TLS 1.3, LAN discovery) | Android SDK 35, Gradle, implements `docs/protocol.md` |
| `apps/android-agent` | Java/Kotlin (Android SDK DEX) | Privileged ADB `app_process` daemon: zero-prompt capture, `InputManager`, true screen-off control, internal audio, `IClipboard`, file service | Android SDK 35 (`javac` + `d8`), implements `docs/protocol.md` |

### Strict Layering Rules
- Lower-level crates (`rc-proto`, `rc-security`, `rc-transport`) **MUST NEVER** import platform UI, Win32, Tauri, or ADB code.
- **Single Source of Truth for Wire Protocol**: `docs/protocol.md` and `crates/rc-proto` define the wire format. Any wire change **MUST** regenerate `protocol/golden/*.bin` and pass both Rust `rc-proto` tests and Android `RcProtoGoldenTest`.

---

## 2. Rust Coding Standards (Strict Enforcement)

1. **Zero Panics in Production**:
   - **FORBIDDEN** in non-test code: `.unwrap()`, `.expect()`, `panic!()`, `todo!()`, `unimplemented!()`, unchecked slice indexing `buf[i]` on untrusted network bytes.
   - Always propagate typed errors using `thiserror` in library crates (`crates/rc-*`) and `anyhow` in binaries (`rc-cli`, `src-tauri`).
2. **Formatting & Lints (Hard Gate)**:
   - Every commit **MUST** pass:
     - `cargo fmt --all -- --check`
     - `cargo clippy --workspace --all-targets -- -D warnings`
     - `cargo test --workspace`
3. **Async & Performance Discipline**:
   - Never block a Tokio runtime worker thread with CPU-intensive encoding, DXGI capture, synchronous disk I/O, or blocking Win32/ADB calls: use `tokio::task::spawn_blocking` or dedicated OS threads (`std::thread::Builder::new().name(...)`) communicating via bounded `tokio::sync::mpsc` / `crossbeam` channels.
   - Use `bytes::Bytes` / `bytes::BytesMut` for zero-copy packet buffers; never clone full video frames unnecessarily.
   - All channels MUST be bounded to enforce backpressure.
   - **Priority Scheduling Invariant**:
     - `P0 (RealtimeInput)`: Touch, Mouse, Key, TextInput, SystemAction, Ping/Pong, Control — never blocked by files.
     - `P1 (RealtimeAudioClipboard)`: AudioFrame, ClipboardSync.
     - `P2 (VideoStream)`: VideoFrame — if P2 queue overflows, drop queued non-keyframe (P-frame) packets and request an IDR keyframe instead of stalling TCP.
     - `P3 (BulkFile)`: FileTransferChunk, FileList, FileOp — chunked (64 KiB) with pacing so interactive latency stays < 20 ms even during 100% file upload.
4. **Observability**:
   - Use `tracing` (`info!`, `warn!`, `error!`, `debug!`, `trace!`) with structured fields (`session_id`, `peer_id`, `msg_type`). Never use `println!` in library crates.
5. **Security & Input Validation**:
   - Validate all incoming frame lengths (`MAX_PAYLOAD_LEN = 16 MiB`) before allocation.
   - Normalize and sanitize all remote file paths; explicitly reject path traversal (`..`, null bytes, invalid root escapes) outside configured root or permitted storage.
   - Clamp normalized touch/mouse coordinates to `[0.0, 1.0]` and reject `NaN`/`Inf`.
   - Clipboard sync MUST include `origin_id` + `sha256` content hash and suppress echo loops.
   - Never log raw PINs, private keys, or session tokens.
6. **Windows Host Capture & Input Invariants (`rc-host-win`)**:
   - `MouseAction::MoveAbs` and `TouchEvent` MUST map `[0.0, 1.0]` directly onto the captured primary monitor (`MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE` **without** `MOUSEEVENTF_VIRTUALDESK`) so multi-monitor / virtual-display setups stay 1:1 aligned with DXGI Output 0.
   - `DxgiCapturer` and `capture_gdi_frame` MUST composite the live Windows hardware cursor onto outgoing frames (never mutating the cached raw desktop surface) so remote Pointer Mode always shows a crisp cursor even on mouse-only idle frames.
   - `build_key_inputs` MUST wrap key down/up events with active `key_modifiers` (`Ctrl`/`Alt`/`Shift`/`Win`) so remote shortcuts work natively.

---

## 3. TypeScript / React (Tauri v2 Frontend) Standards

- Strict TypeScript (`"strict": true`, no `any`, no `@ts-ignore`).
- Every Tauri IPC command has explicit typed request/response interfaces mirroring Rust `serde` structs.
- **i18n**: All user-facing UI strings MUST go through `src/i18n/translations.ts` (`useI18n()`) with strict key parity between `zh-CN` and `en` (no hardcoded user-facing copy in components).
- **Adaptive Theming & Offline Typography**: Style components using semantic CSS variables defined under `:root[data-theme="dark"]` and `:root[data-theme="light"]` (`ThemeContext` defaults to `system` / `prefers-color-scheme`). UI fonts MUST remain locally bundled (`@fontsource-variable/*`); never depend on external CDN font stylesheets.
- **Input & Media Pipelines**:
  - Video rendering MUST decode H.264/H.265 via WebView2 native **WebCodecs `VideoDecoder`** onto `<canvas>` with explicit `VideoFrame.close()` after draw to avoid GPU memory leaks; gracefully fall back if WebCodecs is unavailable.
  - Audio playback uses Web Audio API jitter-buffered PCM playback with explicit user-gesture resume handling.
  - Touch-mode mouse wheel MUST use a non-passive `wheel` listener (`{ passive: false }`) to translate wheel scrolling into safe-zone touch swipes (avoiding system edge gestures), while preserving `Ctrl+Wheel` pinch zoom and native `MouseAction::Wheel` in mouse mode.
- **Default Stream Quality**: Default stream presets across Desktop (`ipc.ts`), Rust (`rc-client`), Android App, and Android Agent are **1080p (`1920×1080`, orientation-aware long edge on portrait devices) @ `60 FPS` · `12000 kbps`**.
- Must pass `npm run typecheck` and `npm run build` with zero errors/warnings.

---

## 4. Kotlin / Android Standards

- Target Android SDK 35 (`minSdk = 29` for `AudioPlaybackCapture` & TLS 1.3; `compileSdk = 35`).
- All network and media codec work runs on dedicated background threads / `Dispatchers.IO` — never on the Android Main Thread.
- Always release `MediaCodec`, `VirtualDisplay`, `MediaProjection`, `AudioRecord`, `AudioTrack`, and `Socket` in `try/finally` or `AutoCloseable` lifecycle hooks.
- Support adaptive Light/Dark mode via `isSystemInDarkTheme()` in `Theme.kt`, and localize user-facing resources in `res/values/strings.xml` + `res/values-zh/strings.xml`.
- Display `BuildConfig.VERSION_NAME`, `BuildConfig.VERSION_CODE`, and `BuildConfig.BUILD_TAG` in the UI headers so installed APK freshness is immediately verifiable.
- **Android Controller Viewport & Input Invariants**:
  - Render remote video using an aspect-ratio-preserving `TextureView` inside a zoom/pan viewport (auto-landscape for landscape/Windows targets, immersive system bars hidden while connected) — never stretch landscape video onto a portrait surface.
  - Use a pure `View` + custom `BaseInputConnection` with a continuous shadow `SpannableStringBuilder` (never calling `setText()` or `InputMethodManager.restartInput()` after commits) so CJK/Pinyin IMEs (Sogou, vivo, Baidu, Gboard) flow with zero stutter and reliable Backspace.
  - Persist connected devices in `ConnectionHistoryStore` and surface them in the 3-tab navigation (`Connections` / `Discover` / `Host`).
- **Android Host Streaming & Accessibility Invariants**:
  - `HostService` MUST evict stale/duplicate sessions with the same `deviceId`, dispatch video frames via non-blocking `trySend` (evicting stale P-frames to preserve keyframes/CSD), and replay `ScreenEncoder`'s cached SPS/PPS + latest IDR keyframe immediately on client connect / `RequestKeyframe`.
  - While at least one remote controller is connected, `RemoteAccessibilityService` MUST suppress the local soft keyboard (`SoftKeyboardController.SHOW_MODE_HIDDEN`) to prevent OEM `FLAG_SECURE` black IME overlays, and restore `SHOW_MODE_AUTO` automatically when all controllers disconnect or `HostService` stops.
  - Never call `ACTION_SET_SELECTION` synchronously immediately after `ACTION_SET_TEXT` in `RemoteAccessibilityService`: Jetpack Compose `TextField`s recompose on the next frame, so synchronous selection updates revert edits. Always refresh nodes, maintain short-lived shadow text/cursor state for rapid consecutive edits, and only schedule mid-text cursor restoration asynchronously after recomposition.
- Every Android `RcProto` change MUST pass `gradlew testDebugUnitTest` against `protocol/golden/*.bin`.
- `apps/android-agent` MUST compile cleanly using only JDK 17 + `android.jar` + `d8` (no Gradle/NDK dependency required for the lightweight privileged DEX).

---

## 4.1 Versioning, SemVer Policy & Release Artifact Sync

- **Proactive Semantic Versioning (SemVer `MAJOR.MINOR.PATCH`)**:
  - AI agents and contributors **MUST proactively evaluate and bump the version** whenever completing user-facing fixes, feature milestones, or architecture upgrades — do NOT wait for the user to manually ask for a version bump:
    - **`PATCH` (`X.Y.Z` → `X.Y.(Z+1)`)**: bug fixes, stability/input/performance improvements, minor UI polish, or security patches with no breaking changes.
    - **`MINOR` (`X.Y.Z` → `X.(Y+1).0`)**: new user-facing features, major UX overhauls, new tabs/workflows, or backwards-compatible protocol/capability additions.
    - **`MAJOR` (`X.Y.Z` → `(X+1).0.0`)**: breaking wire protocol/storage changes or major commercial release milestones (e.g., `v1.0.0` GA).
  - For iterative Android debug builds within a task, monotonically increment `versionCode` even before tagging a release so installed APK freshness is always unambiguous.
- **Single Synchronized Version Across All Targets**:
  - Keep the semantic version synchronized across all 6 locations:
    - `Cargo.toml` (`[workspace.package].version`)
    - `apps/desktop/package.json` (`version`)
    - `apps/desktop/src-tauri/tauri.conf.json` (`version`)
    - `apps/desktop/vite.config.ts` (fallback `appVersion`)
    - `apps/android/app/build.gradle.kts` (`versionName` + monotonically incremented `versionCode`)
    - `apps/android-agent/src/com/lanremote/agent/AgentMain.java` (`AGENT_VERSION`)
- **Release Artifact Sync, Docs & Git Tags**:
  - Whenever desktop frontend assets (`apps/desktop/src`), icons (`apps/desktop/src-tauri/icons`), host crates (`rc-host-win`), or app versions change, rebuild **both** `apps/desktop` (`npm run build`) and the Windows release binary (`cargo build --release --bin rc-desktop`) so `target/release/rc-desktop.exe` embeds the latest assets, code, and version. Similarly rebuild `apps/android-agent/build.ps1` and `apps/android` (`gradlew testDebugUnitTest assembleDebug`) after Android changes.
  - Keep `README.md`, `README_EN.md`, and `docs/images/*` real-device screenshots synchronized whenever major UI or feature milestones land (never commit screenshots containing private data or AI-fabricated UI mockups).
  - For every `MINOR` or `MAJOR` release (or significant `PATCH` milestone), commit cleanly using Conventional Commits and create an **annotated Git tag** (`git tag -a vX.Y.Z -m "release: vX.Y.Z — <summary>"`) once all workspace checks pass.
  - Primary GitHub remote: `git@github.com:wavachao/lan-remote.git` (never push automatically unless explicitly requested by the user).

---

## 5. Git Workflow & Parallel Worktree Policy

1. **Branching Model**:
   - `main` is the clean integration branch. Never commit broken code to `main`.
   - Feature branches use `feat/<scope>`, fixes `fix/<scope>`, tests `test/<scope>`, docs `docs/<scope>`.
2. **Parallel Subagent Isolation**:
   - Parallel tasks MUST run in isolated Git worktrees under `.worktrees/<branch-name>`:
     ```powershell
     git worktree add -b feat/<name> .worktrees/<name> main
     ```
   - Subagents MUST only edit files within their assigned worktree and scope.
3. **Commit & Merge Strategy**:
   - Use **Conventional Commits**: `feat(proto): add file transfer frames`, `fix(win-host): handle DXGI access lost`.
   - Merge completed feature branches back to `main` using **explicit merge commits**:
     ```powershell
     git checkout main
     git merge --no-ff feat/<name> -m "merge: integrate feat/<name>"
     ```
   - Clean up merged worktrees (`git worktree remove .worktrees/<name>`).

---

## 6. Local Toolchain & Android Emulator Reference

Configure standard environment variables for Android and FFmpeg tooling (never hardcode personal machine paths in source, scripts, or docs):
- `ANDROID_HOME` / `ANDROID_SDK_ROOT`: Android SDK root (with API 35 `platforms/android-35`, `build-tools`, `platform-tools`, and `emulator`)
- `JAVA_HOME`: JDK 17+ installation
- `ANDROID_AVD_HOME` / `ANDROID_AVD_NAME` (optional): Android 15 `x86_64` AVD location and name
- `FFMPEG_DIR` (optional, or `ffmpeg`/`ffprobe` on `PATH`): directory containing `ffmpeg` and `ffprobe`
- Emulator helper script: `pwsh -File scripts/emu.ps1 <start|wait|stop|shot|tap|swipe|key|dump|log>`

---

## 7. Independent QA & Verification Contract

- Final verification MUST be performed by a **newly spawned QA subagent with a clean context** (no prior implementation conversation history).
- QA MUST verify:
  1. Static checks & unit tests across Rust, TypeScript/Tauri, Android App, and Android Agent.
  2. Cross-language binary golden vector parity (Rust ↔ Kotlin).
  3. Live Windows loopback (`rc-host-win` ↔ `rc-client`): H.264 stream + `ffprobe` validation + MP4 recording + input + audio + file transfer + clipboard + TLS/PIN.
  4. Real Android 15 emulator E2E tests across all control directions:
     - Windows → Android (Privileged ADB Agent)
     - Windows → Android (Standalone Android App)
     - Android → Windows (`10.0.2.2` to host `rc-host-win`)
     - Android → Android (Loopback / App ↔ Agent)
  5. Tauri v2 Desktop App build & runtime smoke check.
