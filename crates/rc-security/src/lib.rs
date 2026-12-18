#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

pub mod auth;
pub mod error;
pub mod identity;
pub mod tls;
pub mod trust;

pub use auth::{compute_auth_hmac, generate_pin, generate_random_32, verify_auth_hmac};
pub use error::SecurityError;
pub use identity::{DeviceIdentity, cert_fingerprint_sha256};
pub use tls::{
    build_tls_acceptor, build_tls_connector, default_server_name, ensure_crypto_provider,
    peer_cert_fingerprint,
};
pub use trust::{TrustedPeer, TrustedPeerStore};

#[cfg(test)]
mod tests {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::{TcpListener, TcpStream};

    use super::*;

    #[test]
    fn pin_and_hmac_verification() {
        let pin = generate_pin();
        assert_eq!(pin.len(), 6);
        assert!(pin.chars().all(|c| c.is_ascii_digit()));

        let nonce = generate_random_32();
        let mac = compute_auth_hmac(pin.as_bytes(), &nonce);
        assert!(verify_auth_hmac(pin.as_bytes(), &nonce, &mac));
        assert!(!verify_auth_hmac(b"000000_wrong", &nonce, &mac));
    }

    #[test]
    fn tofu_store_pin_and_mismatch_detection() {
        let mut store = TrustedPeerStore::in_memory();
        let token = generate_random_32();
        store
            .trust_peer("dev-1", "Pixel", "AA:BB:CC", &token)
            .unwrap();

        assert!(store.verify_fingerprint("dev-1", "AA:BB:CC").is_ok());
        assert!(matches!(
            store.verify_fingerprint("dev-1", "FF:EE:DD"),
            Err(SecurityError::FingerprintMismatch { .. })
        ));
        assert_eq!(store.get("dev-1").unwrap().session_token(), Some(token));
        assert!(store.revoke("dev-1").unwrap());
        assert!(store.get("dev-1").is_none());
    }

    #[tokio::test]
    async fn tls13_handshake_with_tofu_pinning() {
        let identity = DeviceIdentity::generate("win-test-host").unwrap();
        let fp = identity.fingerprint.clone();
        let acceptor = build_tls_acceptor(&identity).unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server_task = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            let mut tls = acceptor.accept(stream).await.unwrap();
            let mut buf = [0u8; 4];
            tls.read_exact(&mut buf).await.unwrap();
            assert_eq!(&buf, b"ping");
            tls.write_all(b"pong").await.unwrap();
            tls.flush().await.unwrap();
        });

        // 1. Valid fingerprint succeeds
        let connector = build_tls_connector(Some(fp)).unwrap();
        let stream = TcpStream::connect(addr).await.unwrap();
        let mut tls = connector
            .connect(default_server_name().unwrap(), stream)
            .await
            .unwrap();
        let peer_fp = peer_cert_fingerprint(tls.get_ref().1.peer_certificates()).unwrap();
        assert_eq!(peer_fp, identity.fingerprint);
        tls.write_all(b"ping").await.unwrap();
        tls.flush().await.unwrap();
        let mut resp = [0u8; 4];
        tls.read_exact(&mut resp).await.unwrap();
        assert_eq!(&resp, b"pong");
        server_task.await.unwrap();

        // 2. Wrong fingerprint is rejected during TLS handshake
        let listener2 = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr2 = listener2.local_addr().unwrap();
        let acceptor2 = build_tls_acceptor(&identity).unwrap();
        let server_task2 = tokio::spawn(async move {
            if let Ok((stream, _)) = listener2.accept().await {
                let _ = acceptor2.accept(stream).await;
            }
        });
        let bad_connector = build_tls_connector(Some("00:11:22:33".to_string())).unwrap();
        let stream2 = TcpStream::connect(addr2).await.unwrap();
        let res = bad_connector
            .connect(default_server_name().unwrap(), stream2)
            .await;
        assert!(res.is_err(), "mismatched TOFU fingerprint must fail TLS");
        let _ = server_task2.await;
    }
}
