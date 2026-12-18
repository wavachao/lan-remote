#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

pub mod error;
pub mod manager;
pub mod session;
pub mod types;

pub use error::ClientError;
pub use manager::SessionManager;
pub use session::RemoteSession;
pub use types::{
    ConnectionKind, SessionMetrics, SessionSummary, TransferProgress, default_stream_config,
};

#[cfg(test)]
mod tests {
    use std::collections::HashMap;
    use std::net::SocketAddr;
    use std::sync::{Arc, Mutex};
    use std::time::Duration;

    use bytes::Bytes;
    use rc_media::SwH264Encoder;
    use rc_proto::{
        AudioCodec, AudioFrameMsg, ClipboardSyncMsg, DeviceStateMsg, FILE_CHUNK_SIZE,
        FileDirection, FileEntry, FileListRespMsg, FileOpRespMsg, FileTransferAckMsg,
        FileTransferChunkMsg, FileTransferDoneMsg, HelloMsg, KeyAction, KeyEventMsg, Message,
        PROTOCOL_VERSION, Platform, PongMsg, SystemActionType, TouchAction, TouchEventMsg,
        VideoCodec, VideoFrameMsg, capabilities, key_modifiers, role_flags, video_flags,
    };
    use rc_security::{DeviceIdentity, build_tls_acceptor};
    use rc_transport::{
        ClientAuth, ServerAuthPolicy, accept_tls, now_micros, server_handshake, split_framed,
    };
    use sha2::{Digest, Sha256};
    use tokio::net::TcpListener;

    use super::*;

    struct MockHost {
        addr: SocketAddr,
        fingerprint: String,
        received_inputs: Arc<Mutex<Vec<(String, Message)>>>,
        files: Arc<Mutex<HashMap<String, Vec<u8>>>>,
        task: tokio::task::JoinHandle<()>,
    }

    fn make_test_h264_keyframe() -> Bytes {
        let width = 160u32;
        let height = 120u32;
        let mut enc = SwH264Encoder::new(width, height, 30.0, 400_000).unwrap();
        let mut rgb = vec![0u8; (width * height * 3) as usize];
        for y in 0..height {
            for x in 0..width {
                let i = ((y * width + x) * 3) as usize;
                rgb[i] = ((x * 2) % 256) as u8;
                rgb[i + 1] = ((y * 2) % 256) as u8;
                rgb[i + 2] = 200;
            }
        }
        enc.encode_rgb(&rgb, true).unwrap().data
    }

    async fn spawn_mock_tls_host(device_id: &str, pin: &str) -> MockHost {
        let identity = DeviceIdentity::generate(device_id).unwrap();
        let fingerprint = identity.fingerprint.clone();
        let acceptor = build_tls_acceptor(&identity).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let received_inputs: Arc<Mutex<Vec<(String, Message)>>> = Arc::new(Mutex::new(Vec::new()));
        let files: Arc<Mutex<HashMap<String, Vec<u8>>>> = Arc::new(Mutex::new(HashMap::new()));
        let h264_keyframe = make_test_h264_keyframe();

        let inputs_bg = Arc::clone(&received_inputs);
        let files_bg = Arc::clone(&files);
        let host_id = device_id.to_string();
        let pin_str = pin.to_string();
        let fp_clone = fingerprint.clone();

        let task = tokio::spawn(async move {
            loop {
                let Ok((tcp, _)) = listener.accept().await else {
                    break;
                };
                let acceptor = acceptor.clone();
                let inputs = Arc::clone(&inputs_bg);
                let files = Arc::clone(&files_bg);
                let host_id = host_id.clone();
                let pin_str = pin_str.clone();
                let fp_clone = fp_clone.clone();
                let keyframe_bytes = h264_keyframe.clone();

                tokio::spawn(async move {
                    let Ok(tls) = accept_tls(tcp, &acceptor).await else {
                        return;
                    };
                    let (tx, mut rx, _writer) = split_framed(tls);
                    let hello = HelloMsg {
                        protocol_version: PROTOCOL_VERSION,
                        device_id: host_id.clone(),
                        device_name: format!("Mock-{host_id}"),
                        platform: Platform::Windows,
                        role_flags: role_flags::HOST,
                        capabilities: capabilities::ALL_WINDOWS_HOST,
                        screen_width: 160,
                        screen_height: 120,
                        rotation: 0,
                        cert_fingerprint: fp_clone,
                    };
                    let policy = ServerAuthPolicy {
                        current_pin: Some(pin_str),
                        adb_token: None,
                        trusted_tokens: Vec::new(),
                        granted_capabilities: capabilities::ALL_WINDOWS_HOST,
                    };
                    if server_handshake(&tx, &mut rx, hello, &policy)
                        .await
                        .is_err()
                    {
                        return;
                    }

                    let mut active_uploads: HashMap<u64, (String, Vec<u8>)> = HashMap::new();

                    while let Ok(frame) = rx.read_frame().await {
                        match frame.message {
                            Message::StreamConfig(_) | Message::RequestKeyframe(_) => {
                                let _ = tx
                                    .send(Message::VideoFrame(VideoFrameMsg {
                                        codec: VideoCodec::H264,
                                        frame_flags: video_flags::KEYFRAME,
                                        pts_us: now_micros(),
                                        width: 160,
                                        height: 120,
                                        rotation: 0,
                                        data: keyframe_bytes.clone(),
                                    }))
                                    .await;
                                let _ = tx
                                    .send(Message::AudioFrame(AudioFrameMsg {
                                        codec: AudioCodec::PcmS16Le,
                                        sample_rate: 48_000,
                                        channels: 2,
                                        pts_us: now_micros(),
                                        data: Bytes::from_static(&[1, 2, 3, 4, 5, 6, 7, 8]),
                                    }))
                                    .await;
                                let _ = tx
                                    .send(Message::DeviceState(DeviceStateMsg {
                                        width: 160,
                                        height: 120,
                                        rotation: 0,
                                        screen_on: true,
                                        battery_pct: 95,
                                    }))
                                    .await;
                            }
                            Message::Ping(p) => {
                                let _ = tx
                                    .send(Message::Pong(PongMsg {
                                        client_timestamp_us: p.client_timestamp_us,
                                        server_timestamp_us: now_micros(),
                                    }))
                                    .await;
                            }
                            m @ (Message::TouchEvent(_)
                            | Message::MouseEvent(_)
                            | Message::KeyEvent(_)
                            | Message::TextInput(_)
                            | Message::SystemAction(_)) => {
                                inputs.lock().unwrap().push((host_id.clone(), m));
                            }
                            Message::ClipboardSync(clip) => {
                                // 1) Echo back identical clipboard with same origin_id -> client must drop
                                let _ = tx.send(Message::ClipboardSync(clip.clone())).await;
                                // 2) Echo back same text with host's origin_id -> client must drop by hash
                                let _ = tx
                                    .send(Message::ClipboardSync(ClipboardSyncMsg::from_text(
                                        &host_id,
                                        clip.text.clone(),
                                    )))
                                    .await;
                                // 3) Send genuinely new text from host -> client must deliver
                                let _ = tx
                                    .send(Message::ClipboardSync(ClipboardSyncMsg::from_text(
                                        &host_id,
                                        format!("host-reply:{}", clip.text),
                                    )))
                                    .await;
                            }
                            Message::FileListReq(req) => {
                                let entries: Vec<FileEntry> = files
                                    .lock()
                                    .unwrap()
                                    .iter()
                                    .map(|(name, data)| FileEntry {
                                        name: name.clone(),
                                        is_dir: false,
                                        size: data.len() as u64,
                                        modified_ms: 1_700_000_000_000,
                                    })
                                    .collect();
                                let _ = tx
                                    .send(Message::FileListResp(FileListRespMsg {
                                        req_id: req.req_id,
                                        ok: true,
                                        error: String::new(),
                                        entries,
                                    }))
                                    .await;
                            }
                            Message::FileOpReq(req) => {
                                let _ = tx
                                    .send(Message::FileOpResp(FileOpRespMsg {
                                        req_id: req.req_id,
                                        ok: true,
                                        error: String::new(),
                                    }))
                                    .await;
                            }
                            Message::FileTransferInit(init) => match init.direction {
                                FileDirection::Upload | FileDirection::ApkInstall => {
                                    active_uploads.insert(
                                        init.transfer_id,
                                        (
                                            init.remote_path,
                                            Vec::with_capacity(init.total_size as usize),
                                        ),
                                    );
                                    let _ = tx
                                        .send(Message::FileTransferAck(FileTransferAckMsg {
                                            transfer_id: init.transfer_id,
                                            accepted: true,
                                            resume_offset: 0,
                                            error: String::new(),
                                        }))
                                        .await;
                                }
                                FileDirection::Download => {
                                    let maybe_data =
                                        files.lock().unwrap().get(&init.remote_path).cloned();
                                    let Some(data) = maybe_data else {
                                        let _ = tx
                                            .send(Message::FileTransferAck(FileTransferAckMsg {
                                                transfer_id: init.transfer_id,
                                                accepted: false,
                                                resume_offset: 0,
                                                error: "file not found".to_string(),
                                            }))
                                            .await;
                                        continue;
                                    };
                                    let _ = tx
                                        .send(Message::FileTransferAck(FileTransferAckMsg {
                                            transfer_id: init.transfer_id,
                                            accepted: true,
                                            resume_offset: 0,
                                            error: String::new(),
                                        }))
                                        .await;

                                    let mut offset = 0usize;
                                    if data.is_empty() {
                                        let _ = tx
                                            .send(Message::FileTransferChunk(
                                                FileTransferChunkMsg {
                                                    transfer_id: init.transfer_id,
                                                    offset: 0,
                                                    is_last: true,
                                                    data: Bytes::new(),
                                                },
                                            ))
                                            .await;
                                    } else {
                                        while offset < data.len() {
                                            let end = (offset + FILE_CHUNK_SIZE).min(data.len());
                                            let is_last = end == data.len();
                                            let _ = tx
                                                .send(Message::FileTransferChunk(
                                                    FileTransferChunkMsg {
                                                        transfer_id: init.transfer_id,
                                                        offset: offset as u64,
                                                        is_last,
                                                        data: Bytes::copy_from_slice(
                                                            &data[offset..end],
                                                        ),
                                                    },
                                                ))
                                                .await;
                                            offset = end;
                                        }
                                    }
                                    let sha: [u8; 32] = Sha256::digest(&data).into();
                                    let _ = tx
                                        .send(Message::FileTransferDone(FileTransferDoneMsg {
                                            transfer_id: init.transfer_id,
                                            ok: true,
                                            sha256: sha,
                                            error: String::new(),
                                        }))
                                        .await;
                                }
                            },
                            Message::FileTransferChunk(chunk) => {
                                if let Some((path, buf)) =
                                    active_uploads.get_mut(&chunk.transfer_id)
                                {
                                    buf.extend_from_slice(&chunk.data);
                                    if chunk.is_last {
                                        let path = path.clone();
                                        let data = std::mem::take(buf);
                                        let sha: [u8; 32] = Sha256::digest(&data).into();
                                        files.lock().unwrap().insert(path, data);
                                        active_uploads.remove(&chunk.transfer_id);
                                        let _ = tx
                                            .send(Message::FileTransferDone(FileTransferDoneMsg {
                                                transfer_id: chunk.transfer_id,
                                                ok: true,
                                                sha256: sha,
                                                error: String::new(),
                                            }))
                                            .await;
                                    }
                                }
                            }
                            Message::Disconnect(_) => break,
                            _ => {}
                        }
                    }
                });
            }
        });

        MockHost {
            addr,
            fingerprint,
            received_inputs,
            files,
            task,
        }
    }

    #[tokio::test]
    async fn full_tls_session_media_input_clipboard_files_and_group_control() {
        let host1 = spawn_mock_tls_host("host-alpha", "654321").await;
        let host2 = spawn_mock_tls_host("host-beta", "654321").await;

        let manager = SessionManager::ephemeral("ctrl-main", "Test Controller").unwrap();

        // 1. Connect to both hosts over TLS 1.3 with PIN and TOFU pinning
        let s1 = manager
            .connect_lan(
                host1.addr,
                ClientAuth::Pin("654321".to_string()),
                Some(host1.fingerprint.clone()),
                default_stream_config(),
            )
            .await
            .unwrap();
        let s2 = manager
            .connect_lan(
                host2.addr,
                ClientAuth::Pin("654321".to_string()),
                Some(host2.fingerprint.clone()),
                default_stream_config(),
            )
            .await
            .unwrap();

        assert_eq!(manager.list_sessions().await.len(), 2);
        assert!(
            manager
                .trust_store()
                .read()
                .await
                .get("host-alpha")
                .is_some()
        );

        let sess1 = manager.get_session(&s1.session_id).await.unwrap();
        let mut video_rx = sess1.subscribe_video();
        let mut audio_rx = sess1.subscribe_audio();
        let mut clip_rx = sess1.subscribe_clipboard();

        // Trigger a fresh keyframe + audio frame so our newly created receivers see them
        sess1.request_keyframe().await.unwrap();
        let vf = tokio::time::timeout(Duration::from_secs(5), video_rx.recv())
            .await
            .unwrap()
            .unwrap();
        assert!(vf.is_keyframe());
        assert_eq!(vf.width, 160);
        assert_eq!(vf.height, 120);

        let af = tokio::time::timeout(Duration::from_secs(5), audio_rx.recv())
            .await
            .unwrap()
            .unwrap();
        assert_eq!(af.sample_rate, 48_000);
        assert_eq!(af.channels, 2);

        // Snapshot PNG test using SwH264Decoder
        let tmp_dir = std::env::temp_dir().join("rc_client_integration_test");
        let _ = std::fs::create_dir_all(&tmp_dir);
        let snap_path = tmp_dir.join("snapshot.png");
        let decoded = sess1.snapshot_png(&snap_path).await.unwrap();
        assert_eq!(decoded.width, 160);
        assert_eq!(decoded.height, 120);
        assert!(decoded.has_visual_content());
        assert!(snap_path.is_file());

        // 2. Single-session input + Group Control broadcast across 2 concurrent sessions
        let ids = vec![s1.session_id.clone(), s2.session_id.clone()];

        let touch_res = manager
            .broadcast_touch(
                &ids,
                TouchEventMsg {
                    action: TouchAction::Down,
                    pointer_id: 0,
                    x_norm: 0.5,
                    y_norm: 0.5,
                    pressure: 1.0,
                    screen_w: 160,
                    screen_h: 120,
                },
            )
            .await;
        assert_eq!(touch_res.len(), 2);
        assert!(touch_res.iter().all(|(_, r)| r.is_ok()));

        let key_res = manager
            .broadcast_key(
                &ids,
                KeyEventMsg {
                    action: KeyAction::Down,
                    key_code: 0x04,
                    modifiers: key_modifiers::CTRL,
                    repeat: false,
                },
            )
            .await;
        assert!(key_res.iter().all(|(_, r)| r.is_ok()));

        let text_res = manager
            .broadcast_text(&ids, "Group Hello!".to_string())
            .await;
        assert!(text_res.iter().all(|(_, r)| r.is_ok()));

        let sys_res = manager
            .broadcast_system_action(&ids, SystemActionType::Home)
            .await;
        assert!(sys_res.iter().all(|(_, r)| r.is_ok()));

        // Wait briefly for server tasks to process all 4 P0 messages on both hosts
        tokio::time::sleep(Duration::from_millis(100)).await;
        assert_eq!(host1.received_inputs.lock().unwrap().len(), 4);
        assert_eq!(host2.received_inputs.lock().unwrap().len(), 4);

        // 3. ClipboardSync echo-loop deduplication
        sess1.send_clipboard("hello-clip").await.unwrap();
        let received_clip = tokio::time::timeout(Duration::from_secs(3), clip_rx.recv())
            .await
            .unwrap()
            .unwrap();
        // Both the origin_id echo and same-content hash echo MUST be suppressed;
        // only the genuinely new remote clipboard message should arrive.
        assert_eq!(received_clip.text, "host-reply:hello-clip");
        assert_eq!(received_clip.origin_id, "host-alpha");

        // 4. Chunked File Upload (> 64 KiB, multi-chunk), FileList, and Download with SHA-256 check
        let payload: Vec<u8> = (0..(FILE_CHUNK_SIZE * 2 + 1234))
            .map(|i| (i % 251) as u8)
            .collect();
        let upload_src = tmp_dir.join("upload_test.bin");
        let download_dst = tmp_dir.join("download_test.bin");
        std::fs::write(&upload_src, &payload).unwrap();

        let mut upload_updates = 0usize;
        sess1
            .upload_file(
                &upload_src,
                "/remote/test.bin",
                FileDirection::Upload,
                |_| {
                    upload_updates += 1;
                },
            )
            .await
            .unwrap();
        assert!(
            upload_updates >= 3,
            "multi-chunk upload should report progress"
        );
        assert_eq!(
            host1
                .files
                .lock()
                .unwrap()
                .get("/remote/test.bin")
                .map(Vec::len),
            Some(payload.len())
        );

        let entries = sess1.list_dir("/remote").await.unwrap();
        assert!(entries.iter().any(|e| e.name == "/remote/test.bin"));

        let mut download_updates = 0usize;
        sess1
            .download_file("/remote/test.bin", &download_dst, |_| {
                download_updates += 1;
            })
            .await
            .unwrap();
        assert!(download_updates >= 3);

        let downloaded = std::fs::read(&download_dst).unwrap();
        assert_eq!(downloaded, payload);

        // 5. FileOpReq (mkdir / delete / install_apk_remote)
        sess1.mkdir("/remote/newdir").await.unwrap();
        sess1.delete_path("/remote/newdir").await.unwrap();
        sess1.install_apk_remote("/remote/app.apk").await.unwrap();

        // 6. Metrics check (RTT populated by ping/pong)
        sess1.send_ping().await.unwrap();
        tokio::time::sleep(Duration::from_millis(50)).await;
        let metrics = sess1.metrics();
        assert!(metrics.connected);
        assert!(metrics.video_frames_received >= 1);
        assert!(metrics.audio_frames_received >= 1);
        assert!(metrics.bytes_recv > 0);
        assert!(metrics.bytes_sent > 0);

        // Cleanup
        manager.disconnect_all().await;
        assert!(manager.list_sessions().await.is_empty());
        let _ = std::fs::remove_dir_all(&tmp_dir);
        host1.task.abort();
        host2.task.abort();
    }

    #[tokio::test]
    async fn tofu_fingerprint_mismatch_is_rejected() {
        let host = spawn_mock_tls_host("host-tofu", "112233").await;
        let manager = SessionManager::ephemeral("ctrl-tofu", "TOFU Controller").unwrap();

        // Pre-pin a conflicting fingerprint for `host-tofu`
        manager
            .trust_store()
            .write()
            .await
            .trust_peer("host-tofu", "Old Host", "00:11:22:33", &[7u8; 32])
            .unwrap();

        let res = manager
            .connect_lan(
                host.addr,
                ClientAuth::Pin("112233".to_string()),
                None,
                default_stream_config(),
            )
            .await;
        assert!(
            matches!(
                res,
                Err(ClientError::Security(
                    rc_security::SecurityError::FingerprintMismatch { .. }
                ))
            ),
            "expected FingerprintMismatch, got {res:?}"
        );
        host.task.abort();
    }
}
