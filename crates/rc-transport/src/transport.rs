use std::net::SocketAddr;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use bytes::Bytes;
use rc_proto::{
    AuthChallengeMsg, AuthMode, AuthResponseMsg, AuthResultMsg, FRAME_HEADER_LEN, Frame, HelloMsg,
    Message, PROTOCOL_VERSION, Priority, decode_header, decode_payload, encode_frame,
};
use rc_security::{
    build_tls_connector, compute_auth_hmac, default_server_name, generate_random_32,
    peer_cert_fingerprint, verify_auth_hmac,
};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadHalf, WriteHalf};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio_rustls::TlsAcceptor;
use tracing::{debug, trace, warn};

use crate::error::TransportError;

const P0_CAPACITY: usize = 256;
const P1_CAPACITY: usize = 128;
const P2_CAPACITY: usize = 16;
const P3_CAPACITY: usize = 64;

/// Atomic transport telemetry shared between reader, writer, and upper layers.
#[derive(Debug, Default)]
pub struct TransportStats {
    pub bytes_sent: AtomicU64,
    pub bytes_recv: AtomicU64,
    pub frames_sent: AtomicU64,
    pub frames_recv: AtomicU64,
    pub dropped_video_frames: AtomicU64,
    pub last_rtt_us: AtomicU64,
    pub keyframe_needed: AtomicBool,
}

impl TransportStats {
    pub fn snapshot(&self) -> TransportStatsSnapshot {
        TransportStatsSnapshot {
            bytes_sent: self.bytes_sent.load(Ordering::Relaxed),
            bytes_recv: self.bytes_recv.load(Ordering::Relaxed),
            frames_sent: self.frames_sent.load(Ordering::Relaxed),
            frames_recv: self.frames_recv.load(Ordering::Relaxed),
            dropped_video_frames: self.dropped_video_frames.load(Ordering::Relaxed),
            last_rtt_us: self.last_rtt_us.load(Ordering::Relaxed),
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct TransportStatsSnapshot {
    pub bytes_sent: u64,
    pub bytes_recv: u64,
    pub frames_sent: u64,
    pub frames_recv: u64,
    pub dropped_video_frames: u64,
    pub last_rtt_us: u64,
}

/// 4-level priority frame sender (`P0 > P1 > P2 > P3`) backed by a dedicated writer task.
#[derive(Clone)]
pub struct PrioritySender {
    p0_tx: mpsc::Sender<Bytes>,
    p1_tx: mpsc::Sender<Bytes>,
    p2_tx: mpsc::Sender<Bytes>,
    p3_tx: mpsc::Sender<Bytes>,
    seq: Arc<AtomicU32>,
    stats: Arc<TransportStats>,
}

impl PrioritySender {
    /// Send a message routed to its protocol-defined priority queue.
    /// For `VideoFrame`, non-keyframes are dropped if the P2 queue is saturated to preserve low latency.
    pub async fn send(&self, msg: Message) -> Result<(), TransportError> {
        let priority = msg.priority();
        let is_droppable_video = matches!(
            &msg,
            Message::VideoFrame(vf) if !vf.is_keyframe() && !vf.is_codec_config()
        );
        let seq = self.seq.fetch_add(1, Ordering::Relaxed).wrapping_add(1);
        let wire = encode_frame(&Frame::new(seq, msg))?;

        match priority {
            Priority::RealtimeInput => self
                .p0_tx
                .send(wire)
                .await
                .map_err(|_| TransportError::Closed),
            Priority::RealtimeAudioClipboard => {
                // Audio prefers dropping stale packet over blocking capture thread if saturated
                match self.p1_tx.try_send(wire) {
                    Ok(()) => Ok(()),
                    Err(mpsc::error::TrySendError::Full(buf)) => self
                        .p1_tx
                        .send(buf)
                        .await
                        .map_err(|_| TransportError::Closed),
                    Err(mpsc::error::TrySendError::Closed(_)) => Err(TransportError::Closed),
                }
            }
            Priority::VideoStream => {
                if is_droppable_video {
                    match self.p2_tx.try_send(wire) {
                        Ok(()) => Ok(()),
                        Err(mpsc::error::TrySendError::Full(_)) => {
                            self.stats
                                .dropped_video_frames
                                .fetch_add(1, Ordering::Relaxed);
                            self.stats.keyframe_needed.store(true, Ordering::Relaxed);
                            trace!("dropped P-frame on congested P2 queue");
                            Ok(())
                        }
                        Err(mpsc::error::TrySendError::Closed(_)) => Err(TransportError::Closed),
                    }
                } else {
                    self.p2_tx
                        .send(wire)
                        .await
                        .map_err(|_| TransportError::Closed)
                }
            }
            Priority::BulkFile => self
                .p3_tx
                .send(wire)
                .await
                .map_err(|_| TransportError::Closed),
        }
    }

    /// Non-blocking send helper useful from synchronous capture/input callbacks.
    pub fn try_send(&self, msg: Message) -> Result<bool, TransportError> {
        let priority = msg.priority();
        let seq = self.seq.fetch_add(1, Ordering::Relaxed).wrapping_add(1);
        let wire = encode_frame(&Frame::new(seq, msg))?;
        let tx = match priority {
            Priority::RealtimeInput => &self.p0_tx,
            Priority::RealtimeAudioClipboard => &self.p1_tx,
            Priority::VideoStream => &self.p2_tx,
            Priority::BulkFile => &self.p3_tx,
        };
        match tx.try_send(wire) {
            Ok(()) => Ok(true),
            Err(mpsc::error::TrySendError::Full(_)) => {
                if priority == Priority::VideoStream {
                    self.stats
                        .dropped_video_frames
                        .fetch_add(1, Ordering::Relaxed);
                    self.stats.keyframe_needed.store(true, Ordering::Relaxed);
                }
                Ok(false)
            }
            Err(mpsc::error::TrySendError::Closed(_)) => Err(TransportError::Closed),
        }
    }

    pub fn stats(&self) -> Arc<TransportStats> {
        Arc::clone(&self.stats)
    }

    pub fn take_keyframe_needed(&self) -> bool {
        self.stats.keyframe_needed.swap(false, Ordering::Relaxed)
    }
}

/// Async framed reader over any stream half.
pub struct FrameReader<R> {
    reader: R,
    stats: Arc<TransportStats>,
}

impl<R: AsyncRead + Unpin> FrameReader<R> {
    pub async fn read_frame(&mut self) -> Result<Frame, TransportError> {
        let mut hdr_buf = [0u8; FRAME_HEADER_LEN];
        match self.reader.read_exact(&mut hdr_buf).await {
            Ok(_) => {}
            Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => {
                return Err(TransportError::Closed);
            }
            Err(e) => return Err(TransportError::Io(e)),
        }
        let header = decode_header(&hdr_buf)?;
        let payload_len = header.payload_len as usize;
        let mut payload = vec![0u8; payload_len];
        if payload_len > 0 {
            self.reader.read_exact(&mut payload).await.map_err(|e| {
                if e.kind() == std::io::ErrorKind::UnexpectedEof {
                    TransportError::Closed
                } else {
                    TransportError::Io(e)
                }
            })?;
        }
        self.stats
            .bytes_recv
            .fetch_add((FRAME_HEADER_LEN + payload_len) as u64, Ordering::Relaxed);
        self.stats.frames_recv.fetch_add(1, Ordering::Relaxed);

        let message = decode_payload(header.msg_type, &payload)?;
        Ok(Frame {
            seq: header.seq,
            flags: header.flags,
            message,
        })
    }

    pub fn stats(&self) -> Arc<TransportStats> {
        Arc::clone(&self.stats)
    }
}

/// Split any async stream into a [`PrioritySender`] (backed by a Tokio writer task) and [`FrameReader`].
pub fn split_framed<S>(
    stream: S,
) -> (
    PrioritySender,
    FrameReader<ReadHalf<S>>,
    tokio::task::JoinHandle<()>,
)
where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let (read_half, write_half) = tokio::io::split(stream);
    let stats = Arc::new(TransportStats::default());
    let (p0_tx, p0_rx) = mpsc::channel(P0_CAPACITY);
    let (p1_tx, p1_rx) = mpsc::channel(P1_CAPACITY);
    let (p2_tx, p2_rx) = mpsc::channel(P2_CAPACITY);
    let (p3_tx, p3_rx) = mpsc::channel(P3_CAPACITY);

    let writer_stats = Arc::clone(&stats);
    let writer_task = tokio::spawn(run_priority_writer(
        write_half,
        p0_rx,
        p1_rx,
        p2_rx,
        p3_rx,
        writer_stats,
    ));

    let sender = PrioritySender {
        p0_tx,
        p1_tx,
        p2_tx,
        p3_tx,
        seq: Arc::new(AtomicU32::new(0)),
        stats: Arc::clone(&stats),
    };
    let reader = FrameReader {
        reader: read_half,
        stats,
    };
    (sender, reader, writer_task)
}

async fn run_priority_writer<W: AsyncWrite + Unpin>(
    mut writer: WriteHalf<W>,
    mut p0_rx: mpsc::Receiver<Bytes>,
    mut p1_rx: mpsc::Receiver<Bytes>,
    mut p2_rx: mpsc::Receiver<Bytes>,
    mut p3_rx: mpsc::Receiver<Bytes>,
    stats: Arc<TransportStats>,
) {
    loop {
        // Always prioritize P0 > P1 > P2 > P3.
        let next: Option<Bytes> = if let Ok(b) = p0_rx.try_recv() {
            Some(b)
        } else if let Ok(b) = p1_rx.try_recv() {
            Some(b)
        } else if let Ok(b) = p2_rx.try_recv() {
            Some(b)
        } else if let Ok(b) = p3_rx.try_recv() {
            Some(b)
        } else {
            tokio::select! {
                biased;
                v = p0_rx.recv() => v,
                v = p1_rx.recv() => v,
                v = p2_rx.recv() => v,
                v = p3_rx.recv() => v,
            }
        };

        let Some(frame_bytes) = next else {
            debug!("all priority queues closed; stopping writer task");
            break;
        };

        if let Err(e) = writer.write_all(&frame_bytes).await {
            warn!(error = %e, "transport write failed");
            break;
        }
        // Flush immediately when P0 is empty or after any P0/P1/P2 packet to keep latency minimal.
        if let Err(e) = writer.flush().await {
            warn!(error = %e, "transport flush failed");
            break;
        }
        stats
            .bytes_sent
            .fetch_add(frame_bytes.len() as u64, Ordering::Relaxed);
        stats.frames_sent.fetch_add(1, Ordering::Relaxed);
    }
}

/// Connect over TLS 1.3 with TCP_NODELAY and return `(tls_stream, peer_fingerprint)`.
pub async fn connect_tls(
    addr: SocketAddr,
    expected_fingerprint: Option<String>,
) -> Result<(tokio_rustls::client::TlsStream<TcpStream>, Option<String>), TransportError> {
    let tcp = TcpStream::connect(addr).await?;
    let _ = tcp.set_nodelay(true);
    let connector = build_tls_connector(expected_fingerprint)?;
    let tls = connector.connect(default_server_name()?, tcp).await?;
    let fp = peer_cert_fingerprint(tls.get_ref().1.peer_certificates());
    Ok((tls, fp))
}

/// Accept a TLS 1.3 server stream with TCP_NODELAY.
pub async fn accept_tls(
    tcp: TcpStream,
    acceptor: &TlsAcceptor,
) -> Result<tokio_rustls::server::TlsStream<TcpStream>, TransportError> {
    let _ = tcp.set_nodelay(true);
    let tls = acceptor.accept(tcp).await?;
    Ok(tls)
}

/// Connect plain TCP (used for pre-authenticated local ADB loopback tunnels).
pub async fn connect_plain(addr: SocketAddr) -> Result<TcpStream, TransportError> {
    let tcp = TcpStream::connect(addr).await?;
    let _ = tcp.set_nodelay(true);
    Ok(tcp)
}

/// Credentials supplied by a Controller during handshake.
#[derive(Debug, Clone)]
pub enum ClientAuth {
    Pin(String),
    SessionToken([u8; 32]),
    AdbToken(String),
}

/// Outcome of a successful controller handshake.
#[derive(Debug, Clone)]
pub struct ClientHandshakeOutcome {
    pub peer_hello: HelloMsg,
    pub auth_result: AuthResultMsg,
}

/// Perform the client-side `Hello -> AuthChallenge -> AuthResponse -> AuthResult` handshake.
pub async fn client_handshake<R: AsyncRead + Unpin>(
    sender: &PrioritySender,
    reader: &mut FrameReader<R>,
    local_hello: HelloMsg,
    auth: ClientAuth,
) -> Result<ClientHandshakeOutcome, TransportError> {
    sender.send(Message::Hello(local_hello.clone())).await?;

    let mut peer_hello: Option<HelloMsg> = None;
    let challenge = loop {
        let frame = reader.read_frame().await?;
        match frame.message {
            Message::Hello(h) => {
                if h.protocol_version != PROTOCOL_VERSION {
                    return Err(TransportError::Proto(
                        rc_proto::ProtoError::UnsupportedVersion(h.protocol_version),
                    ));
                }
                peer_hello = Some(h);
            }
            Message::AuthChallenge(ch) => break ch,
            _ => return Err(TransportError::UnexpectedHandshake),
        }
    };

    let (auth_mode, hmac_sha256) = match auth {
        ClientAuth::Pin(pin) => (
            AuthMode::Pin,
            compute_auth_hmac(pin.as_bytes(), &challenge.nonce),
        ),
        ClientAuth::SessionToken(tok) => (
            AuthMode::SessionToken,
            compute_auth_hmac(&tok, &challenge.nonce),
        ),
        ClientAuth::AdbToken(tok) => (
            AuthMode::AdbToken,
            compute_auth_hmac(tok.as_bytes(), &challenge.nonce),
        ),
    };

    sender
        .send(Message::AuthResponse(AuthResponseMsg {
            auth_mode,
            hmac_sha256,
            client_device_id: local_hello.device_id,
            client_name: local_hello.device_name,
        }))
        .await?;

    let auth_result = loop {
        let frame = reader.read_frame().await?;
        match frame.message {
            Message::Hello(h) => peer_hello = Some(h),
            Message::AuthResult(res) => break res,
            _ => return Err(TransportError::UnexpectedHandshake),
        }
    };

    if !auth_result.accepted {
        return Err(TransportError::AuthRejected(auth_result.reason));
    }

    let peer_hello = peer_hello.ok_or(TransportError::UnexpectedHandshake)?;
    Ok(ClientHandshakeOutcome {
        peer_hello,
        auth_result,
    })
}

/// Verifier callback for server-side authentication.
pub struct ServerAuthPolicy {
    pub current_pin: Option<String>,
    pub adb_token: Option<String>,
    pub trusted_tokens: Vec<[u8; 32]>,
    pub granted_capabilities: u32,
}

#[derive(Debug, Clone)]
pub struct ServerHandshakeOutcome {
    pub client_hello: HelloMsg,
    pub session_id: u64,
    pub issued_session_token: [u8; 32],
}

/// Perform the server-side `Hello + AuthChallenge -> AuthResponse -> AuthResult` handshake.
pub async fn server_handshake<R: AsyncRead + Unpin>(
    sender: &PrioritySender,
    reader: &mut FrameReader<R>,
    local_hello: HelloMsg,
    policy: &ServerAuthPolicy,
) -> Result<ServerHandshakeOutcome, TransportError> {
    let nonce = generate_random_32();
    let require_pin = policy.current_pin.is_some();

    sender.send(Message::Hello(local_hello)).await?;
    sender
        .send(Message::AuthChallenge(AuthChallengeMsg {
            nonce,
            require_pin,
        }))
        .await?;

    let mut client_hello: Option<HelloMsg> = None;
    let auth_resp = loop {
        let frame = reader.read_frame().await?;
        match frame.message {
            Message::Hello(h) => {
                if h.protocol_version != PROTOCOL_VERSION {
                    return Err(TransportError::Proto(
                        rc_proto::ProtoError::UnsupportedVersion(h.protocol_version),
                    ));
                }
                client_hello = Some(h);
            }
            Message::AuthResponse(r) => break r,
            _ => return Err(TransportError::UnexpectedHandshake),
        }
    };

    let accepted =
        match auth_resp.auth_mode {
            AuthMode::Pin => policy.current_pin.as_deref().is_some_and(|pin| {
                verify_auth_hmac(pin.as_bytes(), &nonce, &auth_resp.hmac_sha256)
            }),
            AuthMode::SessionToken => policy
                .trusted_tokens
                .iter()
                .any(|tok| verify_auth_hmac(tok, &nonce, &auth_resp.hmac_sha256)),
            AuthMode::AdbToken => policy.adb_token.as_deref().is_some_and(|tok| {
                verify_auth_hmac(tok.as_bytes(), &nonce, &auth_resp.hmac_sha256)
            }),
        };

    if !accepted {
        let _ = sender
            .send(Message::AuthResult(AuthResultMsg {
                accepted: false,
                reason: "invalid credentials".to_string(),
                session_id: 0,
                granted_capabilities: 0,
                session_token: [0u8; 32],
            }))
            .await;
        return Err(TransportError::AuthRejected(
            "invalid credentials".to_string(),
        ));
    }

    let session_id = now_micros();
    let issued_token = generate_random_32();
    sender
        .send(Message::AuthResult(AuthResultMsg {
            accepted: true,
            reason: "ok".to_string(),
            session_id,
            granted_capabilities: policy.granted_capabilities,
            session_token: issued_token,
        }))
        .await?;

    let client_hello = client_hello.ok_or(TransportError::UnexpectedHandshake)?;
    Ok(ServerHandshakeOutcome {
        client_hello,
        session_id,
        issued_session_token: issued_token,
    })
}

/// Current UNIX timestamp in microseconds.
pub fn now_micros() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0)
}
