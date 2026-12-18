//! Deterministic golden vector fixtures shared between Rust and Kotlin/Java tests.

use std::path::Path;

use bytes::Bytes;

use crate::codec::encode_frame;
use crate::error::ProtoError;
use crate::types::{
    AudioCodec, AudioFrameMsg, AuthChallengeMsg, AuthMode, AuthResponseMsg, AuthResultMsg,
    ClipboardSyncMsg, DeviceStateMsg, DisconnectMsg, FileDirection, FileEntry, FileListReqMsg,
    FileListRespMsg, FileOpReqMsg, FileOpRespMsg, FileOpType, FileTransferAckMsg,
    FileTransferChunkMsg, FileTransferDoneMsg, FileTransferInitMsg, Frame, HelloMsg, KeyAction,
    KeyEventMsg, Message, MouseAction, MouseButton, MouseEventMsg, PROTOCOL_VERSION, PingMsg,
    Platform, PongMsg, RequestKeyframeMsg, StreamConfigMsg, SystemActionMsg, SystemActionType,
    TextInputMsg, TouchAction, TouchEventMsg, VideoCodec, VideoFrameMsg, capabilities,
    key_modifiers, role_flags, video_flags,
};

/// Returns deterministic named fixtures covering every protocol message variant.
pub fn golden_frames() -> Vec<(&'static str, Frame)> {
    let nonce = [0x11u8; 32];
    let hmac = [0x22u8; 32];
    let token = [0x33u8; 32];
    let sha = [0x44u8; 32];

    vec![
        (
            "01_hello",
            Frame::new(
                1,
                Message::Hello(HelloMsg {
                    protocol_version: PROTOCOL_VERSION,
                    device_id: "win-host-01".to_string(),
                    device_name: "Workstation-主控".to_string(),
                    platform: Platform::Windows,
                    role_flags: role_flags::HOST | role_flags::CONTROLLER,
                    capabilities: capabilities::ALL_WINDOWS_HOST,
                    screen_width: 1920,
                    screen_height: 1080,
                    rotation: 0,
                    cert_fingerprint: "AA:BB:CC:DD".to_string(),
                }),
            ),
        ),
        (
            "02_auth_challenge",
            Frame::new(
                2,
                Message::AuthChallenge(AuthChallengeMsg {
                    nonce,
                    require_pin: true,
                }),
            ),
        ),
        (
            "03_auth_response",
            Frame::new(
                3,
                Message::AuthResponse(AuthResponseMsg {
                    auth_mode: AuthMode::Pin,
                    hmac_sha256: hmac,
                    client_device_id: "android-pixel-9".to_string(),
                    client_name: "Pixel 9 Pro".to_string(),
                }),
            ),
        ),
        (
            "04_auth_result",
            Frame::new(
                4,
                Message::AuthResult(AuthResultMsg {
                    accepted: true,
                    reason: "ok".to_string(),
                    session_id: 0x0102_0304_0506_0708,
                    granted_capabilities: capabilities::ALL_ANDROID_AGENT_HOST,
                    session_token: token,
                }),
            ),
        ),
        (
            "05_ping",
            Frame::new(
                5,
                Message::Ping(PingMsg {
                    client_timestamp_us: 1_700_000_000_123_456,
                }),
            ),
        ),
        (
            "06_pong",
            Frame::new(
                6,
                Message::Pong(PongMsg {
                    client_timestamp_us: 1_700_000_000_123_456,
                    server_timestamp_us: 1_700_000_000_125_000,
                }),
            ),
        ),
        (
            "07_stream_config",
            Frame::new(
                7,
                Message::StreamConfig(StreamConfigMsg {
                    codec: VideoCodec::H264,
                    width: 1080,
                    height: 2340,
                    fps: 60,
                    bitrate_kbps: 8000,
                    audio_enabled: true,
                    rotation_lock: 0,
                }),
            ),
        ),
        (
            "08_request_keyframe",
            Frame::new(
                8,
                Message::RequestKeyframe(RequestKeyframeMsg { reason: 1 }),
            ),
        ),
        (
            "09_device_state",
            Frame::new(
                9,
                Message::DeviceState(DeviceStateMsg {
                    width: 1080,
                    height: 2340,
                    rotation: 90,
                    screen_on: false,
                    battery_pct: 87,
                }),
            ),
        ),
        (
            "10_disconnect",
            Frame::new(
                10,
                Message::Disconnect(DisconnectMsg {
                    code: 1000,
                    reason: "user_disconnect".to_string(),
                }),
            ),
        ),
        (
            "11_video_frame",
            Frame::new(
                11,
                Message::VideoFrame(VideoFrameMsg {
                    codec: VideoCodec::H264,
                    frame_flags: video_flags::KEYFRAME | video_flags::CODEC_CONFIG,
                    pts_us: 33_333,
                    width: 1080,
                    height: 1920,
                    rotation: 0,
                    data: Bytes::from_static(&[0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E]),
                }),
            ),
        ),
        (
            "12_audio_frame",
            Frame::new(
                12,
                Message::AudioFrame(AudioFrameMsg {
                    codec: AudioCodec::PcmS16Le,
                    sample_rate: 48_000,
                    channels: 2,
                    pts_us: 20_000,
                    data: Bytes::from_static(&[0x01, 0x02, 0x03, 0x04]),
                }),
            ),
        ),
        (
            "13_touch_event",
            Frame::new(
                13,
                Message::TouchEvent(TouchEventMsg {
                    action: TouchAction::Down,
                    pointer_id: 1,
                    x_norm: 0.5,
                    y_norm: 0.25,
                    pressure: 1.0,
                    screen_w: 1080,
                    screen_h: 2340,
                }),
            ),
        ),
        (
            "14_mouse_event",
            Frame::new(
                14,
                Message::MouseEvent(MouseEventMsg {
                    action: MouseAction::Wheel,
                    button: MouseButton::Left,
                    x: 0.5,
                    y: 0.5,
                    delta_x: -12,
                    delta_y: 120,
                }),
            ),
        ),
        (
            "15_key_event",
            Frame::new(
                15,
                Message::KeyEvent(KeyEventMsg {
                    action: KeyAction::Down,
                    key_code: 0x04,
                    modifiers: key_modifiers::CTRL | key_modifiers::SHIFT,
                    repeat: false,
                }),
            ),
        ),
        (
            "16_text_input",
            Frame::new(
                16,
                Message::TextInput(TextInputMsg {
                    text: "你好世界 Hello 2026!".to_string(),
                }),
            ),
        ),
        (
            "17_system_action",
            Frame::new(
                17,
                Message::SystemAction(SystemActionMsg {
                    action: SystemActionType::ScreenOff,
                }),
            ),
        ),
        (
            "18_clipboard_sync",
            Frame::new(
                18,
                Message::ClipboardSync(ClipboardSyncMsg {
                    origin_id: "win-host-01".to_string(),
                    content_hash: sha,
                    text: "同步剪贴板文本".to_string(),
                }),
            ),
        ),
        (
            "19_file_list_req",
            Frame::new(
                19,
                Message::FileListReq(FileListReqMsg {
                    req_id: 77,
                    path: "/sdcard/Download".to_string(),
                }),
            ),
        ),
        (
            "20_file_list_resp",
            Frame::new(
                20,
                Message::FileListResp(FileListRespMsg {
                    req_id: 77,
                    ok: true,
                    error: String::new(),
                    entries: vec![
                        FileEntry {
                            name: "demo.apk".to_string(),
                            is_dir: false,
                            size: 12_345_678,
                            modified_ms: 1_700_000_000_000,
                        },
                        FileEntry {
                            name: "Docs".to_string(),
                            is_dir: true,
                            size: 0,
                            modified_ms: 1_700_000_001_000,
                        },
                    ],
                }),
            ),
        ),
        (
            "21_file_transfer_init",
            Frame::new(
                21,
                Message::FileTransferInit(FileTransferInitMsg {
                    transfer_id: 9001,
                    direction: FileDirection::Upload,
                    remote_path: "/sdcard/Download/test.bin".to_string(),
                    total_size: 131_072,
                    offset: 0,
                    sha256: sha,
                }),
            ),
        ),
        (
            "22_file_transfer_ack",
            Frame::new(
                22,
                Message::FileTransferAck(FileTransferAckMsg {
                    transfer_id: 9001,
                    accepted: true,
                    resume_offset: 65_536,
                    error: String::new(),
                }),
            ),
        ),
        (
            "23_file_transfer_chunk",
            Frame::new(
                23,
                Message::FileTransferChunk(FileTransferChunkMsg {
                    transfer_id: 9001,
                    offset: 65_536,
                    is_last: true,
                    data: Bytes::from_static(b"hello-chunk-payload"),
                }),
            ),
        ),
        (
            "24_file_transfer_done",
            Frame::new(
                24,
                Message::FileTransferDone(FileTransferDoneMsg {
                    transfer_id: 9001,
                    ok: true,
                    sha256: sha,
                    error: String::new(),
                }),
            ),
        ),
        (
            "25_file_op_req",
            Frame::new(
                25,
                Message::FileOpReq(FileOpReqMsg {
                    req_id: 88,
                    op: FileOpType::InstallApk,
                    path: "/sdcard/Download/demo.apk".to_string(),
                }),
            ),
        ),
        (
            "26_file_op_resp",
            Frame::new(
                26,
                Message::FileOpResp(FileOpRespMsg {
                    req_id: 88,
                    ok: true,
                    error: String::new(),
                }),
            ),
        ),
    ]
}

/// Write all golden binary frames to `dir/<name>.bin`.
pub fn write_golden_vectors(dir: &Path) -> Result<usize, Box<dyn std::error::Error>> {
    std::fs::create_dir_all(dir)?;
    let frames = golden_frames();
    for (name, frame) in &frames {
        let encoded = encode_frame(frame).map_err(|e: ProtoError| Box::new(e))?;
        std::fs::write(dir.join(format!("{name}.bin")), &encoded)?;
    }
    Ok(frames.len())
}
