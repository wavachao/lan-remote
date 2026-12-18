#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

pub mod audio;
pub mod capture;
pub mod clipboard;
pub mod encoder;
pub mod error;
pub mod files;
pub mod input;
pub mod server;

pub use audio::{AudioCaptureThread, TARGET_CHANNELS, TARGET_SAMPLE_RATE};
pub use capture::{
    CaptureBackend, CaptureThread, CapturedFrame, ScreenCapturer, compute_target_dimensions,
    query_primary_screen_size, scale_bgra_bilinear,
};
pub use clipboard::ClipboardService;
pub use encoder::{EncoderPreference, VideoEncoder, create_video_encoder};
pub use error::HostError;
pub use files::{FileService, default_file_root};
pub use input::{InputCommand, InputInjector, InputWorker};
pub use server::{ConnectedClientInfo, HostHandle, WindowsHostConfig, WindowsHostServer};

#[cfg(test)]
mod tests {
    use std::net::{IpAddr, Ipv4Addr, SocketAddr};
    use std::time::Duration;

    use bytes::Bytes;
    use rc_media::SwH264Decoder;
    use rc_proto::keycode::hid;
    use rc_proto::{
        ClipboardSyncMsg, FILE_CHUNK_SIZE, FileDirection, FileListReqMsg, FileOpReqMsg, FileOpType,
        FileTransferChunkMsg, FileTransferInitMsg, HelloMsg, KeyAction, KeyEventMsg, Message,
        MouseAction, MouseButton, MouseEventMsg, PROTOCOL_VERSION, PingMsg, Platform,
        RequestKeyframeMsg, StreamConfigMsg, SystemActionMsg, SystemActionType, TextInputMsg,
        TouchAction, TouchEventMsg, VideoCodec, capabilities, role_flags,
    };
    use rc_transport::{ClientAuth, client_handshake, connect_tls, split_framed};
    use sha2::{Digest, Sha256};

    use super::*;

    fn test_client_hello() -> HelloMsg {
        HelloMsg {
            protocol_version: PROTOCOL_VERSION,
            device_id: "android-ctrl-test".to_string(),
            device_name: "Pixel Test".to_string(),
            platform: Platform::Android,
            role_flags: role_flags::CONTROLLER,
            capabilities: capabilities::ALL_ANDROID_APP_HOST,
            screen_width: 1080,
            screen_height: 2340,
            rotation: 0,
            cert_fingerprint: String::new(),
        }
    }

    #[tokio::test]
    async fn full_live_loopback_tls_video_files_clipboard_and_input() {
        let tmp_root =
            std::env::temp_dir().join(format!("rc_host_win_e2e_{}", rc_transport::now_micros()));
        std::fs::create_dir_all(&tmp_root).unwrap();

        let config = WindowsHostConfig {
            bind_addr: SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0),
            device_id: "win-host-loopback".to_string(),
            device_name: "Loopback-Win".to_string(),
            pin: Some("654321".to_string()),
            use_tls: true,
            enable_discovery: false,
            file_root: tmp_root.clone(),
            dry_run_input: true,
            identity_dir: None,
            trusted_store_path: None,
            encoder_preference: EncoderPreference::Software,
        };

        let host = WindowsHostServer::start(config).await.unwrap();
        let addr = host.local_addr();
        let fp = host.fingerprint().to_string();
        let pin = host.pin();
        assert_eq!(pin, "654321");

        // 1. Connect over TLS 1.3 with TOFU fingerprint pinning & PIN auth
        let (tls, peer_fp) = connect_tls(addr, Some(fp.clone())).await.unwrap();
        assert_eq!(peer_fp.as_deref(), Some(fp.as_str()));
        let (tx, mut rx, _writer_task) = split_framed(tls);

        let handshake = client_handshake(&tx, &mut rx, test_client_hello(), ClientAuth::Pin(pin))
            .await
            .unwrap();
        assert!(handshake.auth_result.accepted);
        assert_eq!(handshake.peer_hello.device_id, "win-host-loopback");
        assert_eq!(handshake.peer_hello.platform, Platform::Windows);

        let clients = host.connected_clients().await;
        assert_eq!(clients.len(), 1);
        assert_eq!(clients[0].device_id, "android-ctrl-test");

        // 2. Test Ping / Pong
        tx.send(Message::Ping(PingMsg {
            client_timestamp_us: 42_000,
        }))
        .await
        .unwrap();

        // 3. Test Input dispatch (dry_run = true so real mouse/keyboard are untouched)
        tx.send(Message::TouchEvent(TouchEventMsg {
            action: TouchAction::Down,
            pointer_id: 0,
            x_norm: 0.5,
            y_norm: 0.5,
            pressure: 1.0,
            screen_w: 1920,
            screen_h: 1080,
        }))
        .await
        .unwrap();
        tx.send(Message::MouseEvent(MouseEventMsg {
            action: MouseAction::MoveRel,
            button: MouseButton::None,
            x: 0.0,
            y: 0.0,
            delta_x: 10,
            delta_y: -5,
        }))
        .await
        .unwrap();
        tx.send(Message::KeyEvent(KeyEventMsg {
            action: KeyAction::Down,
            key_code: hid::KEY_A,
            modifiers: 0,
            repeat: false,
        }))
        .await
        .unwrap();
        tx.send(Message::TextInput(TextInputMsg {
            text: "你好 Windows Host!".to_string(),
        }))
        .await
        .unwrap();
        tx.send(Message::SystemAction(SystemActionMsg {
            action: SystemActionType::WinShowDesktop,
        }))
        .await
        .unwrap();

        // 4. Test ClipboardSync (Client -> Host)
        let clip_text = "同步剪贴板-Loopback-2026";
        tx.send(Message::ClipboardSync(ClipboardSyncMsg::from_text(
            "android-ctrl-test",
            clip_text,
        )))
        .await
        .unwrap();

        // 5. Start H.264 StreamConfig and request >= 5 real encoded frames
        tx.send(Message::StreamConfig(StreamConfigMsg {
            codec: VideoCodec::H264,
            width: 640,
            height: 360,
            fps: 20,
            bitrate_kbps: 1500,
            audio_enabled: false,
            rotation_lock: 0,
        }))
        .await
        .unwrap();

        let mut decoder = SwH264Decoder::new().unwrap();
        let mut pong_ok = false;
        let mut video_frames_received = 0usize;
        let mut decoded_frames = 0usize;
        let mut keyframe_requested = false;

        let video_deadline = tokio::time::Instant::now() + Duration::from_secs(12);
        while !(pong_ok && video_frames_received >= 5 && decoded_frames >= 1) {
            let remaining = video_deadline
                .checked_duration_since(tokio::time::Instant::now())
                .expect("timed out waiting for Pong and >= 5 H.264 frames");
            let frame = tokio::time::timeout(remaining, rx.read_frame())
                .await
                .expect("read_frame timed out")
                .unwrap();
            match frame.message {
                Message::Pong(p) => {
                    assert_eq!(p.client_timestamp_us, 42_000);
                    assert!(p.server_timestamp_us > 0);
                    pong_ok = true;
                }
                Message::VideoFrame(vf) => {
                    assert_eq!(vf.codec, VideoCodec::H264);
                    assert!(vf.width >= 16 && vf.width <= 640 && vf.width % 2 == 0);
                    assert!(vf.height >= 16 && vf.height <= 360 && vf.height % 2 == 0);
                    assert!(!vf.data.is_empty());
                    if video_frames_received == 0 {
                        assert!(vf.is_keyframe(), "first video frame must be keyframe");
                    }
                    if let Some(df) = decoder.decode(&vf.data).unwrap() {
                        assert_eq!(df.width, vf.width);
                        assert_eq!(df.height, vf.height);
                        decoded_frames += 1;
                    }
                    video_frames_received += 1;
                    if video_frames_received == 2 && !keyframe_requested {
                        tx.send(Message::RequestKeyframe(RequestKeyframeMsg { reason: 1 }))
                            .await
                            .unwrap();
                        keyframe_requested = true;
                    }
                }
                _ => {}
            }
        }

        // Verify clipboard was updated on host and test Host -> Client clipboard push
        assert_eq!(
            host.clipboard_service().current_text().unwrap().as_deref(),
            Some(clip_text)
        );
        host.clipboard_service()
            .set_local_text("host-pushed-clipboard")
            .unwrap();
        let pushed_clip = loop {
            let f = tokio::time::timeout(Duration::from_secs(3), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            if let Message::ClipboardSync(c) = f.message {
                break c;
            }
        };
        assert_eq!(pushed_clip.origin_id, "win-host-loopback");
        assert_eq!(pushed_clip.text, "host-pushed-clipboard");

        // 6. Test FileOp (MkDir), FileList, chunked Upload (150 KiB > 2 chunks), Download, and Delete
        tx.send(Message::FileOpReq(FileOpReqMsg {
            req_id: 1,
            op: FileOpType::MkDir,
            path: "sub/dir".to_string(),
        }))
        .await
        .unwrap();

        let mkdir_resp = loop {
            let f = tokio::time::timeout(Duration::from_secs(5), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            if let Message::FileOpResp(r) = f.message {
                break r;
            }
        };
        assert_eq!(mkdir_resp.req_id, 1);
        assert!(mkdir_resp.ok, "MkDir failed: {}", mkdir_resp.error);

        // Chunked upload (150 KiB)
        let payload: Vec<u8> = (0..(150 * 1024)).map(|i| (i % 251) as u8).collect();
        let expected_sha: [u8; 32] = Sha256::digest(&payload).into();
        tx.send(Message::FileTransferInit(FileTransferInitMsg {
            transfer_id: 101,
            direction: FileDirection::Upload,
            remote_path: "sub/dir/sample.bin".to_string(),
            total_size: payload.len() as u64,
            offset: 0,
            sha256: expected_sha,
        }))
        .await
        .unwrap();

        let up_ack = loop {
            let f = tokio::time::timeout(Duration::from_secs(5), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            if let Message::FileTransferAck(a) = f.message {
                break a;
            }
        };
        assert!(up_ack.accepted, "upload rejected: {}", up_ack.error);

        let mut offset = 0usize;
        while offset < payload.len() {
            let end = (offset + FILE_CHUNK_SIZE).min(payload.len());
            let is_last = end == payload.len();
            tx.send(Message::FileTransferChunk(FileTransferChunkMsg {
                transfer_id: 101,
                offset: offset as u64,
                is_last,
                data: Bytes::copy_from_slice(&payload[offset..end]),
            }))
            .await
            .unwrap();
            offset = end;
        }

        let up_done = loop {
            let f = tokio::time::timeout(Duration::from_secs(5), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            if let Message::FileTransferDone(d) = f.message {
                break d;
            }
        };
        assert!(up_done.ok, "upload done failed: {}", up_done.error);
        assert_eq!(up_done.sha256, expected_sha);

        // FileList verification
        tx.send(Message::FileListReq(FileListReqMsg {
            req_id: 2,
            path: "sub/dir".to_string(),
        }))
        .await
        .unwrap();

        let list_resp = loop {
            let f = tokio::time::timeout(Duration::from_secs(5), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            if let Message::FileListResp(r) = f.message {
                break r;
            }
        };
        assert!(list_resp.ok);
        assert_eq!(list_resp.entries.len(), 1);
        assert_eq!(list_resp.entries[0].name, "sample.bin");
        assert_eq!(list_resp.entries[0].size, payload.len() as u64);

        // Path traversal must be rejected
        tx.send(Message::FileListReq(FileListReqMsg {
            req_id: 3,
            path: "../../Windows".to_string(),
        }))
        .await
        .unwrap();
        let bad_list = loop {
            let f = tokio::time::timeout(Duration::from_secs(5), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            if let Message::FileListResp(r) = f.message
                && r.req_id == 3
            {
                break r;
            }
        };
        assert!(!bad_list.ok);

        // Chunked Download verification
        tx.send(Message::FileTransferInit(FileTransferInitMsg {
            transfer_id: 202,
            direction: FileDirection::Download,
            remote_path: "sub/dir/sample.bin".to_string(),
            total_size: 0,
            offset: 0,
            sha256: [0u8; 32],
        }))
        .await
        .unwrap();

        let mut downloaded = Vec::new();
        let mut dl_acked = false;
        let dl_done = loop {
            let f = tokio::time::timeout(Duration::from_secs(5), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            match f.message {
                Message::FileTransferAck(a) if a.transfer_id == 202 => {
                    assert!(a.accepted, "download rejected: {}", a.error);
                    dl_acked = true;
                }
                Message::FileTransferChunk(c) if c.transfer_id == 202 => {
                    assert_eq!(c.offset, downloaded.len() as u64);
                    downloaded.extend_from_slice(&c.data);
                }
                Message::FileTransferDone(d) if d.transfer_id == 202 => {
                    break d;
                }
                _ => {}
            }
        };
        assert!(dl_acked);
        assert!(dl_done.ok);
        assert_eq!(downloaded, payload);
        assert_eq!(dl_done.sha256, expected_sha);

        // FileOp Delete verification
        tx.send(Message::FileOpReq(FileOpReqMsg {
            req_id: 4,
            op: FileOpType::Delete,
            path: "sub".to_string(),
        }))
        .await
        .unwrap();
        let del_resp = loop {
            let f = tokio::time::timeout(Duration::from_secs(5), rx.read_frame())
                .await
                .unwrap()
                .unwrap();
            if let Message::FileOpResp(r) = f.message
                && r.req_id == 4
            {
                break r;
            }
        };
        assert!(del_resp.ok);
        assert!(!tmp_root.join("sub").exists());

        // Rotate PIN, verify kick_client, and verify SessionToken reconnect still succeeds
        let new_pin = host.rotate_pin();
        assert_eq!(new_pin.len(), 6);
        assert_eq!(host.pin(), new_pin);

        let issued_token = handshake.auth_result.session_token;
        assert!(host.kick_client(handshake.auth_result.session_id).await);

        let (tls2, _) = connect_tls(addr, Some(fp)).await.unwrap();
        let (tx2, mut rx2, _w2) = split_framed(tls2);
        let reconnect = client_handshake(
            &tx2,
            &mut rx2,
            test_client_hello(),
            ClientAuth::SessionToken(issued_token),
        )
        .await
        .unwrap();
        assert!(reconnect.auth_result.accepted);

        host.stop().await;
        let _ = std::fs::remove_dir_all(&tmp_root);
    }
}
