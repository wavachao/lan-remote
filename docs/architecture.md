# System Architecture

## 1. Design Principles

1. **Symmetric Peer Architecture**: Every device runs the same binary protocol (`rc-proto`) over TLS 1.3 and can act as a **Host** (streaming screen/audio & executing remote input/file/clipboard requests) and/or a **Controller** (receiving media & sending input/file/clipboard commands).
2. **Low-Latency First (4-Level Priority Queue)**:
   - `P0 (RealtimeInput)`: Touch, Mouse, Key, TextInput, SystemAction, Auth, Ping/Pong, Control. Always dequeued first.
   - `P1 (RealtimeAudioClipboard)`: AudioFrame, ClipboardSync.
   - `P2 (VideoStream)`: VideoFrame. Bounded queue; under congestion, queued non-keyframe (`P`-frame) packets are dropped and a `RequestKeyframe` is emitted rather than stalling interactive control.
   - `P3 (BulkFile)`: FileTransferInit/Ack/Chunk/Done, FileList, FileOp. Chunked to 64 KiB and yielded whenever P0/P1/P2 has pending frames.
3. **Platform-Native Performance**:
   - **Windows Host (`rc-host-win`)**: DXGI Desktop Duplication (`IDXGIOutputDuplication`) with automatic GDI fallback -> Hardware Media Foundation H.264/HEVC MFT (tapping NVENC/QSV/AMF) with OpenH264 software fallback -> WASAPI Loopback audio -> Win32 `SendInput` (absolute touch, relative trackpad, scancodes, `KEYEVENTF_UNICODE`).
   - **Windows Desktop Controller (`apps/desktop`, Tauri v2)**: Rust `rc-client` manages TLS sessions, ADB devices, LAN discovery, group control, and local `.mp4` FFmpeg remuxing; streams raw H.264/H.265 Access Units over a local high-speed binary WebSocket to WebView2's native GPU-accelerated **WebCodecs `VideoDecoder`** + `<canvas>`, and audio frames to Web Audio API.
   - **Android Standalone App (`apps/android`)**: Kotlin + Jetpack Compose implementing both Host (`MediaProjection` + `MediaCodec` + `AccessibilityService` + `AudioPlaybackCapture` + file/clipboard) and Controller (`MediaCodec` direct to `SurfaceView` + `AudioTrack` + dual Direct-Touch / Virtual-Trackpad Windows control mode).
   - **Android Privileged Agent (`apps/android-agent`)**: Lightweight pure-SDK DEX launched via ADB `app_process`, accessing hidden/system Android APIs (`SurfaceControl`/VirtualDisplay, `MediaCodec`, `InputManager`, true screen-off power mode, `IClipboard`, internal audio) while speaking the exact same `rc-proto` wire protocol.

## 2. Threading & Concurrency Model

- **Tokio Async Runtime**: Handles TLS sockets, frame I/O, priority scheduling, discovery UDP sockets, Tauri IPC, and session registry.
- **Dedicated OS Capture/Encode Threads**: DXGI Desktop Duplication, H.264 encoding, and WASAPI audio capture run on dedicated OS threads communicating with the Tokio transport via bounded channels so runtime worker threads never block.
- **Session Isolation**: Each remote device connection owns an independent `SessionHandle` registered in `SessionManager`. Group Control fans out normalized input messages concurrently across selected session IDs without holding global locks across `.await` points.

## 3. Security Model

- Each device generates and persists an ECDSA P-256 self-signed X.509 certificate (`rc-security`).
- Transport uses **TLS 1.3** (`tokio-rustls` on Rust, `SSLContext("TLSv1.3")` on Android).
- Authentication combines:
  1. **TOFU (Trust-On-First-Use) Certificate Fingerprint**: SHA-256 digest of peer DER cert pinned on acceptance; fingerprint mismatch triggers an immediate disconnect & alert.
  2. **6-Digit Rotating PIN (HMAC-SHA256 Challenge-Response)**: Host sends a 32-byte random nonce (`AuthChallenge`); Controller replies with `HMAC-SHA256(key = pin_utf8_or_session_token, msg = nonce)`. Previously paired trusted peers may reconnect with their stored 32-byte `session_token` without re-entering the PIN.
- For ADB-forwarded loopback sessions (`127.0.0.1` over USB/Wireless ADB), the ADB channel itself is pre-authenticated via ADB RSA keys, and the agent still uses a per-launch random one-time session token passed by `rc-adb` over the command line.
