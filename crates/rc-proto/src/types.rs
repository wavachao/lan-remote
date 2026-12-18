use bytes::Bytes;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::error::ProtoError;

pub const FRAME_MAGIC: [u8; 2] = *b"RC";
pub const PROTOCOL_VERSION: u8 = 1;
pub const FRAME_HEADER_LEN: usize = 14;
pub const MAX_PAYLOAD_LEN: usize = 16 * 1024 * 1024; // 16 MiB
pub const DISCOVERY_MAGIC: [u8; 4] = *b"RCD1";
pub const DEFAULT_DISCOVERY_PORT: u16 = 29876;
pub const DEFAULT_TCP_PORT: u16 = 29877;
pub const FILE_CHUNK_SIZE: usize = 64 * 1024; // 64 KiB

/// Capability bitmask constants matching `docs/protocol.md`.
pub mod capabilities {
    pub const VIDEO_H264: u32 = 1 << 0;
    pub const VIDEO_H265: u32 = 1 << 1;
    pub const AUDIO_PCM: u32 = 1 << 2;
    pub const AUDIO_OPUS: u32 = 1 << 3;
    pub const INPUT_TOUCH: u32 = 1 << 4;
    pub const INPUT_MOUSE: u32 = 1 << 5;
    pub const INPUT_KEY: u32 = 1 << 6;
    pub const INPUT_TEXT: u32 = 1 << 7;
    pub const SCREEN_OFF: u32 = 1 << 8;
    pub const FILE_TRANSFER: u32 = 1 << 9;
    pub const CLIPBOARD: u32 = 1 << 10;
    pub const APK_INSTALL: u32 = 1 << 11;

    pub const ALL_WINDOWS_HOST: u32 = VIDEO_H264
        | AUDIO_PCM
        | INPUT_TOUCH
        | INPUT_MOUSE
        | INPUT_KEY
        | INPUT_TEXT
        | FILE_TRANSFER
        | CLIPBOARD;

    pub const ALL_ANDROID_APP_HOST: u32 =
        VIDEO_H264 | AUDIO_PCM | INPUT_TOUCH | INPUT_KEY | INPUT_TEXT | FILE_TRANSFER | CLIPBOARD;

    pub const ALL_ANDROID_AGENT_HOST: u32 = VIDEO_H264
        | VIDEO_H265
        | AUDIO_PCM
        | INPUT_TOUCH
        | INPUT_KEY
        | INPUT_TEXT
        | SCREEN_OFF
        | FILE_TRANSFER
        | CLIPBOARD
        | APK_INSTALL;
}

/// Role flag bits matching `docs/protocol.md`.
pub mod role_flags {
    pub const HOST: u8 = 1 << 0;
    pub const CONTROLLER: u8 = 1 << 1;
    pub const PRIVILEGED_AGENT: u8 = 1 << 2;
}

/// VideoFrame `frame_flags` bits.
pub mod video_flags {
    pub const KEYFRAME: u8 = 1 << 0;
    pub const CODEC_CONFIG: u8 = 1 << 1;
}

/// Keyboard modifier bits.
pub mod key_modifiers {
    pub const SHIFT: u16 = 1 << 0;
    pub const CTRL: u16 = 1 << 1;
    pub const ALT: u16 = 1 << 2;
    pub const META: u16 = 1 << 3;
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum Priority {
    /// Touch, Mouse, Key, Text, SystemAction, Auth, Ping/Pong, Control.
    RealtimeInput = 0,
    /// Audio frames and clipboard sync.
    RealtimeAudioClipboard = 1,
    /// Video stream frames (droppable non-keyframes on congestion).
    VideoStream = 2,
    /// Bulk file transfer and directory operations.
    BulkFile = 3,
}

impl TryFrom<u8> for Priority {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::RealtimeInput),
            1 => Ok(Self::RealtimeAudioClipboard),
            2 => Ok(Self::VideoStream),
            3 => Ok(Self::BulkFile),
            _ => Err(ProtoError::InvalidPriority(v)),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum Platform {
    Unknown = 0,
    Windows = 1,
    Android = 2,
    Linux = 3,
    MacOs = 4,
}

impl TryFrom<u8> for Platform {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::Unknown),
            1 => Ok(Self::Windows),
            2 => Ok(Self::Android),
            3 => Ok(Self::Linux),
            4 => Ok(Self::MacOs),
            _ => Err(ProtoError::InvalidEnum {
                kind: "Platform",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum AuthMode {
    Pin = 0,
    SessionToken = 1,
    AdbToken = 2,
}

impl TryFrom<u8> for AuthMode {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::Pin),
            1 => Ok(Self::SessionToken),
            2 => Ok(Self::AdbToken),
            _ => Err(ProtoError::InvalidEnum {
                kind: "AuthMode",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum VideoCodec {
    H264 = 0,
    H265 = 1,
}

impl TryFrom<u8> for VideoCodec {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::H264),
            1 => Ok(Self::H265),
            _ => Err(ProtoError::InvalidEnum {
                kind: "VideoCodec",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum AudioCodec {
    PcmS16Le = 0,
    Opus = 1,
    AacRaw = 2,
}

impl TryFrom<u8> for AudioCodec {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::PcmS16Le),
            1 => Ok(Self::Opus),
            2 => Ok(Self::AacRaw),
            _ => Err(ProtoError::InvalidEnum {
                kind: "AudioCodec",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum TouchAction {
    Down = 0,
    Move = 1,
    Up = 2,
    Cancel = 3,
}

impl TryFrom<u8> for TouchAction {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::Down),
            1 => Ok(Self::Move),
            2 => Ok(Self::Up),
            3 => Ok(Self::Cancel),
            _ => Err(ProtoError::InvalidEnum {
                kind: "TouchAction",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum MouseAction {
    MoveAbs = 0,
    MoveRel = 1,
    ButtonDown = 2,
    ButtonUp = 3,
    Wheel = 4,
}

impl TryFrom<u8> for MouseAction {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::MoveAbs),
            1 => Ok(Self::MoveRel),
            2 => Ok(Self::ButtonDown),
            3 => Ok(Self::ButtonUp),
            4 => Ok(Self::Wheel),
            _ => Err(ProtoError::InvalidEnum {
                kind: "MouseAction",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum MouseButton {
    None = 0,
    Left = 1,
    Right = 2,
    Middle = 3,
    Back = 4,
    Forward = 5,
}

impl TryFrom<u8> for MouseButton {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::None),
            1 => Ok(Self::Left),
            2 => Ok(Self::Right),
            3 => Ok(Self::Middle),
            4 => Ok(Self::Back),
            5 => Ok(Self::Forward),
            _ => Err(ProtoError::InvalidEnum {
                kind: "MouseButton",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum KeyAction {
    Down = 0,
    Up = 1,
}

impl TryFrom<u8> for KeyAction {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::Down),
            1 => Ok(Self::Up),
            _ => Err(ProtoError::InvalidEnum {
                kind: "KeyAction",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum SystemActionType {
    Home = 0,
    Back = 1,
    Recents = 2,
    Power = 3,
    VolumeUp = 4,
    VolumeDown = 5,
    Notifications = 6,
    ScreenOff = 7,
    ScreenOn = 8,
    Rotate = 9,
    WinTaskView = 10,
    WinShowDesktop = 11,
    WinLock = 12,
    Wake = 13,
}

impl TryFrom<u8> for SystemActionType {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::Home),
            1 => Ok(Self::Back),
            2 => Ok(Self::Recents),
            3 => Ok(Self::Power),
            4 => Ok(Self::VolumeUp),
            5 => Ok(Self::VolumeDown),
            6 => Ok(Self::Notifications),
            7 => Ok(Self::ScreenOff),
            8 => Ok(Self::ScreenOn),
            9 => Ok(Self::Rotate),
            10 => Ok(Self::WinTaskView),
            11 => Ok(Self::WinShowDesktop),
            12 => Ok(Self::WinLock),
            13 => Ok(Self::Wake),
            _ => Err(ProtoError::InvalidEnum {
                kind: "SystemActionType",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum FileDirection {
    Upload = 0,
    Download = 1,
    ApkInstall = 2,
}

impl TryFrom<u8> for FileDirection {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::Upload),
            1 => Ok(Self::Download),
            2 => Ok(Self::ApkInstall),
            _ => Err(ProtoError::InvalidEnum {
                kind: "FileDirection",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[repr(u8)]
pub enum FileOpType {
    MkDir = 0,
    Delete = 1,
    InstallApk = 2,
}

impl TryFrom<u8> for FileOpType {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0 => Ok(Self::MkDir),
            1 => Ok(Self::Delete),
            2 => Ok(Self::InstallApk),
            _ => Err(ProtoError::InvalidEnum {
                kind: "FileOpType",
                value: v,
            }),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum MessageType {
    Hello = 0x01,
    AuthChallenge = 0x02,
    AuthResponse = 0x03,
    AuthResult = 0x04,
    Ping = 0x05,
    Pong = 0x06,
    StreamConfig = 0x07,
    RequestKeyframe = 0x08,
    DeviceState = 0x09,
    Disconnect = 0x0A,
    VideoFrame = 0x10,
    AudioFrame = 0x11,
    TouchEvent = 0x20,
    MouseEvent = 0x21,
    KeyEvent = 0x22,
    TextInput = 0x23,
    SystemAction = 0x24,
    ClipboardSync = 0x30,
    FileListReq = 0x40,
    FileListResp = 0x41,
    FileTransferInit = 0x42,
    FileTransferAck = 0x43,
    FileTransferChunk = 0x44,
    FileTransferDone = 0x45,
    FileOpReq = 0x46,
    FileOpResp = 0x47,
}

impl TryFrom<u8> for MessageType {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, Self::Error> {
        match v {
            0x01 => Ok(Self::Hello),
            0x02 => Ok(Self::AuthChallenge),
            0x03 => Ok(Self::AuthResponse),
            0x04 => Ok(Self::AuthResult),
            0x05 => Ok(Self::Ping),
            0x06 => Ok(Self::Pong),
            0x07 => Ok(Self::StreamConfig),
            0x08 => Ok(Self::RequestKeyframe),
            0x09 => Ok(Self::DeviceState),
            0x0A => Ok(Self::Disconnect),
            0x10 => Ok(Self::VideoFrame),
            0x11 => Ok(Self::AudioFrame),
            0x20 => Ok(Self::TouchEvent),
            0x21 => Ok(Self::MouseEvent),
            0x22 => Ok(Self::KeyEvent),
            0x23 => Ok(Self::TextInput),
            0x24 => Ok(Self::SystemAction),
            0x30 => Ok(Self::ClipboardSync),
            0x40 => Ok(Self::FileListReq),
            0x41 => Ok(Self::FileListResp),
            0x42 => Ok(Self::FileTransferInit),
            0x43 => Ok(Self::FileTransferAck),
            0x44 => Ok(Self::FileTransferChunk),
            0x45 => Ok(Self::FileTransferDone),
            0x46 => Ok(Self::FileOpReq),
            0x47 => Ok(Self::FileOpResp),
            _ => Err(ProtoError::UnknownMessageType(v)),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FrameHeader {
    pub version: u8,
    pub flags: u8,
    pub priority: Priority,
    pub msg_type: MessageType,
    pub seq: u32,
    pub payload_len: u32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Frame {
    pub seq: u32,
    pub flags: u8,
    pub message: Message,
}

impl Frame {
    pub fn new(seq: u32, message: Message) -> Self {
        Self {
            seq,
            flags: 0,
            message,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct FileEntry {
    pub name: String,
    pub is_dir: bool,
    pub size: u64,
    pub modified_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct HelloMsg {
    pub protocol_version: u8,
    pub device_id: String,
    pub device_name: String,
    pub platform: Platform,
    pub role_flags: u8,
    pub capabilities: u32,
    pub screen_width: u32,
    pub screen_height: u32,
    pub rotation: u16,
    pub cert_fingerprint: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthChallengeMsg {
    pub nonce: [u8; 32],
    pub require_pin: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthResponseMsg {
    pub auth_mode: AuthMode,
    pub hmac_sha256: [u8; 32],
    pub client_device_id: String,
    pub client_name: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AuthResultMsg {
    pub accepted: bool,
    pub reason: String,
    pub session_id: u64,
    pub granted_capabilities: u32,
    pub session_token: [u8; 32],
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PingMsg {
    pub client_timestamp_us: u64,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PongMsg {
    pub client_timestamp_us: u64,
    pub server_timestamp_us: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct StreamConfigMsg {
    pub codec: VideoCodec,
    pub width: u32,
    pub height: u32,
    pub fps: u16,
    pub bitrate_kbps: u32,
    pub audio_enabled: bool,
    pub rotation_lock: u8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RequestKeyframeMsg {
    pub reason: u8,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DeviceStateMsg {
    pub width: u32,
    pub height: u32,
    pub rotation: u16,
    pub screen_on: bool,
    pub battery_pct: u8,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DisconnectMsg {
    pub code: u16,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VideoFrameMsg {
    pub codec: VideoCodec,
    pub frame_flags: u8,
    pub pts_us: u64,
    pub width: u32,
    pub height: u32,
    pub rotation: u16,
    pub data: Bytes,
}

impl VideoFrameMsg {
    pub fn is_keyframe(&self) -> bool {
        (self.frame_flags & video_flags::KEYFRAME) != 0
    }

    pub fn is_codec_config(&self) -> bool {
        (self.frame_flags & video_flags::CODEC_CONFIG) != 0
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioFrameMsg {
    pub codec: AudioCodec,
    pub sample_rate: u32,
    pub channels: u8,
    pub pts_us: u64,
    pub data: Bytes,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TouchEventMsg {
    pub action: TouchAction,
    pub pointer_id: u32,
    pub x_norm: f32,
    pub y_norm: f32,
    pub pressure: f32,
    pub screen_w: u32,
    pub screen_h: u32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MouseEventMsg {
    pub action: MouseAction,
    pub button: MouseButton,
    pub x: f32,
    pub y: f32,
    pub delta_x: i32,
    pub delta_y: i32,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct KeyEventMsg {
    pub action: KeyAction,
    pub key_code: u32,
    pub modifiers: u16,
    pub repeat: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TextInputMsg {
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SystemActionMsg {
    pub action: SystemActionType,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClipboardSyncMsg {
    pub origin_id: String,
    pub content_hash: [u8; 32],
    pub text: String,
}

impl ClipboardSyncMsg {
    pub fn from_text(origin_id: impl Into<String>, text: impl Into<String>) -> Self {
        let text = text.into();
        let hash: [u8; 32] = Sha256::digest(text.as_bytes()).into();
        Self {
            origin_id: origin_id.into(),
            content_hash: hash,
            text,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileListReqMsg {
    pub req_id: u32,
    pub path: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileListRespMsg {
    pub req_id: u32,
    pub ok: bool,
    pub error: String,
    pub entries: Vec<FileEntry>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileTransferInitMsg {
    pub transfer_id: u64,
    pub direction: FileDirection,
    pub remote_path: String,
    pub total_size: u64,
    pub offset: u64,
    pub sha256: [u8; 32],
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileTransferAckMsg {
    pub transfer_id: u64,
    pub accepted: bool,
    pub resume_offset: u64,
    pub error: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileTransferChunkMsg {
    pub transfer_id: u64,
    pub offset: u64,
    pub is_last: bool,
    pub data: Bytes,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileTransferDoneMsg {
    pub transfer_id: u64,
    pub ok: bool,
    pub sha256: [u8; 32],
    pub error: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileOpReqMsg {
    pub req_id: u32,
    pub op: FileOpType,
    pub path: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct FileOpRespMsg {
    pub req_id: u32,
    pub ok: bool,
    pub error: String,
}

/// Complete protocol message union.
#[derive(Debug, Clone, PartialEq)]
pub enum Message {
    Hello(HelloMsg),
    AuthChallenge(AuthChallengeMsg),
    AuthResponse(AuthResponseMsg),
    AuthResult(AuthResultMsg),
    Ping(PingMsg),
    Pong(PongMsg),
    StreamConfig(StreamConfigMsg),
    RequestKeyframe(RequestKeyframeMsg),
    DeviceState(DeviceStateMsg),
    Disconnect(DisconnectMsg),
    VideoFrame(VideoFrameMsg),
    AudioFrame(AudioFrameMsg),
    TouchEvent(TouchEventMsg),
    MouseEvent(MouseEventMsg),
    KeyEvent(KeyEventMsg),
    TextInput(TextInputMsg),
    SystemAction(SystemActionMsg),
    ClipboardSync(ClipboardSyncMsg),
    FileListReq(FileListReqMsg),
    FileListResp(FileListRespMsg),
    FileTransferInit(FileTransferInitMsg),
    FileTransferAck(FileTransferAckMsg),
    FileTransferChunk(FileTransferChunkMsg),
    FileTransferDone(FileTransferDoneMsg),
    FileOpReq(FileOpReqMsg),
    FileOpResp(FileOpRespMsg),
}

impl Message {
    pub fn msg_type(&self) -> MessageType {
        match self {
            Self::Hello(_) => MessageType::Hello,
            Self::AuthChallenge(_) => MessageType::AuthChallenge,
            Self::AuthResponse(_) => MessageType::AuthResponse,
            Self::AuthResult(_) => MessageType::AuthResult,
            Self::Ping(_) => MessageType::Ping,
            Self::Pong(_) => MessageType::Pong,
            Self::StreamConfig(_) => MessageType::StreamConfig,
            Self::RequestKeyframe(_) => MessageType::RequestKeyframe,
            Self::DeviceState(_) => MessageType::DeviceState,
            Self::Disconnect(_) => MessageType::Disconnect,
            Self::VideoFrame(_) => MessageType::VideoFrame,
            Self::AudioFrame(_) => MessageType::AudioFrame,
            Self::TouchEvent(_) => MessageType::TouchEvent,
            Self::MouseEvent(_) => MessageType::MouseEvent,
            Self::KeyEvent(_) => MessageType::KeyEvent,
            Self::TextInput(_) => MessageType::TextInput,
            Self::SystemAction(_) => MessageType::SystemAction,
            Self::ClipboardSync(_) => MessageType::ClipboardSync,
            Self::FileListReq(_) => MessageType::FileListReq,
            Self::FileListResp(_) => MessageType::FileListResp,
            Self::FileTransferInit(_) => MessageType::FileTransferInit,
            Self::FileTransferAck(_) => MessageType::FileTransferAck,
            Self::FileTransferChunk(_) => MessageType::FileTransferChunk,
            Self::FileTransferDone(_) => MessageType::FileTransferDone,
            Self::FileOpReq(_) => MessageType::FileOpReq,
            Self::FileOpResp(_) => MessageType::FileOpResp,
        }
    }

    pub fn priority(&self) -> Priority {
        match self {
            Self::Hello(_)
            | Self::AuthChallenge(_)
            | Self::AuthResponse(_)
            | Self::AuthResult(_)
            | Self::Ping(_)
            | Self::Pong(_)
            | Self::StreamConfig(_)
            | Self::RequestKeyframe(_)
            | Self::DeviceState(_)
            | Self::Disconnect(_)
            | Self::TouchEvent(_)
            | Self::MouseEvent(_)
            | Self::KeyEvent(_)
            | Self::TextInput(_)
            | Self::SystemAction(_) => Priority::RealtimeInput,
            Self::AudioFrame(_) | Self::ClipboardSync(_) => Priority::RealtimeAudioClipboard,
            Self::VideoFrame(_) => Priority::VideoStream,
            Self::FileListReq(_)
            | Self::FileListResp(_)
            | Self::FileTransferInit(_)
            | Self::FileTransferAck(_)
            | Self::FileTransferChunk(_)
            | Self::FileTransferDone(_)
            | Self::FileOpReq(_)
            | Self::FileOpResp(_) => Priority::BulkFile,
        }
    }
}

/// UDP LAN Discovery Beacon payload (`"RCD1"` + UTF-8 JSON).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscoveryBeacon {
    pub device_id: String,
    pub device_name: String,
    pub platform: String,
    pub role_flags: u8,
    pub tcp_port: u16,
    pub capabilities: u32,
    pub cert_fingerprint: String,
}

impl DiscoveryBeacon {
    pub fn encode(&self) -> Result<Vec<u8>, ProtoError> {
        let json = serde_json::to_vec(self)
            .map_err(|e| ProtoError::InvalidBeacon(format!("serialize failed: {e}")))?;
        let mut out = Vec::with_capacity(DISCOVERY_MAGIC.len() + json.len());
        out.extend_from_slice(&DISCOVERY_MAGIC);
        out.extend_from_slice(&json);
        Ok(out)
    }

    pub fn decode(data: &[u8]) -> Result<Self, ProtoError> {
        if data.len() < DISCOVERY_MAGIC.len() || data[..4] != DISCOVERY_MAGIC {
            return Err(ProtoError::InvalidBeacon("missing RCD1 magic".to_string()));
        }
        serde_json::from_slice(&data[4..])
            .map_err(|e| ProtoError::InvalidBeacon(format!("invalid JSON: {e}")))
    }
}
