#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

pub mod error;
pub mod path;
pub mod transport;

pub use error::TransportError;
pub use path::sanitize_path;
pub use transport::{
    ClientAuth, ClientHandshakeOutcome, FrameReader, PrioritySender, ServerAuthPolicy,
    ServerHandshakeOutcome, TransportStats, TransportStatsSnapshot, accept_tls, client_handshake,
    connect_plain, connect_tls, now_micros, server_handshake, split_framed,
};

#[cfg(test)]
mod tests {
    use std::path::Path;

    use bytes::Bytes;
    use rc_proto::{
        FileTransferChunkMsg, HelloMsg, Message, PROTOCOL_VERSION, Platform, TouchAction,
        TouchEventMsg, capabilities, role_flags,
    };
    use rc_security::{DeviceIdentity, build_tls_acceptor};
    use tokio::net::TcpListener;

    use super::*;

    fn sample_hello(id: &str) -> HelloMsg {
        HelloMsg {
            protocol_version: PROTOCOL_VERSION,
            device_id: id.to_string(),
            device_name: id.to_string(),
            platform: Platform::Windows,
            role_flags: role_flags::HOST | role_flags::CONTROLLER,
            capabilities: capabilities::ALL_WINDOWS_HOST,
            screen_width: 1920,
            screen_height: 1080,
            rotation: 0,
            cert_fingerprint: String::new(),
        }
    }

    #[test]
    fn path_sanitizer_blocks_traversal() {
        let root = Path::new("/sandbox");
        assert!(sanitize_path(root, "docs/readme.txt").is_ok());
        assert!(sanitize_path(root, "/nested/a/../b.txt").is_ok());
        assert!(sanitize_path(root, "../escape.txt").is_err());
        assert!(sanitize_path(root, "a/../../escape.txt").is_err());
        assert!(sanitize_path(root, "bad\0name").is_err());
    }

    #[tokio::test]
    async fn tls_handshake_pin_reject_accept_and_token_reconnect() {
        let id = DeviceIdentity::generate("host-1").unwrap();
        let fp = id.fingerprint.clone();
        let acceptor = build_tls_acceptor(&id).unwrap();
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            let mut trusted = Vec::new();
            // 1. Expect wrong PIN
            let (tcp1, _) = listener.accept().await.unwrap();
            let tls1 = accept_tls(tcp1, &acceptor).await.unwrap();
            let (tx1, mut rx1, _w1) = split_framed(tls1);
            let policy1 = ServerAuthPolicy {
                current_pin: Some("123456".to_string()),
                adb_token: None,
                trusted_tokens: trusted.clone(),
                granted_capabilities: capabilities::ALL_WINDOWS_HOST,
            };
            assert!(
                server_handshake(&tx1, &mut rx1, sample_hello("host-1"), &policy1)
                    .await
                    .is_err()
            );

            // 2. Expect right PIN -> issues session_token
            let (tcp2, _) = listener.accept().await.unwrap();
            let tls2 = accept_tls(tcp2, &acceptor).await.unwrap();
            let (tx2, mut rx2, _w2) = split_framed(tls2);
            let out2 = server_handshake(&tx2, &mut rx2, sample_hello("host-1"), &policy1)
                .await
                .unwrap();
            trusted.push(out2.issued_session_token);

            // 3. Reconnect with trusted token (even with different PIN)
            let (tcp3, _) = listener.accept().await.unwrap();
            let tls3 = accept_tls(tcp3, &acceptor).await.unwrap();
            let (tx3, mut rx3, _w3) = split_framed(tls3);
            let policy3 = ServerAuthPolicy {
                current_pin: Some("999999".to_string()),
                adb_token: None,
                trusted_tokens: trusted,
                granted_capabilities: capabilities::ALL_WINDOWS_HOST,
            };
            let _out3 = server_handshake(&tx3, &mut rx3, sample_hello("host-1"), &policy3)
                .await
                .unwrap();
        });

        // 1. Wrong PIN fails
        let (tls1, _) = connect_tls(addr, Some(fp.clone())).await.unwrap();
        let (tx1, mut rx1, _w1) = split_framed(tls1);
        let res1 = client_handshake(
            &tx1,
            &mut rx1,
            sample_hello("ctrl-1"),
            ClientAuth::Pin("000000".to_string()),
        )
        .await;
        assert!(matches!(res1, Err(TransportError::AuthRejected(_))));

        // 2. Right PIN succeeds
        let (tls2, _) = connect_tls(addr, Some(fp.clone())).await.unwrap();
        let (tx2, mut rx2, _w2) = split_framed(tls2);
        let out2 = client_handshake(
            &tx2,
            &mut rx2,
            sample_hello("ctrl-1"),
            ClientAuth::Pin("123456".to_string()),
        )
        .await
        .unwrap();
        let token = out2.auth_result.session_token;

        // 3. SessionToken reconnect succeeds
        let (tls3, _) = connect_tls(addr, Some(fp)).await.unwrap();
        let (tx3, mut rx3, _w3) = split_framed(tls3);
        let out3 = client_handshake(
            &tx3,
            &mut rx3,
            sample_hello("ctrl-1"),
            ClientAuth::SessionToken(token),
        )
        .await
        .unwrap();
        assert!(out3.auth_result.accepted);

        server.await.unwrap();
    }

    #[tokio::test]
    async fn p0_input_preempts_p3_bulk_file_chunks() {
        let (client_io, server_io) = tokio::io::duplex(64 * 1024);
        let (tx, _rx_c, _wc) = split_framed(client_io);
        let (_tx_s, mut rx, _ws) = split_framed(server_io);

        // Enqueue 20 P3 file chunks and 1 P0 touch event
        let chunk = Bytes::from(vec![0xABu8; 4096]);
        for i in 0..20u64 {
            tx.send(Message::FileTransferChunk(FileTransferChunkMsg {
                transfer_id: 1,
                offset: i * 4096,
                is_last: i == 19,
                data: chunk.clone(),
            }))
            .await
            .unwrap();
        }
        tx.send(Message::TouchEvent(TouchEventMsg {
            action: TouchAction::Down,
            pointer_id: 0,
            x_norm: 0.5,
            y_norm: 0.5,
            pressure: 1.0,
            screen_w: 1080,
            screen_h: 2340,
        }))
        .await
        .unwrap();

        let mut touch_pos = None;
        for idx in 0..21 {
            let f = rx.read_frame().await.unwrap();
            if matches!(f.message, Message::TouchEvent(_)) {
                touch_pos = Some(idx);
            }
        }
        assert!(touch_pos.is_some(), "touch event must arrive");
        assert!(
            touch_pos.unwrap() < 20,
            "P0 touch event should preempt remaining P3 chunks (arrived at {})",
            touch_pos.unwrap()
        );
    }
}
