use rc_proto::{Platform, StreamConfigMsg, VideoCodec};
use serde::{Deserialize, Serialize};

/// Transport mode used to connect to a remote Host.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ConnectionKind {
    LanTls,
    Adb,
    PlainDirect,
}

/// Public summary metadata for an active remote control session.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SessionSummary {
    pub session_id: String,
    pub protocol_session_id: u64,
    pub peer_device_id: String,
    pub peer_name: String,
    pub platform: Platform,
    pub capabilities: u32,
    pub screen_width: u32,
    pub screen_height: u32,
    pub rotation: u16,
    pub remote_addr: String,
    pub connection_kind: ConnectionKind,
    pub peer_fingerprint: Option<String>,
}

/// Live telemetry snapshot for an active session.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct SessionMetrics {
    pub rtt_ms: f64,
    pub fps: f64,
    pub video_bitrate_kbps: f64,
    pub width: u32,
    pub height: u32,
    pub rotation: u16,
    pub video_frames_received: u64,
    pub audio_frames_received: u64,
    pub bytes_sent: u64,
    pub bytes_recv: u64,
    pub dropped_video_frames: u64,
    pub connected: bool,
    pub recording: bool,
}

/// Progress update emitted during file upload or download.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferProgress {
    pub transfer_id: u64,
    pub bytes_transferred: u64,
    pub total_bytes: u64,
}

/// Highest-quality default 1080p60 (12 Mbps) H.264 stream configuration.
pub fn default_stream_config() -> StreamConfigMsg {
    StreamConfigMsg {
        codec: VideoCodec::H264,
        width: 1920,
        height: 1080,
        fps: 60,
        bitrate_kbps: 12000,
        audio_enabled: true,
        rotation_lock: 0,
    }
}
