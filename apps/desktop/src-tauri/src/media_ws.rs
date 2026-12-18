//! Local loopback binary WebSocket media bridge (`127.0.0.1:0`) streaming live
//! H.264/H.265 Annex-B video frames, PCM audio frames, and JSON events directly
//! to WebView2 with zero base64 overhead.

use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{Context, Result};
use bytes::{BufMut, BytesMut};
use futures_util::{SinkExt, StreamExt};
use rc_client::{SessionManager, SessionMetrics};
use rc_proto::{AudioFrameMsg, ClipboardSyncMsg, DeviceStateMsg, VideoFrameMsg};
use serde::{Deserialize, Serialize};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{broadcast, watch};
use tokio_tungstenite::accept_hdr_async;
use tokio_tungstenite::tungstenite::Message as WsMessage;
use tokio_tungstenite::tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tracing::{debug, info, trace, warn};

/// Binary packet type tag for H.264/H.265 Annex-B video frames.
pub const PACKET_TYPE_VIDEO: u8 = 0x01;
/// Binary packet type tag for PCM_S16LE audio frames.
pub const PACKET_TYPE_AUDIO: u8 = 0x02;
/// Binary packet type tag for UTF-8 JSON telemetry / clipboard / device-state events.
pub const PACKET_TYPE_EVENT: u8 = 0x03;

/// Fixed byte length of the video packet header before Annex-B payload bytes.
/// `[0x01][codec: u8][flags: u8][width: u32 BE][height: u32 BE][rotation: u16 BE][pts_us: u64 BE]`
pub const VIDEO_PACKET_HEADER_LEN: usize = 21;

/// Fixed byte length of the audio packet header before PCM_S16LE payload bytes.
/// `[0x02][sample_rate: u32 BE][channels: u8]`
pub const AUDIO_PACKET_HEADER_LEN: usize = 6;

const TELEMETRY_INTERVAL: Duration = Duration::from_millis(500);

/// JSON event payloads sent after the `0x03` event packet tag.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum MediaEventPayload {
    Telemetry {
        metrics: SessionMetrics,
    },
    Clipboard {
        origin_id: String,
        text: String,
    },
    DeviceState {
        width: u32,
        height: u32,
        rotation: u16,
        screen_on: bool,
        battery_pct: u8,
    },
    Disconnected {
        reason: String,
    },
}

impl MediaEventPayload {
    pub fn from_device_state(state: &DeviceStateMsg) -> Self {
        Self::DeviceState {
            width: state.width,
            height: state.height,
            rotation: state.rotation,
            screen_on: state.screen_on,
            battery_pct: state.battery_pct,
        }
    }

    pub fn from_clipboard(clip: &ClipboardSyncMsg) -> Self {
        Self::Clipboard {
            origin_id: clip.origin_id.clone(),
            text: clip.text.clone(),
        }
    }
}

/// Encode a [`VideoFrameMsg`] into the zero-base64 binary WebSocket wire format.
pub fn encode_video_packet(frame: &VideoFrameMsg) -> Vec<u8> {
    let mut buf = BytesMut::with_capacity(VIDEO_PACKET_HEADER_LEN + frame.data.len());
    buf.put_u8(PACKET_TYPE_VIDEO);
    buf.put_u8(frame.codec as u8);
    buf.put_u8(frame.frame_flags);
    buf.put_u32(frame.width);
    buf.put_u32(frame.height);
    buf.put_u16(frame.rotation);
    buf.put_u64(frame.pts_us);
    buf.put_slice(&frame.data);
    buf.to_vec()
}

/// Encode an [`AudioFrameMsg`] into the zero-base64 binary WebSocket wire format.
pub fn encode_audio_packet(frame: &AudioFrameMsg) -> Vec<u8> {
    let mut buf = BytesMut::with_capacity(AUDIO_PACKET_HEADER_LEN + frame.data.len());
    buf.put_u8(PACKET_TYPE_AUDIO);
    buf.put_u32(frame.sample_rate);
    buf.put_u8(frame.channels);
    buf.put_slice(&frame.data);
    buf.to_vec()
}

/// Encode a [`MediaEventPayload`] into the `0x03` + UTF-8 JSON binary WebSocket wire format.
pub fn encode_event_packet(event: &MediaEventPayload) -> Result<Vec<u8>> {
    let json = serde_json::to_vec(event).context("failed to serialize media event")?;
    let mut buf = Vec::with_capacity(1 + json.len());
    buf.push(PACKET_TYPE_EVENT);
    buf.extend_from_slice(&json);
    Ok(buf)
}

/// Parse `/stream/<session_id>` (ignoring optional query parameters) into `<session_id>`.
pub fn parse_stream_session_id(uri_path: &str) -> Option<String> {
    let path_only = uri_path.split('?').next().unwrap_or(uri_path);
    let raw = path_only.strip_prefix("/stream/")?;
    let trimmed = raw.trim_matches('/');
    if trimmed.is_empty() || trimmed.contains('/') {
        return None;
    }
    Some(percent_decode(trimmed))
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if let Some(&b'%') = bytes.get(i)
            && let (Some(&h1), Some(&h2)) = (bytes.get(i + 1), bytes.get(i + 2))
            && let (Some(v1), Some(v2)) = (hex_val(h1), hex_val(h2))
        {
            out.push((v1 << 4) | v2);
            i += 3;
            continue;
        }
        if let Some(&b) = bytes.get(i) {
            out.push(b);
        }
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Handle to the running local loopback WebSocket server.
pub struct MediaWsServer {
    port: u16,
    shutdown_tx: watch::Sender<bool>,
    task: tokio::task::JoinHandle<()>,
}

impl MediaWsServer {
    /// Bind `127.0.0.1:0` and begin serving `/stream/<session_id>` binary media streams.
    pub async fn start(session_manager: Arc<SessionManager>) -> Result<Self> {
        let addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0);
        let listener = TcpListener::bind(addr)
            .await
            .context("failed to bind local media WebSocket listener")?;
        let port = listener
            .local_addr()
            .context("failed to query media WebSocket port")?
            .port();
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);

        info!(port, "local binary media WebSocket bridge started");

        let task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    accept_res = listener.accept() => {
                        match accept_res {
                            Ok((stream, peer_addr)) => {
                                let _ = stream.set_nodelay(true);
                                let mgr = Arc::clone(&session_manager);
                                tokio::spawn(async move {
                                    handle_ws_connection(stream, peer_addr, mgr).await;
                                });
                            }
                            Err(e) => {
                                warn!(error = %e, "media WebSocket accept error");
                                tokio::time::sleep(Duration::from_millis(50)).await;
                            }
                        }
                    }
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            break;
                        }
                    }
                }
            }
        });

        Ok(Self {
            port,
            shutdown_tx,
            task,
        })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub async fn stop(self) {
        let _ = self.shutdown_tx.send(true);
        let _ = self.task.await;
    }
}

async fn handle_ws_connection(
    stream: TcpStream,
    peer_addr: SocketAddr,
    session_manager: Arc<SessionManager>,
) {
    let mut requested_session: Option<String> = None;

    let callback = |req: &Request, response: Response| -> Result<Response, ErrorResponse> {
        requested_session = parse_stream_session_id(req.uri().path());
        Ok(response)
    };

    let ws_stream = match accept_hdr_async(stream, callback).await {
        Ok(ws) => ws,
        Err(e) => {
            debug!(%peer_addr, error = %e, "media WebSocket handshake failed");
            return;
        }
    };

    let (mut ws_sink, mut ws_recv) = ws_stream.split();

    let Some(session_id) = requested_session else {
        if let Ok(pkt) = encode_event_packet(&MediaEventPayload::Disconnected {
            reason: "invalid stream URI; expected /stream/<session_id>".to_string(),
        }) {
            let _ = ws_sink.send(WsMessage::Binary(pkt.into())).await;
        }
        let _ = ws_sink.close().await;
        return;
    };

    let Some(session) = session_manager.get_session(&session_id).await else {
        debug!(%session_id, "media WebSocket requested unknown session");
        if let Ok(pkt) = encode_event_packet(&MediaEventPayload::Disconnected {
            reason: format!("session not found: {session_id}"),
        }) {
            let _ = ws_sink.send(WsMessage::Binary(pkt.into())).await;
        }
        let _ = ws_sink.close().await;
        return;
    };

    debug!(%session_id, %peer_addr, "media WebSocket subscriber attached");

    let mut video_rx = session.subscribe_video();
    let mut audio_rx = session.subscribe_audio();
    let mut clip_rx = session.subscribe_clipboard();
    let mut state_rx = session.subscribe_device_state();

    // Push initial device state & metrics immediately, and request an IDR keyframe so
    // WebCodecs VideoDecoder begins rendering without waiting for the next GOP.
    let initial_state = state_rx.borrow().clone();
    if let Ok(pkt) = encode_event_packet(&MediaEventPayload::from_device_state(&initial_state))
        && ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err()
    {
        return;
    }
    if let Ok(pkt) = encode_event_packet(&MediaEventPayload::Telemetry {
        metrics: session.metrics(),
    }) && ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err()
    {
        return;
    }
    if let Some(cfg_frame) = session.latest_codec_config() {
        let pkt = encode_video_packet(&cfg_frame);
        if ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err() {
            return;
        }
    }
    let _ = session.request_keyframe().await;

    let mut telemetry_tick = tokio::time::interval(TELEMETRY_INTERVAL);
    telemetry_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        tokio::select! {
            video_res = video_rx.recv() => {
                match video_res {
                    Ok(frame) => {
                        let pkt = encode_video_packet(&frame);
                        if ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err() {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(skipped)) => {
                        trace!(%session_id, skipped, "WS video subscriber lagged; requesting keyframe");
                        let _ = session.request_keyframe().await;
                    }
                    Err(broadcast::error::RecvError::Closed) => {
                        send_disconnect_event(&mut ws_sink, "session closed").await;
                        break;
                    }
                }
            }
            audio_res = audio_rx.recv() => {
                match audio_res {
                    Ok(frame) => {
                        let pkt = encode_audio_packet(&frame);
                        if ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err() {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            clip_res = clip_rx.recv() => {
                match clip_res {
                    Ok(clip) => {
                        if let Ok(pkt) = encode_event_packet(&MediaEventPayload::from_clipboard(&clip))
                            && ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err()
                        {
                            break;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => continue,
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            state_res = state_rx.changed() => {
                if state_res.is_err() {
                    break;
                }
                let st = state_rx.borrow().clone();
                if let Ok(pkt) = encode_event_packet(&MediaEventPayload::from_device_state(&st))
                    && ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err()
                {
                    break;
                }
            }
            _ = telemetry_tick.tick() => {
                let metrics = session.metrics();
                let connected = metrics.connected;
                if let Ok(pkt) = encode_event_packet(&MediaEventPayload::Telemetry { metrics })
                    && ws_sink.send(WsMessage::Binary(pkt.into())).await.is_err()
                {
                    break;
                }
                if !connected {
                    send_disconnect_event(&mut ws_sink, "remote host disconnected").await;
                    break;
                }
            }
            ws_in = ws_recv.next() => {
                match ws_in {
                    Some(Ok(WsMessage::Text(txt))) => {
                        if txt.trim() == "keyframe" {
                            let _ = session.request_keyframe().await;
                        }
                    }
                    Some(Ok(WsMessage::Ping(payload))) => {
                        if ws_sink.send(WsMessage::Pong(payload)).await.is_err() {
                            break;
                        }
                    }
                    Some(Ok(WsMessage::Close(_))) | None => break,
                    Some(Err(_)) => break,
                    _ => {}
                }
            }
        }
    }

    let _ = ws_sink.close().await;
    debug!(%session_id, "media WebSocket subscriber detached");
}

async fn send_disconnect_event<S>(ws_sink: &mut S, reason: &str)
where
    S: SinkExt<WsMessage> + Unpin,
{
    if let Ok(pkt) = encode_event_packet(&MediaEventPayload::Disconnected {
        reason: reason.to_string(),
    }) {
        let _ = ws_sink.send(WsMessage::Binary(pkt.into())).await;
    }
}

#[cfg(test)]
mod tests {
    use bytes::Bytes;
    use rc_proto::{AudioCodec, VideoCodec, video_flags};

    use super::*;

    #[test]
    fn encode_video_packet_header_and_payload_layout() {
        let raw = vec![0x00, 0x00, 0x00, 0x01, 0x65, 0x88, 0x84];
        let frame = VideoFrameMsg {
            codec: VideoCodec::H264,
            frame_flags: video_flags::KEYFRAME | video_flags::CODEC_CONFIG,
            pts_us: 0x0102_0304_0506_0708,
            width: 1920,
            height: 1080,
            rotation: 90,
            data: Bytes::from(raw.clone()),
        };

        let pkt = encode_video_packet(&frame);
        assert_eq!(pkt.len(), VIDEO_PACKET_HEADER_LEN + raw.len());
        assert_eq!(pkt[0], PACKET_TYPE_VIDEO);
        assert_eq!(pkt[1], VideoCodec::H264 as u8);
        assert_eq!(pkt[2], video_flags::KEYFRAME | video_flags::CODEC_CONFIG);
        assert_eq!(u32::from_be_bytes([pkt[3], pkt[4], pkt[5], pkt[6]]), 1920);
        assert_eq!(u32::from_be_bytes([pkt[7], pkt[8], pkt[9], pkt[10]]), 1080);
        assert_eq!(u16::from_be_bytes([pkt[11], pkt[12]]), 90);
        assert_eq!(
            u64::from_be_bytes([
                pkt[13], pkt[14], pkt[15], pkt[16], pkt[17], pkt[18], pkt[19], pkt[20],
            ]),
            0x0102_0304_0506_0708
        );
        assert_eq!(&pkt[VIDEO_PACKET_HEADER_LEN..], raw.as_slice());
    }

    #[test]
    fn encode_audio_packet_header_and_payload_layout() {
        let pcm = vec![0x10, 0x20, 0x30, 0x40, 0x50, 0x60];
        let frame = AudioFrameMsg {
            codec: AudioCodec::PcmS16Le,
            sample_rate: 48_000,
            channels: 2,
            pts_us: 999,
            data: Bytes::from(pcm.clone()),
        };

        let pkt = encode_audio_packet(&frame);
        assert_eq!(pkt.len(), AUDIO_PACKET_HEADER_LEN + pcm.len());
        assert_eq!(pkt[0], PACKET_TYPE_AUDIO);
        assert_eq!(u32::from_be_bytes([pkt[1], pkt[2], pkt[3], pkt[4]]), 48_000);
        assert_eq!(pkt[5], 2);
        assert_eq!(&pkt[AUDIO_PACKET_HEADER_LEN..], pcm.as_slice());
    }

    #[test]
    fn encode_event_packet_roundtrip() {
        let ev = MediaEventPayload::Clipboard {
            origin_id: "android-01".to_string(),
            text: "你好世界".to_string(),
        };
        let pkt = encode_event_packet(&ev).unwrap();
        assert_eq!(pkt[0], PACKET_TYPE_EVENT);
        let decoded: MediaEventPayload = serde_json::from_slice(&pkt[1..]).unwrap();
        match decoded {
            MediaEventPayload::Clipboard { origin_id, text } => {
                assert_eq!(origin_id, "android-01");
                assert_eq!(text, "你好世界");
            }
            other => panic!("unexpected event variant: {other:?}"),
        }
    }

    #[test]
    fn parse_stream_session_id_variants() {
        assert_eq!(
            parse_stream_session_id("/stream/win-host-1"),
            Some("win-host-1".to_string())
        );
        assert_eq!(
            parse_stream_session_id("/stream/pixel%207-2?token=abc"),
            Some("pixel 7-2".to_string())
        );
        assert_eq!(parse_stream_session_id("/stream/"), None);
        assert_eq!(parse_stream_session_id("/other/abc"), None);
        assert_eq!(parse_stream_session_id("/stream/a/b"), None);
    }

    #[tokio::test]
    async fn media_ws_server_reports_unknown_session_cleanly() {
        let mgr = Arc::new(SessionManager::ephemeral("desk-test", "Test Desk").unwrap());
        let server = MediaWsServer::start(mgr).await.unwrap();
        let url = format!("ws://127.0.0.1:{}/stream/missing-session", server.port());

        let (mut ws, _) = tokio_tungstenite::connect_async(&url).await.unwrap();
        let msg = ws.next().await.unwrap().unwrap();
        match msg {
            WsMessage::Binary(bytes) => {
                assert_eq!(bytes[0], PACKET_TYPE_EVENT);
                let ev: MediaEventPayload = serde_json::from_slice(&bytes[1..]).unwrap();
                assert!(matches!(ev, MediaEventPayload::Disconnected { .. }));
            }
            other => panic!("expected binary disconnect event, got {other:?}"),
        }

        server.stop().await;
    }
}
