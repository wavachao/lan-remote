# Testing & Verification Guide

All releases and milestone completions MUST pass verification executed by an **independent QA subagent with a clean context**.

## 1. Automated Static & Unit Gates

```powershell
pwsh -File scripts\verify-all.ps1
```

Checks performed:
1. `cargo fmt --all -- --check`
2. `cargo clippy --workspace --all-targets -- -D warnings`
3. `cargo test --workspace` (includes protocol round-trip, golden vector parity, TLS 1.3 + PIN + TOFU security tests, 4-level priority queue non-blocking tests, discovery tests, file/clipboard tests)
4. `apps/desktop`: `npm run typecheck` & `npm run build` + `cargo check` for `src-tauri`
5. `apps/android-agent`: pure-SDK DEX compilation (`javac` + `d8`)
6. `apps/android`: `gradlew testDebugUnitTest assembleDebug` (includes `RcProtoGoldenTest` verifying exact byte parity against `protocol/golden/*.bin`)

## 2. Live Windows Loopback Verification

Using `rc-cli`:
- Launch `rc-host-win` on loopback with TLS 1.3 + known PIN.
- Connect via `rc-cli` Controller:
  - Reject wrong PIN; accept correct PIN; reconnect via TOFU `session_token`.
  - Capture >= 15 H.264 frames, decode with `openh264` to verify non-blank RGB pixels, remux to `.mp4` via `ffmpeg` (from `FFMPEG_DIR` or `PATH`), verify stream with `ffprobe`.
  - Verify `Ping`/`Pong` RTT, `ClipboardSync` round-trip, `FileList` + chunked upload/download with SHA-256 verification, and `AudioFrame` pipeline.
  - Verify concurrent multi-session + group control broadcast.

## 3. Real Android 15 Emulator E2E Matrix

Boot emulator with:
```powershell
pwsh -File scripts\emu.ps1 start
pwsh -File scripts\emu.ps1 wait
```

Verify all 4 control directions:
1. **Windows → Android (Privileged ADB Agent)**:
   - Push & launch `android-agent.dex` via `rc-adb` / `rc-cli`.
   - Receive real H.264 frames from Android screen, decode PNG snapshot, verify `ffprobe`.
   - Inject tap, swipe, Home/Back, UTF-8 text, ScreenOff/Wake; verify emulator state change.
   - Verify file upload/download, clipboard sync, and APK install.
2. **Windows → Android (Standalone App Host)**:
   - Install `apps/android` Debug APK; grant Accessibility/Permissions via ADB for automated E2E.
   - Connect via TLS 1.3 + PIN over port forward; verify live video stream, touch/key injection, file transfer, clipboard.
3. **Android → Windows**:
   - Start `rc-host-win` on host PC; launch `apps/android` Controller on emulator connecting to `10.0.2.2:<port>` over TLS 1.3 + PIN.
   - Capture emulator screenshot confirming live Windows desktop rendered on Android `SurfaceView`, and inject touch/mouse/key back to Windows host.
4. **Android → Android**:
   - Connect Android App Controller to Android Host (`127.0.0.1`) on the emulator; verify live video & input round-trip.

## 4. Tauri v2 Desktop App Smoke Verification

- Build and launch Tauri v2 desktop app (`apps/desktop`).
- Verify local Windows Host toggle, ADB device detection (`emulator-5554`), LAN discovery list, WebCodecs stream rendering, and clean process termination.
