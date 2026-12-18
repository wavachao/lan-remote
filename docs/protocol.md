# Wire Protocol Specification (`rc-proto` v1)

**Single Source of Truth**: This document + `crates/rc-proto`. All Rust, Kotlin (`apps/android`), and Java (`apps/android-agent`) implementations MUST match byte-for-byte and pass `protocol/golden/*.bin`.

## 1. Transport & Primitive Encoding

- **Byte Order**: Network byte order (**Big-Endian**) for all multi-byte integers and IEEE-754 floats.
- **Strings (`str`)**: `[u32 byte_len][UTF-8 bytes]`.
- **Byte Blobs (`bytes`)**: `[u32 byte_len][raw bytes]`.
- **Fixed Arrays**: Raw `N` bytes with no length prefix (e.g., `[u8; 32]` for nonces / SHA-256 digests).
- **Booleans (`bool`)**: `u8` (`0x00` = false, `0x01` = true; any other value is a protocol error).

## 2. Frame Envelope (14-Byte Fixed Header)

Every message on the wire uses this 14-byte header followed by `payload_len` bytes:

| Offset | Size | Field | Description |
| --- | --- | --- | --- |
| 0 | 2 | `magic` | ASCII `"RC"` (`0x52, 0x43`) |
| 2 | 1 | `version` | Protocol version (`1`) |
| 3 | 1 | `flags` | Bit flags (reserved `0` in v1; bit0 = compressed) |
| 4 | 1 | `priority` | `0`=P0 RealtimeInput, `1`=P1 Audio/Clipboard, `2`=P2 Video, `3`=P3 BulkFile |
| 5 | 1 | `msg_type` | Message type ID (table below) |
| 6 | 4 | `seq` | Monotonic per-connection sequence number (`u32`) |
| 10 | 4 | `payload_len` | Payload length in bytes (`<= 16 MiB = 16_777_216`) |
| 14 | `payload_len` | `payload` | Message-specific big-endian encoded body |

## 3. Enumerations & Bitmasks

- **Platform (`u8`)**: `0` = Unknown, `1` = Windows, `2` = Android, `3` = Linux, `4` = macOS.
- **RoleFlags (`u8`)**: bit0 (`0x01`) = Host, bit1 (`0x02`) = Controller, bit2 (`0x04`) = PrivilegedAgent.
- **Capabilities (`u32`)**:
  - `1 << 0` (`0x0001`): `VIDEO_H264`
  - `1 << 1` (`0x0002`): `VIDEO_H265`
  - `1 << 2` (`0x0004`): `AUDIO_PCM`
  - `1 << 3` (`0x0008`): `AUDIO_OPUS`
  - `1 << 4` (`0x0010`): `INPUT_TOUCH`
  - `1 << 5` (`0x0020`): `INPUT_MOUSE`
  - `1 << 6` (`0x0040`): `INPUT_KEY`
  - `1 << 7` (`0x0080`): `INPUT_TEXT`
  - `1 << 8` (`0x0100`): `SCREEN_OFF`
  - `1 << 9` (`0x0200`): `FILE_TRANSFER`
  - `1 << 10` (`0x0400`): `CLIPBOARD`
  - `1 << 11` (`0x0800`): `APK_INSTALL`
- **VideoCodec (`u8`)**: `0` = H264 (Annex-B), `1` = H265/HEVC (Annex-B).
- **AudioCodec (`u8`)**: `0` = PCM_S16LE, `1` = OPUS, `2` = AAC_RAW.
- **TouchAction (`u8`)**: `0` = Down, `1` = Move, `2` = Up, `3` = Cancel.
- **MouseAction (`u8`)**: `0` = MoveAbs (`x,y` normalized `0..1`), `1` = MoveRel (`delta_x,delta_y`), `2` = ButtonDown, `3` = ButtonUp, `4` = Wheel (`delta_x,delta_y`).
- **MouseButton (`u8`)**: `0` = None, `1` = Left, `2` = Right, `3` = Middle, `4` = Back, `5` = Forward.
- **KeyAction (`u8`)**: `0` = Down, `1` = Up.
- **KeyModifiers (`u16`)**: bit0 = Shift, bit1 = Ctrl, bit2 = Alt, bit3 = Meta/Win.
- **SystemActionType (`u8`)**: `0`=Home, `1`=Back, `2`=Recents, `3`=Power, `4`=VolumeUp, `5`=VolumeDown, `6`=Notifications, `7`=ScreenOff, `8`=ScreenOn, `9`=Rotate, `10`=WinTaskView, `11`=WinShowDesktop, `12`=WinLock, `13`=Wake.
- **FileDirection (`u8`)**: `0` = Upload (Controller→Host), `1` = Download (Host→Controller), `2` = ApkInstall (Controller→Android Host).
- **FileOpType (`u8`)**: `0` = MkDir, `1` = Delete, `2` = InstallApk.

## 4. Message Types & Payloads

### Control & Auth (`0x01..0x0A`, Priority `P0`)

| Type | Name | Payload Fields (in exact order) |
| --- | --- | --- |
| `0x01` | `Hello` | `protocol_version: u8`, `device_id: str`, `device_name: str`, `platform: u8`, `role_flags: u8`, `capabilities: u32`, `screen_width: u32`, `screen_height: u32`, `rotation: u16`, `cert_fingerprint: str` |
| `0x02` | `AuthChallenge` | `nonce: [u8; 32]`, `require_pin: bool` |
| `0x03` | `AuthResponse` | `auth_mode: u8` (`0`=PIN, `1`=SessionToken, `2`=AdbToken), `hmac_sha256: [u8; 32]`, `client_device_id: str`, `client_name: str` |
| `0x04` | `AuthResult` | `accepted: bool`, `reason: str`, `session_id: u64`, `granted_capabilities: u32`, `session_token: [u8; 32]` |
| `0x05` | `Ping` | `client_timestamp_us: u64` |
| `0x06` | `Pong` | `client_timestamp_us: u64`, `server_timestamp_us: u64` |
| `0x07` | `StreamConfig` | `codec: u8`, `width: u32`, `height: u32`, `fps: u16`, `bitrate_kbps: u32`, `audio_enabled: bool`, `rotation_lock: u8` |
| `0x08` | `RequestKeyframe` | `reason: u8` |
| `0x09` | `DeviceState` | `width: u32`, `height: u32`, `rotation: u16`, `screen_on: bool`, `battery_pct: u8` |
| `0x0A` | `Disconnect` | `code: u16`, `reason: str` |

### Media (`0x10..0x11`)

| Type | Name | Priority | Payload Fields |
| --- | --- | --- | --- |
| `0x10` | `VideoFrame` | `P2` | `codec: u8`, `frame_flags: u8` (bit0=keyframe, bit1=codec_config), `pts_us: u64`, `width: u32`, `height: u32`, `rotation: u16`, `data: bytes` |
| `0x11` | `AudioFrame` | `P1` | `codec: u8`, `sample_rate: u32`, `channels: u8`, `pts_us: u64`, `data: bytes` |

### Input Control (`0x20..0x24`, Priority `P0`)

| Type | Name | Payload Fields |
| --- | --- | --- |
| `0x20` | `TouchEvent` | `action: u8`, `pointer_id: u32`, `x_norm: f32`, `y_norm: f32`, `pressure: f32`, `screen_w: u32`, `screen_h: u32` |
| `0x21` | `MouseEvent` | `action: u8`, `button: u8`, `x: f32`, `y: f32`, `delta_x: i32`, `delta_y: i32` |
| `0x22` | `KeyEvent` | `action: u8`, `key_code: u32`, `modifiers: u16`, `repeat: bool` |
| `0x23` | `TextInput` | `text: str` |
| `0x24` | `SystemAction` | `action: u8` |

### Clipboard (`0x30`, Priority `P1`)

| Type | Name | Payload Fields |
| --- | --- | --- |
| `0x30` | `ClipboardSync` | `origin_id: str`, `content_hash: [u8; 32]`, `text: str` |

### File Transfer & APK Install (`0x40..0x47`, Priority `P3`)

| Type | Name | Payload Fields |
| --- | --- | --- |
| `0x40` | `FileListReq` | `req_id: u32`, `path: str` |
| `0x41` | `FileListResp` | `req_id: u32`, `ok: bool`, `error: str`, `count: u32`, repeated `count` times: (`name: str`, `is_dir: bool`, `size: u64`, `modified_ms: u64`) |
| `0x42` | `FileTransferInit` | `transfer_id: u64`, `direction: u8`, `remote_path: str`, `total_size: u64`, `offset: u64`, `sha256: [u8; 32]` |
| `0x43` | `FileTransferAck` | `transfer_id: u64`, `accepted: bool`, `resume_offset: u64`, `error: str` |
| `0x44` | `FileTransferChunk` | `transfer_id: u64`, `offset: u64`, `is_last: bool`, `data: bytes` |
| `0x45` | `FileTransferDone` | `transfer_id: u64`, `ok: bool`, `sha256: [u8; 32]`, `error: str` |
| `0x46` | `FileOpReq` | `req_id: u32`, `op: u8`, `path: str` |
| `0x47` | `FileOpResp` | `req_id: u32`, `ok: bool`, `error: str` |

## 5. Standardized Key Codes (`KeyEvent.key_code`)

`key_code` uses **USB HID Usage Page 0x07 (Keyboard/Keypad)** codes (`0x04..0xE7`) so Windows Virtual Keys, Web `KeyboardEvent.code`, and Android `KeyEvent.KEYCODE_*` all map bijectively through a single compact table in `rc-proto` and Android `KeyCodeMap`.

## 6. Handshake & Auth State Machine

1. TLS 1.3 connection established (or local ADB-forwarded TCP for ADB mode).
2. Both peers immediately send `Hello`.
3. Host validates `protocol_version == 1`, generates random 32-byte `nonce`, sends `AuthChallenge`.
4. Controller computes `HMAC-SHA256(key, nonce)` using:
   - `auth_mode = 0`: `key = pin.as_bytes()`
   - `auth_mode = 1`: `key = stored_session_token` (32 bytes)
   - `auth_mode = 2`: `key = adb_launch_token.as_bytes()`
   and sends `AuthResponse`.
5. Host verifies HMAC in constant time and replies with `AuthResult`. If `accepted == false`, Host closes the connection.
6. Controller sends `StreamConfig`; Host begins emitting `VideoFrame` (starting with codec config SPS/PPS + IDR keyframe) and `AudioFrame` (if `audio_enabled`), while accepting `P0..P3` messages concurrently.

## 7. LAN Discovery Beacon (UDP Port `29876`)

UTF-8 JSON payload prefixed with 4-byte ASCII magic `"RCD1"` (`0x52 0x43 0x44 0x31`):
```json
{
  "device_id": "win-a1b2c3d4",
  "device_name": "DESKTOP-WORK",
  "platform": "windows",
  "role_flags": 3,
  "tcp_port": 29877,
  "capabilities": 4095,
  "cert_fingerprint": "AA:BB:..."
}
```
