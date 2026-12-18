//! Commercial-grade Windows Host server (`WindowsHostServer`) managing TLS 1.3 TCP sessions,
//! LAN discovery advertising, per-client H.264 video + WASAPI audio pipelines, input injection,
//! bidirectional file transfer, and clipboard sync.

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, RwLock as StdRwLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use rc_discovery::DiscoveryAdvertiser;
use rc_proto::{
    DEFAULT_TCP_PORT, DeviceStateMsg, DisconnectMsg, DiscoveryBeacon, HelloMsg, Message,
    PROTOCOL_VERSION, Platform, StreamConfigMsg, VideoCodec, VideoFrameMsg, capabilities,
    role_flags, video_flags,
};
use rc_security::{
    DeviceIdentity, TrustedPeerStore, build_tls_acceptor, generate_pin, generate_random_32,
};
use rc_transport::{
    FrameReader, PrioritySender, ServerAuthPolicy, accept_tls, now_micros, server_handshake,
    split_framed,
};
use serde::{Deserialize, Serialize};
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::net::TcpListener;
use tokio::sync::{RwLock, mpsc, watch};
use tokio_rustls::TlsAcceptor;
use tracing::{debug, info, trace, warn};

use crate::audio::AudioCaptureThread;
use crate::capture::{
    CaptureThread, compute_target_dimensions, query_primary_screen_size, scale_bgra_bilinear,
};
use crate::clipboard::ClipboardService;
use crate::encoder::{EncoderPreference, create_video_encoder, inspect_annex_b_nals};
use crate::error::HostError;
use crate::files::{FileService, default_file_root};
use crate::input::{InputCommand, InputWorker};

/// Configuration for [`WindowsHostServer`].
#[derive(Debug, Clone)]
pub struct WindowsHostConfig {
    pub bind_addr: SocketAddr,
    pub device_id: String,
    pub device_name: String,
    pub pin: Option<String>,
    pub use_tls: bool,
    pub enable_discovery: bool,
    pub file_root: PathBuf,
    pub dry_run_input: bool,
    pub identity_dir: Option<PathBuf>,
    pub trusted_store_path: Option<PathBuf>,
    pub encoder_preference: EncoderPreference,
}

impl Default for WindowsHostConfig {
    fn default() -> Self {
        let host_name =
            std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows-Host".to_string());
        let rand_bytes = generate_random_32();
        let short_id = format!(
            "win-{:02x}{:02x}{:02x}{:02x}",
            rand_bytes[0], rand_bytes[1], rand_bytes[2], rand_bytes[3]
        );
        Self {
            bind_addr: SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), DEFAULT_TCP_PORT),
            device_id: short_id,
            device_name: host_name,
            pin: None,
            use_tls: true,
            enable_discovery: true,
            file_root: default_file_root(),
            dry_run_input: false,
            identity_dir: None,
            trusted_store_path: None,
            encoder_preference: EncoderPreference::Software,
        }
    }
}

/// Metadata describing a connected Controller session.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConnectedClientInfo {
    pub session_id: u64,
    pub device_id: String,
    pub device_name: String,
    pub platform: Platform,
    pub peer_addr: SocketAddr,
    pub connected_at_ms: u64,
}

struct ActiveSessionEntry {
    info: ConnectedClientInfo,
    sender: PrioritySender,
    kick_tx: watch::Sender<bool>,
}

struct SharedServerState {
    device_id: String,
    device_name: String,
    fingerprint: String,
    pin: StdRwLock<String>,
    file_root: PathBuf,
    dry_run_input: bool,
    encoder_preference: EncoderPreference,
    trusted_store: RwLock<TrustedPeerStore>,
    sessions: RwLock<HashMap<u64, ActiveSessionEntry>>,
    clipboard: Arc<ClipboardService>,
}

/// Control handle for a running [`WindowsHostServer`].
pub struct HostHandle {
    local_addr: SocketAddr,
    state: Arc<SharedServerState>,
    shutdown_tx: watch::Sender<bool>,
    accept_task: tokio::task::JoinHandle<()>,
    clipboard_task: tokio::task::JoinHandle<()>,
    discovery: Option<DiscoveryAdvertiser>,
}

impl HostHandle {
    pub fn local_addr(&self) -> SocketAddr {
        self.local_addr
    }

    pub fn pin(&self) -> String {
        self.state.pin.read().map(|g| g.clone()).unwrap_or_default()
    }

    pub fn fingerprint(&self) -> &str {
        &self.state.fingerprint
    }

    pub fn device_id(&self) -> &str {
        &self.state.device_id
    }

    pub fn clipboard_service(&self) -> Arc<ClipboardService> {
        Arc::clone(&self.state.clipboard)
    }

    pub async fn connected_clients(&self) -> Vec<ConnectedClientInfo> {
        self.state
            .sessions
            .read()
            .await
            .values()
            .map(|entry| entry.info.clone())
            .collect()
    }

    pub async fn kick_client(&self, session_id: u64) -> bool {
        let entry = self
            .state
            .sessions
            .read()
            .await
            .get(&session_id)
            .map(|e| e.kick_tx.clone());
        if let Some(kick_tx) = entry {
            let _ = kick_tx.send(true);
            true
        } else {
            false
        }
    }

    pub fn rotate_pin(&self) -> String {
        let new_pin = generate_pin();
        if let Ok(mut guard) = self.state.pin.write() {
            *guard = new_pin.clone();
        }
        new_pin
    }

    pub fn set_pin(&self, new_pin: String) {
        if let Ok(mut guard) = self.state.pin.write() {
            *guard = new_pin;
        }
    }

    pub async fn stop(self) {
        let _ = self.shutdown_tx.send(true);
        if let Some(adv) = self.discovery {
            adv.stop().await;
        }
        let _ = self.clipboard_task.await;
        let _ = self.accept_task.await;
    }
}

/// Entrypoint for launching the Windows Host server.
pub struct WindowsHostServer;

impl WindowsHostServer {
    pub async fn start(config: WindowsHostConfig) -> Result<HostHandle, HostError> {
        let identity = match &config.identity_dir {
            Some(dir) => DeviceIdentity::load_or_generate(dir, &config.device_id)?,
            None => DeviceIdentity::generate(&config.device_id)?,
        };
        let tls_acceptor = if config.use_tls {
            Some(build_tls_acceptor(&identity)?)
        } else {
            None
        };

        let trusted_store = match &config.trusted_store_path {
            Some(path) => TrustedPeerStore::load(path)?,
            None => TrustedPeerStore::in_memory(),
        };

        let listener = TcpListener::bind(config.bind_addr).await?;
        let local_addr = listener.local_addr()?;

        let initial_pin = config.pin.unwrap_or_else(generate_pin);
        let clipboard = Arc::new(ClipboardService::new(
            config.device_id.clone(),
            config.dry_run_input,
        ));

        let discovery = if config.enable_discovery {
            let beacon = DiscoveryBeacon {
                device_id: config.device_id.clone(),
                device_name: config.device_name.clone(),
                platform: "windows".to_string(),
                role_flags: role_flags::HOST,
                tcp_port: local_addr.port(),
                capabilities: capabilities::ALL_WINDOWS_HOST,
                cert_fingerprint: identity.fingerprint.clone(),
            };
            match DiscoveryAdvertiser::start_default(beacon) {
                Ok(adv) => Some(adv),
                Err(e) => {
                    warn!(error = %e, "failed to start LAN discovery advertiser; continuing without discovery");
                    None
                }
            }
        } else {
            None
        };

        let state = Arc::new(SharedServerState {
            device_id: config.device_id,
            device_name: config.device_name,
            fingerprint: identity.fingerprint,
            pin: StdRwLock::new(initial_pin),
            file_root: config.file_root,
            dry_run_input: config.dry_run_input,
            encoder_preference: config.encoder_preference,
            trusted_store: RwLock::new(trusted_store),
            sessions: RwLock::new(HashMap::new()),
            clipboard,
        });

        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let clipboard_task = tokio::spawn(run_clipboard_monitor(
            Arc::clone(&state),
            shutdown_rx.clone(),
        ));
        let accept_task = tokio::spawn(run_accept_loop(
            listener,
            tls_acceptor,
            Arc::clone(&state),
            shutdown_rx,
        ));

        info!(
            %local_addr,
            device_id = %state.device_id,
            use_tls = config.use_tls,
            "WindowsHostServer started"
        );

        Ok(HostHandle {
            local_addr,
            state,
            shutdown_tx,
            accept_task,
            clipboard_task,
            discovery,
        })
    }
}

async fn run_clipboard_monitor(
    state: Arc<SharedServerState>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let mut ticker = tokio::time::interval(Duration::from_millis(350));
    loop {
        tokio::select! {
            _ = ticker.tick() => {
                // Skip polling Win32 clipboard if nobody is connected.
                if state.sessions.read().await.is_empty() {
                    continue;
                }
                let clip = Arc::clone(&state.clipboard);
                let poll_res = tokio::task::spawn_blocking(move || clip.poll_local_change()).await;
                if let Ok(Ok(Some(sync_msg))) = poll_res {
                    let senders: Vec<PrioritySender> = state
                        .sessions
                        .read()
                        .await
                        .values()
                        .map(|e| e.sender.clone())
                        .collect();
                    for tx in senders {
                        let _ = tx.try_send(Message::ClipboardSync(sync_msg.clone()));
                    }
                }
            }
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
        }
    }
}

async fn run_accept_loop(
    listener: TcpListener,
    tls_acceptor: Option<TlsAcceptor>,
    state: Arc<SharedServerState>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    loop {
        tokio::select! {
            accept_res = listener.accept() => {
                match accept_res {
                    Ok((tcp, peer_addr)) => {
                        let _ = tcp.set_nodelay(true);
                        let state_conn = Arc::clone(&state);
                        let acceptor_conn = tls_acceptor.clone();
                        let shutdown_conn = shutdown_rx.clone();
                        tokio::spawn(async move {
                            if let Some(acceptor) = acceptor_conn {
                                match accept_tls(tcp, &acceptor).await {
                                    Ok(tls_stream) => {
                                        handle_client_stream(tls_stream, peer_addr, state_conn, shutdown_conn).await;
                                    }
                                    Err(e) => {
                                        warn!(%peer_addr, error = %e, "TLS accept failed");
                                    }
                                }
                            } else {
                                handle_client_stream(tcp, peer_addr, state_conn, shutdown_conn).await;
                            }
                        });
                    }
                    Err(e) => {
                        warn!(error = %e, "TCP accept error");
                        tokio::time::sleep(Duration::from_millis(50)).await;
                    }
                }
            }
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
        }
    }

    // Kick all remaining sessions on server shutdown.
    let kicks: Vec<watch::Sender<bool>> = state
        .sessions
        .read()
        .await
        .values()
        .map(|e| e.kick_tx.clone())
        .collect();
    for k in kicks {
        let _ = k.send(true);
    }
}

async fn handle_client_stream<S>(
    stream: S,
    peer_addr: SocketAddr,
    state: Arc<SharedServerState>,
    mut shutdown_rx: watch::Receiver<bool>,
) where
    S: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let (sender, mut reader, writer_task) = split_framed(stream);
    let (screen_w, screen_h) = query_primary_screen_size();

    let local_hello = HelloMsg {
        protocol_version: PROTOCOL_VERSION,
        device_id: state.device_id.clone(),
        device_name: state.device_name.clone(),
        platform: Platform::Windows,
        role_flags: role_flags::HOST,
        capabilities: capabilities::ALL_WINDOWS_HOST,
        screen_width: screen_w,
        screen_height: screen_h,
        rotation: 0,
        cert_fingerprint: state.fingerprint.clone(),
    };

    let current_pin = state.pin.read().map(|g| g.clone()).ok();
    let trusted_tokens: Vec<[u8; 32]> = state
        .trusted_store
        .read()
        .await
        .list()
        .into_iter()
        .filter_map(|p| p.session_token())
        .collect();

    let policy = ServerAuthPolicy {
        current_pin,
        adb_token: None,
        trusted_tokens,
        granted_capabilities: capabilities::ALL_WINDOWS_HOST,
    };

    let outcome = match server_handshake(&sender, &mut reader, local_hello, &policy).await {
        Ok(o) => o,
        Err(e) => {
            warn!(%peer_addr, error = %e, "client handshake rejected or failed");
            drop(sender);
            let _ = writer_task.await;
            return;
        }
    };

    let session_id = outcome.session_id;
    let client_id = outcome.client_hello.device_id.clone();
    let client_name = outcome.client_hello.device_name.clone();

    // Persist peer session token so seamless SessionToken reconnect works.
    {
        let mut store = state.trusted_store.write().await;
        if let Err(e) = store.trust_peer(
            client_id.clone(),
            client_name.clone(),
            outcome.client_hello.cert_fingerprint.clone(),
            &outcome.issued_session_token,
        ) {
            warn!(session_id, error = %e, "failed to persist trusted peer token");
        }
    }

    let (kick_tx, mut kick_rx) = watch::channel(false);
    let client_info = ConnectedClientInfo {
        session_id,
        device_id: client_id.clone(),
        device_name: client_name.clone(),
        platform: outcome.client_hello.platform,
        peer_addr,
        connected_at_ms: now_ms(),
    };

    state.sessions.write().await.insert(
        session_id,
        ActiveSessionEntry {
            info: client_info,
            sender: sender.clone(),
            kick_tx,
        },
    );

    info!(session_id, peer_id = %client_id, %peer_addr, "client authenticated");

    let _ = sender
        .send(Message::DeviceState(DeviceStateMsg {
            width: screen_w,
            height: screen_h,
            rotation: 0,
            screen_on: true,
            battery_pct: 100,
        }))
        .await;

    let input_worker = match InputWorker::spawn(state.dry_run_input) {
        Ok(w) => Some(w),
        Err(e) => {
            warn!(session_id, error = %e, "failed to start input worker");
            None
        }
    };

    let mut file_service = FileService::new(state.file_root.clone());
    let mut video_pipeline: Option<VideoPipeline> = None;
    let mut audio_pipeline: Option<AudioPipeline> = None;

    run_session_loop(
        session_id,
        &state,
        &sender,
        &mut reader,
        &mut kick_rx,
        &mut shutdown_rx,
        input_worker.as_ref(),
        &mut file_service,
        &mut video_pipeline,
        &mut audio_pipeline,
    )
    .await;

    // Teardown order: stop capture/encode/audio/input pipelines, clean partial uploads, remove session.
    if let Some(vp) = video_pipeline.take() {
        vp.stop().await;
    }
    if let Some(ap) = audio_pipeline.take() {
        ap.stop().await;
    }
    if let Some(iw) = input_worker {
        iw.stop();
    }
    file_service.cleanup().await;
    state.sessions.write().await.remove(&session_id);
    drop(sender);
    let _ = writer_task.await;
    info!(session_id, peer_id = %client_id, "client session closed");
}

#[allow(clippy::too_many_arguments)]
async fn run_session_loop<R: AsyncRead + Unpin>(
    session_id: u64,
    state: &Arc<SharedServerState>,
    sender: &PrioritySender,
    reader: &mut FrameReader<R>,
    kick_rx: &mut watch::Receiver<bool>,
    shutdown_rx: &mut watch::Receiver<bool>,
    input_worker: Option<&InputWorker>,
    file_service: &mut FileService,
    video_pipeline: &mut Option<VideoPipeline>,
    audio_pipeline: &mut Option<AudioPipeline>,
) {
    let mut input_events_received: u64 = 0;
    loop {
        tokio::select! {
            frame_res = reader.read_frame() => {
                let frame = match frame_res {
                    Ok(f) => f,
                    Err(e) => {
                        debug!(session_id, error = %e, "client reader ended");
                        break;
                    }
                };
                match frame.message {
                    Message::Ping(ping) => {
                        let _ = sender
                            .send(Message::Pong(rc_proto::PongMsg {
                                client_timestamp_us: ping.client_timestamp_us,
                                server_timestamp_us: now_micros(),
                            }))
                            .await;
                    }
                    Message::StreamConfig(cfg) => {
                        info!(
                            session_id,
                            width = cfg.width,
                            height = cfg.height,
                            fps = cfg.fps,
                            bitrate_kbps = cfg.bitrate_kbps,
                            audio_enabled = cfg.audio_enabled,
                            "applying StreamConfig"
                        );
                        if let Some(old_vp) = video_pipeline.take() {
                            old_vp.stop().await;
                        }
                        match VideoPipeline::start(
                            cfg.clone(),
                            state.encoder_preference,
                            sender.clone(),
                        ) {
                            Ok(vp) => *video_pipeline = Some(vp),
                            Err(e) => warn!(session_id, error = %e, "failed to start video pipeline"),
                        }

                        if cfg.audio_enabled {
                            if audio_pipeline.is_none() {
                                match AudioPipeline::start(sender.clone()) {
                                    Ok(ap) => *audio_pipeline = Some(ap),
                                    Err(e) => warn!(session_id, error = %e, "WASAPI audio unavailable; continuing with video"),
                                }
                            }
                        } else if let Some(old_ap) = audio_pipeline.take() {
                            old_ap.stop().await;
                        }
                    }
                    Message::RequestKeyframe(_) => {
                        if let Some(vp) = video_pipeline.as_ref() {
                            vp.request_keyframe();
                        }
                    }
                    Message::TouchEvent(ev) => {
                        input_events_received += 1;
                        if input_events_received == 1 || input_events_received.is_multiple_of(25) {
                            info!(session_id, input_events_received, kind = "touch", "received remote input");
                        }
                        if let Some(iw) = input_worker {
                            iw.try_enqueue(InputCommand::Touch(ev));
                        }
                    }
                    Message::MouseEvent(ev) => {
                        input_events_received += 1;
                        if input_events_received == 1 || input_events_received.is_multiple_of(25) {
                            info!(session_id, input_events_received, kind = "mouse", "received remote input");
                        }
                        if let Some(iw) = input_worker {
                            iw.try_enqueue(InputCommand::Mouse(ev));
                        }
                    }
                    Message::KeyEvent(ev) => {
                        input_events_received += 1;
                        if input_events_received == 1 || input_events_received.is_multiple_of(25) {
                            info!(session_id, input_events_received, kind = "key", "received remote input");
                        }
                        if let Some(iw) = input_worker {
                            iw.try_enqueue(InputCommand::Key(ev));
                        }
                    }
                    Message::TextInput(ev) => {
                        input_events_received += 1;
                        info!(session_id, input_events_received, kind = "text", "received remote input");
                        if let Some(iw) = input_worker {
                            iw.try_enqueue(InputCommand::Text(ev));
                        }
                    }
                    Message::SystemAction(ev) => {
                        input_events_received += 1;
                        info!(session_id, input_events_received, kind = "system_action", action = ?ev.action, "received remote input");
                        if let Some(iw) = input_worker {
                            iw.try_enqueue(InputCommand::SystemAction(ev));
                        }
                    }
                    Message::ClipboardSync(msg) => {
                        let clip = Arc::clone(&state.clipboard);
                        let msg_clone = msg.clone();
                        let applied = tokio::task::spawn_blocking(move || clip.apply_remote(&msg_clone))
                            .await
                            .ok()
                            .and_then(Result::ok)
                            .unwrap_or(false);
                        if applied {
                            // Relay clipboard update to other connected clients if any.
                            let others: Vec<PrioritySender> = state
                                .sessions
                                .read()
                                .await
                                .iter()
                                .filter(|(id, _)| **id != session_id)
                                .map(|(_, e)| e.sender.clone())
                                .collect();
                            for tx in others {
                                let _ = tx.try_send(Message::ClipboardSync(msg.clone()));
                            }
                        }
                    }
                    Message::FileListReq(req) => {
                        file_service.handle_file_list(req, sender).await;
                    }
                    Message::FileOpReq(req) => {
                        file_service.handle_file_op(req, sender).await;
                    }
                    Message::FileTransferInit(init) => {
                        file_service.handle_transfer_init(init, sender).await;
                    }
                    Message::FileTransferChunk(chunk) => {
                        file_service.handle_transfer_chunk(chunk, sender).await;
                    }
                    Message::Disconnect(d) => {
                        info!(session_id, code = d.code, reason = %d.reason, "client sent Disconnect");
                        break;
                    }
                    other => {
                        trace!(session_id, msg_type = ?other.msg_type(), "ignoring unhandled message");
                    }
                }
            }
            res = kick_rx.changed() => {
                if res.is_err() || *kick_rx.borrow() {
                    let _ = sender
                        .send(Message::Disconnect(DisconnectMsg {
                            code: 4000,
                            reason: "kicked by host".to_string(),
                        }))
                        .await;
                    break;
                }
            }
            res = shutdown_rx.changed() => {
                if res.is_err() || *shutdown_rx.borrow() {
                    let _ = sender
                        .send(Message::Disconnect(DisconnectMsg {
                            code: 1001,
                            reason: "host shutting down".to_string(),
                        }))
                        .await;
                    break;
                }
            }
        }
    }
}

/// Manages dedicated capture (`"win-capture"`) + encode (`"win-encode"`) OS threads
/// and an async forwarder task pushing `VideoFrameMsg` into [`PrioritySender`].
struct VideoPipeline {
    stop_flag: Arc<AtomicBool>,
    force_keyframe: Arc<AtomicBool>,
    capture_thread: Option<CaptureThread>,
    encode_thread: Option<std::thread::JoinHandle<()>>,
    forward_task: tokio::task::JoinHandle<()>,
}

impl VideoPipeline {
    fn start(
        cfg: StreamConfigMsg,
        preference: EncoderPreference,
        sender: PrioritySender,
    ) -> Result<Self, HostError> {
        let fps = cfg.fps.clamp(1, 60);
        let bitrate_bps = cfg.bitrate_kbps.clamp(200, 50_000) * 1000;
        let stop_flag = Arc::new(AtomicBool::new(false));
        let force_keyframe = Arc::new(AtomicBool::new(true));

        let (capture_thread, mut raw_rx) = CaptureThread::spawn(fps)?;
        let (encoded_tx, mut encoded_rx) = mpsc::channel::<VideoFrameMsg>(4);

        let sender_stats = sender.clone();
        let stop_enc = Arc::clone(&stop_flag);
        let force_kf_enc = Arc::clone(&force_keyframe);

        let encode_thread = std::thread::Builder::new()
            .name("win-encode".to_string())
            .spawn(move || {
                let mut encoder: Option<Box<dyn crate::encoder::VideoEncoder>> = None;
                let mut scaled_buf: Vec<u8> = Vec::new();
                let mut current_dims: (u32, u32) = (0, 0);

                while !stop_enc.load(Ordering::Relaxed) {
                    let Some(frame) = raw_rx.blocking_recv() else {
                        break;
                    };

                    let (dst_w, dst_h) =
                        compute_target_dimensions(frame.width, frame.height, cfg.width, cfg.height);
                    if encoder.is_none() || current_dims != (dst_w, dst_h) {
                        match create_video_encoder(
                            preference,
                            dst_w,
                            dst_h,
                            f32::from(fps),
                            bitrate_bps,
                        ) {
                            Ok(enc) => {
                                info!(
                                    encoder = enc.name(),
                                    width = dst_w,
                                    height = dst_h,
                                    fps,
                                    bitrate_bps,
                                    "initialized session video encoder"
                                );
                                encoder = Some(enc);
                                current_dims = (dst_w, dst_h);
                                force_kf_enc.store(true, Ordering::Relaxed);
                            }
                            Err(e) => {
                                warn!(error = %e, "failed to create video encoder");
                                break;
                            }
                        }
                    }

                    let encode_input: &[u8] = if frame.width == dst_w && frame.height == dst_h {
                        &frame.bgra
                    } else {
                        if let Err(e) = scale_bgra_bilinear(
                            &frame.bgra,
                            frame.width,
                            frame.height,
                            dst_w,
                            dst_h,
                            &mut scaled_buf,
                        ) {
                            warn!(error = %e, "frame downscale failed");
                            continue;
                        }
                        &scaled_buf
                    };

                    let need_kf = force_kf_enc.swap(false, Ordering::Relaxed)
                        || sender_stats.take_keyframe_needed();

                    let Some(enc) = encoder.as_mut() else {
                        continue;
                    };

                    match enc.encode_bgra(encode_input, need_kf) {
                        Ok(Some(pkt)) => {
                            let (has_cfg, has_idr) = inspect_annex_b_nals(&pkt.data);
                            let mut frame_flags = 0u8;
                            if pkt.is_keyframe || has_idr {
                                frame_flags |= video_flags::KEYFRAME;
                            }
                            if has_cfg {
                                frame_flags |= video_flags::CODEC_CONFIG;
                            }
                            let msg = VideoFrameMsg {
                                codec: VideoCodec::H264,
                                frame_flags,
                                pts_us: frame.timestamp_us,
                                width: dst_w,
                                height: dst_h,
                                rotation: 0,
                                data: pkt.data,
                            };

                            if msg.is_keyframe() || msg.is_codec_config() {
                                if encoded_tx.blocking_send(msg).is_err() {
                                    break;
                                }
                            } else {
                                match encoded_tx.try_send(msg) {
                                    Ok(()) => {}
                                    Err(mpsc::error::TrySendError::Full(_)) => {
                                        force_kf_enc.store(true, Ordering::Relaxed);
                                        trace!("video forward channel full; dropping P-frame and scheduling IDR");
                                    }
                                    Err(mpsc::error::TrySendError::Closed(_)) => break,
                                }
                            }
                        }
                        Ok(None) => {}
                        Err(e) => {
                            warn!(error = %e, "video frame encode failed");
                        }
                    }
                }
                debug!("win-encode OS thread exiting");
            })
            .map_err(|e| HostError::Encoder(format!("failed to spawn win-encode thread: {e}")))?;

        let forward_task = tokio::spawn(async move {
            while let Some(vf) = encoded_rx.recv().await {
                if sender.send(Message::VideoFrame(vf)).await.is_err() {
                    break;
                }
            }
        });

        Ok(Self {
            stop_flag,
            force_keyframe,
            capture_thread: Some(capture_thread),
            encode_thread: Some(encode_thread),
            forward_task,
        })
    }

    fn request_keyframe(&self) {
        self.force_keyframe.store(true, Ordering::Relaxed);
    }

    async fn stop(mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        if let Some(cap) = self.capture_thread.take() {
            let _ = tokio::task::spawn_blocking(move || cap.stop()).await;
        }
        if let Some(enc) = self.encode_thread.take() {
            let _ = tokio::task::spawn_blocking(move || {
                let _ = enc.join();
            })
            .await;
        }
        self.forward_task.abort();
        let _ = self.forward_task.await;
    }
}

/// Manages dedicated WASAPI loopback OS thread and async forwarder task.
struct AudioPipeline {
    capture_thread: Option<AudioCaptureThread>,
    forward_task: tokio::task::JoinHandle<()>,
}

impl AudioPipeline {
    fn start(sender: PrioritySender) -> Result<Self, HostError> {
        let (capture_thread, mut audio_rx) = AudioCaptureThread::spawn()?;
        let forward_task = tokio::spawn(async move {
            while let Some(af) = audio_rx.recv().await {
                if sender.send(Message::AudioFrame(af)).await.is_err() {
                    break;
                }
            }
        });
        Ok(Self {
            capture_thread: Some(capture_thread),
            forward_task,
        })
    }

    async fn stop(mut self) {
        if let Some(cap) = self.capture_thread.take() {
            let _ = tokio::task::spawn_blocking(move || cap.stop()).await;
        }
        self.forward_task.abort();
        let _ = self.forward_task.await;
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}
