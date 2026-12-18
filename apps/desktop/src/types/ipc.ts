/**
 * Strict TypeScript mirrors of all Rust `serde` structs and enums
 * from `rc-proto`, `rc-client`, `rc-discovery`, `rc-adb`, `rc-host-win`,
 * `rc-security`, and `rc-desktop`.
 */

export type Platform = "Unknown" | "Windows" | "Android" | "Linux" | "MacOs";
export type VideoCodec = "H264" | "H265";
export type ConnectionKind = "LanTls" | "Adb" | "PlainDirect";
export type TouchAction = "Down" | "Move" | "Up" | "Cancel";
export type MouseAction = "MoveAbs" | "MoveRel" | "ButtonDown" | "ButtonUp" | "Wheel";
export type MouseButton = "None" | "Left" | "Right" | "Middle" | "Back" | "Forward";
export type KeyAction = "Down" | "Up";

export type SystemActionType =
  | "Home"
  | "Back"
  | "Recents"
  | "Power"
  | "VolumeUp"
  | "VolumeDown"
  | "Notifications"
  | "ScreenOff"
  | "ScreenOn"
  | "Rotate"
  | "WinTaskView"
  | "WinShowDesktop"
  | "WinLock"
  | "Wake";

export const ROLE_FLAGS = {
  HOST: 1 << 0,
  CONTROLLER: 1 << 1,
  PRIVILEGED_AGENT: 1 << 2,
} as const;

export const CAPABILITIES = {
  VIDEO_H264: 1 << 0,
  VIDEO_H265: 1 << 1,
  AUDIO_PCM: 1 << 2,
  AUDIO_OPUS: 1 << 3,
  INPUT_TOUCH: 1 << 4,
  INPUT_MOUSE: 1 << 5,
  INPUT_KEY: 1 << 6,
  INPUT_TEXT: 1 << 7,
  SCREEN_OFF: 1 << 8,
  FILE_TRANSFER: 1 << 9,
  CLIPBOARD: 1 << 10,
  APK_INSTALL: 1 << 11,
} as const;

export const VIDEO_FLAGS = {
  KEYFRAME: 1 << 0,
  CODEC_CONFIG: 1 << 1,
} as const;

export const KEY_MODIFIERS = {
  SHIFT: 1 << 0,
  CTRL: 1 << 1,
  ALT: 1 << 2,
  META: 1 << 3,
} as const;

export const WS_PACKET_TYPE = {
  VIDEO: 0x01,
  AUDIO: 0x02,
  EVENT: 0x03,
} as const;

export interface StreamConfigMsg {
  codec: VideoCodec;
  width: number;
  height: number;
  fps: number;
  bitrate_kbps: number;
  audio_enabled: boolean;
  rotation_lock: number;
}

export interface DiscoveryBeacon {
  device_id: string;
  device_name: string;
  platform: string;
  role_flags: number;
  tcp_port: number;
  capabilities: number;
  cert_fingerprint: string;
}

export interface DiscoveredDevice {
  beacon: DiscoveryBeacon;
  ip: string;
  last_seen_ms: number;
}

export interface AdbDevice {
  serial: string;
  state: string;
  model: string | null;
  product: string | null;
  device_name: string | null;
  transport_id: string | null;
  is_wireless: boolean;
}

export interface SessionSummary {
  session_id: string;
  protocol_session_id: number;
  peer_device_id: string;
  peer_name: string;
  platform: Platform;
  capabilities: number;
  screen_width: number;
  screen_height: number;
  rotation: number;
  remote_addr: string;
  connection_kind: ConnectionKind;
  peer_fingerprint: string | null;
}

export interface SessionMetrics {
  rtt_ms: number;
  fps: number;
  video_bitrate_kbps: number;
  width: number;
  height: number;
  rotation: number;
  video_frames_received: number;
  audio_frames_received: number;
  bytes_sent: number;
  bytes_recv: number;
  dropped_video_frames: number;
  connected: boolean;
  recording: boolean;
}

export interface TouchEventMsg {
  action: TouchAction;
  pointer_id: number;
  x_norm: number;
  y_norm: number;
  pressure: number;
  screen_w: number;
  screen_h: number;
}

export interface MouseEventMsg {
  action: MouseAction;
  button: MouseButton;
  x: number;
  y: number;
  delta_x: number;
  delta_y: number;
}

export interface KeyEventMsg {
  action: KeyAction;
  key_code: number;
  modifiers: number;
  repeat: boolean;
}

export interface FileEntry {
  name: string;
  is_dir: boolean;
  size: number;
  modified_ms: number;
}

export interface ConnectedClientInfo {
  session_id: number;
  device_id: string;
  device_name: string;
  platform: Platform;
  peer_addr: string;
  connected_at_ms: number;
}

export interface LocalHostStatus {
  running: boolean;
  device_id: string | null;
  device_name: string | null;
  lan_ips: string[];
  port: number | null;
  pin: string | null;
  fingerprint: string | null;
  use_tls: boolean;
  file_root: string | null;
  connected_clients: ConnectedClientInfo[];
}

export interface TrustedPeer {
  device_id: string;
  device_name: string;
  fingerprint: string;
  session_token_hex: string;
  last_seen_ms: number;
}

export interface SavedDevice {
  id: string;
  name: string;
  host: string;
  port: number;
  pin: string | null;
  use_tls: boolean;
  peer_device_id: string | null;
  expected_fingerprint: string | null;
  is_privileged_agent: boolean;
  adb_endpoint: string | null;
  auto_connect: boolean;
  last_connected_ms: number;
}

export interface PersistentAgentDeployResult {
  device_id: string;
  device_name: string;
  device_ip: string;
  port: number;
  pid: number | null;
}

export interface DeployPersistentAgentRequest {
  serial: string;
  port?: number | null;
  pin?: string | null;
  auto_connect?: boolean | null;
}

export interface DeployPersistentAgentResponse {
  deploy: PersistentAgentDeployResult;
  pin: string;
  session: SessionSummary | null;
  connect_warning: string | null;
}

export interface AppProvisionResult {
  device_ip: string;
  port: number;
  installed_apk: boolean;
  accessibility_enabled: boolean;
  project_media_allowed: boolean;
  battery_whitelisted: boolean;
  warnings: string[];
}

export interface ProvisionAndroidAppRequest {
  serial: string;
  apk_path?: string | null;
  host_port?: number | null;
  host_pin?: string | null;
  enable_boot_autostart?: boolean | null;
}

export interface ProvisionAndroidAppResponse {
  result: AppProvisionResult;
  pin: string;
}

export interface ConnectLanRequest {
  host: string;
  port: number;
  pin?: string | null;
  use_tls: boolean;
  expected_fingerprint?: string | null;
  peer_device_id?: string | null;
  stream_config?: StreamConfigMsg | null;
}

export interface ConnectAdbRequest {
  serial: string;
  dex_path?: string | null;
  stream_config?: StreamConfigMsg | null;
}

export interface StartLocalHostRequest {
  port?: number | null;
  pin?: string | null;
  device_name?: string | null;
  use_tls?: boolean | null;
  enable_discovery?: boolean | null;
  file_root?: string | null;
}

export interface GroupActionResult {
  session_id: string;
  ok: boolean;
  error: string | null;
}

export interface SnapshotResult {
  path: string;
  width: number;
  height: number;
}

export interface RecordingResult {
  path: string;
}

export interface FileFilterSpec {
  name: string;
  pattern: string;
}

export interface PickFilesOptions {
  title?: string | null;
  initial_dir?: string | null;
  filters?: FileFilterSpec[];
  multiple?: boolean;
}

export interface PickFolderOptions {
  title?: string | null;
  initial_dir?: string | null;
}

export interface DefaultLocalPaths {
  downloads_dir: string;
  snapshots_dir: string;
  recordings_dir: string;
  host_file_root: string;
}

export interface LocalPathPrefs {
  downloadsDir: string;
  snapshotsDir: string;
  recordingsDir: string;
  hostFileRoot: string;
}

export interface ToastAction {
  label: string;
  onClick: () => void;
}

export type NotifyFn = (
  kind: "info" | "success" | "error",
  msg: string,
  action?: ToastAction,
) => void;

export interface DeviceStateEvent {
  type: "device_state";
  width: number;
  height: number;
  rotation: number;
  screen_on: boolean;
  battery_pct: number;
}

export interface TelemetryEvent {
  type: "telemetry";
  metrics: SessionMetrics;
}

export interface ClipboardEvent {
  type: "clipboard";
  origin_id: string;
  text: string;
}

export interface DisconnectedEvent {
  type: "disconnected";
  reason: string;
}

export type MediaWsEvent =
  | DeviceStateEvent
  | TelemetryEvent
  | ClipboardEvent
  | DisconnectedEvent;

export interface ParsedVideoPacket {
  codec: VideoCodec;
  flags: number;
  width: number;
  height: number;
  rotation: number;
  ptsUs: number;
  data: Uint8Array;
}

export interface ParsedAudioPacket {
  sampleRate: number;
  channels: number;
  data: Uint8Array;
}

export function parseVideoPacket(buf: ArrayBuffer): ParsedVideoPacket | null {
  if (buf.byteLength < 21) return null;
  const view = new DataView(buf);
  const codecByte = view.getUint8(1);
  const codec: VideoCodec = codecByte === 1 ? "H265" : "H264";
  const flags = view.getUint8(2);
  const width = view.getUint32(3, false);
  const height = view.getUint32(7, false);
  const rotation = view.getUint16(11, false);
  const ptsHi = view.getUint32(13, false);
  const ptsLo = view.getUint32(17, false);
  const ptsUs = ptsHi * 4294967296 + ptsLo;
  const data = new Uint8Array(buf, 21);
  return { codec, flags, width, height, rotation, ptsUs, data };
}

export function parseAudioPacket(buf: ArrayBuffer): ParsedAudioPacket | null {
  if (buf.byteLength < 6) return null;
  const view = new DataView(buf);
  const sampleRate = view.getUint32(1, false);
  const channels = view.getUint8(5);
  const data = new Uint8Array(buf, 6);
  return { sampleRate, channels, data };
}

const SPECIAL_WEB_CODE_TO_HID: Readonly<Record<string, number>> = {
  Numpad0: 0x27,
  Numpad1: 0x1e,
  Numpad2: 0x1f,
  Numpad3: 0x20,
  Numpad4: 0x21,
  Numpad5: 0x22,
  Numpad6: 0x23,
  Numpad7: 0x24,
  Numpad8: 0x25,
  Numpad9: 0x26,
  NumpadDecimal: 0x37,
  NumpadSubtract: 0x2d,
  NumpadDivide: 0x38,
  Enter: 0x28,
  NumpadEnter: 0x28,
  Escape: 0x29,
  Backspace: 0x2a,
  Tab: 0x2b,
  Space: 0x2c,
  Minus: 0x2d,
  Equal: 0x2e,
  BracketLeft: 0x2f,
  BracketRight: 0x30,
  Backslash: 0x31,
  Semicolon: 0x33,
  Quote: 0x34,
  Backquote: 0x35,
  Comma: 0x36,
  Period: 0x37,
  Slash: 0x38,
  CapsLock: 0x39,
  Home: 0x4a,
  PageUp: 0x4b,
  Delete: 0x4c,
  End: 0x4d,
  PageDown: 0x4e,
  ArrowRight: 0x4f,
  ArrowLeft: 0x50,
  ArrowDown: 0x51,
  ArrowUp: 0x52,
  ControlLeft: 0xe0,
  ShiftLeft: 0xe1,
  AltLeft: 0xe2,
  MetaLeft: 0xe3,
  ControlRight: 0xe4,
  ShiftRight: 0xe5,
  AltRight: 0xe6,
  MetaRight: 0xe7,
};

/**
 * Convert browser `KeyboardEvent.code` to standardized USB HID Usage Page 0x07 code
 * matching `crates/rc-proto/src/keycode.rs`.
 */
export function webCodeToHid(code: string): number | null {
  if (code.startsWith("Key") && code.length === 4) {
    const ch = code.charCodeAt(3);
    if (ch >= 65 && ch <= 90) {
      return 0x04 + (ch - 65);
    }
  }
  if (code.startsWith("Digit") && code.length === 6) {
    const ch = code.charCodeAt(5);
    if (ch >= 49 && ch <= 57) {
      return 0x1e + (ch - 49);
    }
    if (ch === 48) {
      return 0x27;
    }
  }
  if (code.startsWith("F")) {
    const n = Number(code.slice(1));
    if (Number.isInteger(n) && n >= 1 && n <= 12) {
      return 0x3a + (n - 1);
    }
  }
  const mapped = SPECIAL_WEB_CODE_TO_HID[code];
  return mapped !== undefined ? mapped : null;
}

export function extractKeyModifiers(e: KeyboardEvent | React.KeyboardEvent): number {
  let mods = 0;
  if (e.shiftKey) mods |= KEY_MODIFIERS.SHIFT;
  if (e.ctrlKey) mods |= KEY_MODIFIERS.CTRL;
  if (e.altKey) mods |= KEY_MODIFIERS.ALT;
  if (e.metaKey) mods |= KEY_MODIFIERS.META;
  return mods;
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

export function defaultStreamConfig(): StreamConfigMsg {
  return {
    codec: "H264",
    width: 1920,
    height: 1080,
    fps: 60,
    bitrate_kbps: 12000,
    audio_enabled: true,
    rotation_lock: 0,
  };
}
