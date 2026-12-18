use std::collections::{HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex as StdMutex, MutexGuard};
use std::time::{Duration, Instant};

use bytes::Bytes;
use rc_adb::AdbAgentHandle;
use rc_media::{DecodedFrame, MediaError, Mp4Recorder, SwH264Decoder};
use rc_proto::{
    AudioFrameMsg, ClipboardSyncMsg, DeviceStateMsg, DisconnectMsg, FILE_CHUNK_SIZE, FileDirection,
    FileEntry, FileListReqMsg, FileListRespMsg, FileOpReqMsg, FileOpRespMsg, FileOpType,
    FileTransferAckMsg, FileTransferChunkMsg, FileTransferDoneMsg, FileTransferInitMsg,
    KeyEventMsg, Message, MouseEventMsg, PingMsg, PongMsg, RequestKeyframeMsg, StreamConfigMsg,
    SystemActionMsg, SystemActionType, TextInputMsg, TouchEventMsg, VideoCodec, VideoFrameMsg,
};
use rc_transport::{FrameReader, PrioritySender, TransportStats, now_micros};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::sync::{Mutex as AsyncMutex, broadcast, mpsc, oneshot, watch};
use tokio::task::JoinHandle;
use tracing::{debug, info, trace, warn};

use crate::error::ClientError;
use crate::types::{SessionMetrics, SessionSummary, TransferProgress};

const VIDEO_BROADCAST_CAP: usize = 64;
const AUDIO_BROADCAST_CAP: usize = 128;
const CLIPBOARD_BROADCAST_CAP: usize = 32;
const RECORDER_CHANNEL_CAP: usize = 128;
const DOWNLOAD_CHUNK_CAP: usize = 64;
const FILE_OP_TIMEOUT: Duration = Duration::from_secs(30);
const FILE_TRANSFER_DONE_TIMEOUT: Duration = Duration::from_secs(60);
const SNAPSHOT_TIMEOUT: Duration = Duration::from_secs(10);
const PING_INTERVAL: Duration = Duration::from_secs(2);

fn lock_unpoisoned<T>(m: &StdMutex<T>) -> MutexGuard<'_, T> {
    match m.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    }
}

#[derive(Debug)]
struct MetricsTracker {
    window: VecDeque<(Instant, usize)>,
    width: u32,
    height: u32,
    rotation: u16,
    video_frames_received: u64,
    audio_frames_received: u64,
}

impl MetricsTracker {
    fn new(width: u32, height: u32, rotation: u16) -> Self {
        Self {
            window: VecDeque::with_capacity(128),
            width,
            height,
            rotation,
            video_frames_received: 0,
            audio_frames_received: 0,
        }
    }

    fn record_video(&mut self, frame: &VideoFrameMsg) {
        let now = Instant::now();
        self.video_frames_received = self.video_frames_received.saturating_add(1);
        if frame.width > 0 && frame.height > 0 {
            self.width = frame.width;
            self.height = frame.height;
            self.rotation = frame.rotation;
        }
        self.window.push_back((now, frame.data.len()));
        self.prune(now);
    }

    fn record_audio(&mut self) {
        self.audio_frames_received = self.audio_frames_received.saturating_add(1);
    }

    fn prune(&mut self, now: Instant) {
        let cutoff = now.checked_sub(Duration::from_secs(1)).unwrap_or(now);
        while let Some((ts, _)) = self.window.front() {
            if *ts < cutoff {
                self.window.pop_front();
            } else {
                break;
            }
        }
    }

    fn compute_rates(&mut self) -> (f64, f64) {
        let now = Instant::now();
        self.prune(now);
        let count = self.window.len();
        if count == 0 {
            return (0.0, 0.0);
        }
        let total_bytes: usize = self.window.iter().map(|(_, len)| *len).sum();
        let span_secs = match self.window.front() {
            Some((first, _)) => now.duration_since(*first).as_secs_f64().max(0.25),
            None => 1.0,
        };
        let fps = if count == 1 {
            1.0
        } else {
            count as f64 / span_secs.min(1.0)
        };
        let bitrate_kbps = (total_bytes as f64 * 8.0) / (span_secs.min(1.0) * 1000.0);
        (fps, bitrate_kbps)
    }
}

#[derive(Default)]
struct PendingRequests {
    file_lists: StdMutex<HashMap<u32, oneshot::Sender<FileListRespMsg>>>,
    file_ops: StdMutex<HashMap<u32, oneshot::Sender<FileOpRespMsg>>>,
    transfer_acks: StdMutex<HashMap<u64, oneshot::Sender<FileTransferAckMsg>>>,
    transfer_dones: StdMutex<HashMap<u64, oneshot::Sender<FileTransferDoneMsg>>>,
    download_chunks: StdMutex<HashMap<u64, mpsc::Sender<FileTransferChunkMsg>>>,
}

impl PendingRequests {
    fn clear_all(&self) {
        lock_unpoisoned(&self.file_lists).clear();
        lock_unpoisoned(&self.file_ops).clear();
        lock_unpoisoned(&self.transfer_acks).clear();
        lock_unpoisoned(&self.transfer_dones).clear();
        lock_unpoisoned(&self.download_chunks).clear();
    }
}

/// Active connection to a single remote Host (Windows, Android App, or Android ADB Agent).
pub struct RemoteSession {
    summary: SessionSummary,
    local_device_id: String,
    sender: PrioritySender,
    stats: Arc<TransportStats>,
    video_tx: broadcast::Sender<VideoFrameMsg>,
    audio_tx: broadcast::Sender<AudioFrameMsg>,
    clipboard_tx: broadcast::Sender<ClipboardSyncMsg>,
    device_state_tx: watch::Sender<DeviceStateMsg>,
    connected: Arc<AtomicBool>,
    metrics_tracker: Arc<StdMutex<MetricsTracker>>,
    current_stream_cfg: Arc<StdMutex<StreamConfigMsg>>,
    latest_codec_config: Arc<StdMutex<Option<VideoFrameMsg>>>,
    last_clipboard_hash: Arc<StdMutex<Option<[u8; 32]>>>,
    recorder_tx: Arc<StdMutex<Option<mpsc::Sender<Bytes>>>>,
    recorder_task: AsyncMutex<Option<JoinHandle<Result<PathBuf, MediaError>>>>,
    recording: Arc<AtomicBool>,
    pending: Arc<PendingRequests>,
    next_req_id: AtomicU32,
    next_transfer_id: AtomicU64,
    shutdown_tx: watch::Sender<bool>,
    tasks: AsyncMutex<Vec<JoinHandle<()>>>,
    adb_handle: AsyncMutex<Option<AdbAgentHandle>>,
}

impl RemoteSession {
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn spawn<R>(
        summary: SessionSummary,
        local_device_id: String,
        sender: PrioritySender,
        reader: FrameReader<R>,
        writer_task: JoinHandle<()>,
        initial_stream_cfg: StreamConfigMsg,
        adb_handle: Option<AdbAgentHandle>,
    ) -> Arc<Self>
    where
        R: AsyncRead + Unpin + Send + 'static,
    {
        let stats = sender.stats();
        let (video_tx, _) = broadcast::channel(VIDEO_BROADCAST_CAP);
        let (audio_tx, _) = broadcast::channel(AUDIO_BROADCAST_CAP);
        let (clipboard_tx, _) = broadcast::channel(CLIPBOARD_BROADCAST_CAP);
        let (device_state_tx, _) = watch::channel(DeviceStateMsg {
            width: summary.screen_width,
            height: summary.screen_height,
            rotation: summary.rotation,
            screen_on: true,
            battery_pct: 100,
        });
        let (shutdown_tx, shutdown_rx_reader) = watch::channel(false);
        let shutdown_rx_ping = shutdown_tx.subscribe();

        let connected = Arc::new(AtomicBool::new(true));
        let metrics_tracker = Arc::new(StdMutex::new(MetricsTracker::new(
            summary.screen_width,
            summary.screen_height,
            summary.rotation,
        )));
        let current_stream_cfg = Arc::new(StdMutex::new(initial_stream_cfg));
        let latest_codec_config = Arc::new(StdMutex::new(None));
        let last_clipboard_hash = Arc::new(StdMutex::new(None));
        let recorder_tx = Arc::new(StdMutex::new(None));
        let recording = Arc::new(AtomicBool::new(false));
        let pending = Arc::new(PendingRequests::default());

        let reader_task = tokio::spawn(run_reader_loop(
            summary.session_id.clone(),
            local_device_id.clone(),
            sender.clone(),
            reader,
            Arc::clone(&stats),
            video_tx.clone(),
            audio_tx.clone(),
            clipboard_tx.clone(),
            device_state_tx.clone(),
            Arc::clone(&connected),
            Arc::clone(&metrics_tracker),
            Arc::clone(&latest_codec_config),
            Arc::clone(&last_clipboard_hash),
            Arc::clone(&recorder_tx),
            Arc::clone(&pending),
            shutdown_rx_reader,
        ));

        let ping_task = tokio::spawn(run_ping_loop(
            summary.session_id.clone(),
            sender.clone(),
            Arc::clone(&connected),
            shutdown_rx_ping,
        ));

        Arc::new(Self {
            summary,
            local_device_id,
            sender,
            stats,
            video_tx,
            audio_tx,
            clipboard_tx,
            device_state_tx,
            connected,
            metrics_tracker,
            current_stream_cfg,
            latest_codec_config,
            last_clipboard_hash,
            recorder_tx,
            recorder_task: AsyncMutex::new(None),
            recording,
            pending,
            next_req_id: AtomicU32::new(1),
            next_transfer_id: AtomicU64::new(1),
            shutdown_tx,
            tasks: AsyncMutex::new(vec![reader_task, ping_task, writer_task]),
            adb_handle: AsyncMutex::new(adb_handle),
        })
    }

    pub fn summary(&self) -> &SessionSummary {
        &self.summary
    }

    pub fn session_id(&self) -> &str {
        &self.summary.session_id
    }

    pub fn is_connected(&self) -> bool {
        self.connected.load(Ordering::Relaxed)
    }

    pub fn subscribe_video(&self) -> broadcast::Receiver<VideoFrameMsg> {
        self.video_tx.subscribe()
    }

    pub fn subscribe_audio(&self) -> broadcast::Receiver<AudioFrameMsg> {
        self.audio_tx.subscribe()
    }

    pub fn subscribe_clipboard(&self) -> broadcast::Receiver<ClipboardSyncMsg> {
        self.clipboard_tx.subscribe()
    }

    pub fn subscribe_device_state(&self) -> watch::Receiver<DeviceStateMsg> {
        self.device_state_tx.subscribe()
    }

    pub fn latest_codec_config(&self) -> Option<VideoFrameMsg> {
        lock_unpoisoned(&self.latest_codec_config).clone()
    }

    pub fn metrics(&self) -> SessionMetrics {
        let snap = self.stats.snapshot();
        let mut tracker = lock_unpoisoned(&self.metrics_tracker);
        let (fps, video_bitrate_kbps) = tracker.compute_rates();
        SessionMetrics {
            rtt_ms: snap.last_rtt_us as f64 / 1000.0,
            fps,
            video_bitrate_kbps,
            width: tracker.width,
            height: tracker.height,
            rotation: tracker.rotation,
            video_frames_received: tracker.video_frames_received,
            audio_frames_received: tracker.audio_frames_received,
            bytes_sent: snap.bytes_sent,
            bytes_recv: snap.bytes_recv,
            dropped_video_frames: snap.dropped_video_frames,
            connected: self.is_connected(),
            recording: self.recording.load(Ordering::Relaxed),
        }
    }

    pub async fn send_touch(&self, event: TouchEventMsg) -> Result<(), ClientError> {
        self.sender.send(Message::TouchEvent(event)).await?;
        Ok(())
    }

    pub async fn send_mouse(&self, event: MouseEventMsg) -> Result<(), ClientError> {
        self.sender.send(Message::MouseEvent(event)).await?;
        Ok(())
    }

    pub async fn send_key(&self, event: KeyEventMsg) -> Result<(), ClientError> {
        self.sender.send(Message::KeyEvent(event)).await?;
        Ok(())
    }

    pub async fn send_text(&self, text: impl Into<String>) -> Result<(), ClientError> {
        self.sender
            .send(Message::TextInput(TextInputMsg { text: text.into() }))
            .await?;
        Ok(())
    }

    pub async fn send_system_action(&self, action: SystemActionType) -> Result<(), ClientError> {
        self.sender
            .send(Message::SystemAction(SystemActionMsg { action }))
            .await?;
        Ok(())
    }

    pub async fn update_stream_config(&self, cfg: StreamConfigMsg) -> Result<(), ClientError> {
        *lock_unpoisoned(&self.current_stream_cfg) = cfg.clone();
        self.sender.send(Message::StreamConfig(cfg)).await?;
        Ok(())
    }

    pub async fn request_keyframe(&self) -> Result<(), ClientError> {
        self.request_keyframe_with_reason(0).await
    }

    pub async fn request_keyframe_with_reason(&self, reason: u8) -> Result<(), ClientError> {
        self.sender
            .send(Message::RequestKeyframe(RequestKeyframeMsg { reason }))
            .await?;
        Ok(())
    }

    pub async fn send_ping(&self) -> Result<(), ClientError> {
        self.sender
            .send(Message::Ping(PingMsg {
                client_timestamp_us: now_micros(),
            }))
            .await?;
        Ok(())
    }

    pub async fn send_clipboard(&self, text: impl Into<String>) -> Result<(), ClientError> {
        let msg = ClipboardSyncMsg::from_text(&self.local_device_id, text);
        *lock_unpoisoned(&self.last_clipboard_hash) = Some(msg.content_hash);
        self.sender.send(Message::ClipboardSync(msg)).await?;
        Ok(())
    }

    pub async fn list_dir(&self, path: impl Into<String>) -> Result<Vec<FileEntry>, ClientError> {
        let req_id = self.next_req_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        lock_unpoisoned(&self.pending.file_lists).insert(req_id, tx);

        if let Err(e) = self
            .sender
            .send(Message::FileListReq(FileListReqMsg {
                req_id,
                path: path.into(),
            }))
            .await
        {
            lock_unpoisoned(&self.pending.file_lists).remove(&req_id);
            return Err(ClientError::Transport(e));
        }

        let resp = match tokio::time::timeout(FILE_OP_TIMEOUT, rx).await {
            Ok(Ok(resp)) => resp,
            Ok(Err(_)) => {
                lock_unpoisoned(&self.pending.file_lists).remove(&req_id);
                return Err(ClientError::Closed);
            }
            Err(_) => {
                lock_unpoisoned(&self.pending.file_lists).remove(&req_id);
                return Err(ClientError::Timeout("list_dir timed out".to_string()));
            }
        };

        if !resp.ok {
            return Err(ClientError::RemoteError(resp.error));
        }
        Ok(resp.entries)
    }

    async fn send_file_op(
        &self,
        op: FileOpType,
        path: impl Into<String>,
    ) -> Result<(), ClientError> {
        let req_id = self.next_req_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        lock_unpoisoned(&self.pending.file_ops).insert(req_id, tx);

        if let Err(e) = self
            .sender
            .send(Message::FileOpReq(FileOpReqMsg {
                req_id,
                op,
                path: path.into(),
            }))
            .await
        {
            lock_unpoisoned(&self.pending.file_ops).remove(&req_id);
            return Err(ClientError::Transport(e));
        }

        let resp = match tokio::time::timeout(FILE_OP_TIMEOUT, rx).await {
            Ok(Ok(resp)) => resp,
            Ok(Err(_)) => {
                lock_unpoisoned(&self.pending.file_ops).remove(&req_id);
                return Err(ClientError::Closed);
            }
            Err(_) => {
                lock_unpoisoned(&self.pending.file_ops).remove(&req_id);
                return Err(ClientError::Timeout(format!("file op {op:?} timed out")));
            }
        };

        if !resp.ok {
            return Err(ClientError::RemoteError(resp.error));
        }
        Ok(())
    }

    pub async fn mkdir(&self, path: impl Into<String>) -> Result<(), ClientError> {
        self.send_file_op(FileOpType::MkDir, path).await
    }

    pub async fn delete_path(&self, path: impl Into<String>) -> Result<(), ClientError> {
        self.send_file_op(FileOpType::Delete, path).await
    }

    pub async fn install_apk_remote(
        &self,
        remote_path: impl Into<String>,
    ) -> Result<(), ClientError> {
        self.send_file_op(FileOpType::InstallApk, remote_path).await
    }

    /// Upload a local file to the remote Host with chunked streaming, resume support,
    /// progress callbacks, and end-to-end SHA-256 verification.
    pub async fn upload_file<F>(
        &self,
        local_path: impl AsRef<Path>,
        remote_path: impl Into<String>,
        direction: FileDirection,
        mut progress_cb: F,
    ) -> Result<(), ClientError>
    where
        F: FnMut(TransferProgress) + Send,
    {
        let local_path = local_path.as_ref();
        let (total_size, expected_sha256) = compute_file_sha256(local_path).await?;
        let transfer_id = self.next_transfer_id.fetch_add(1, Ordering::Relaxed);

        let (ack_tx, ack_rx) = oneshot::channel();
        let (done_tx, done_rx) = oneshot::channel();
        lock_unpoisoned(&self.pending.transfer_acks).insert(transfer_id, ack_tx);
        lock_unpoisoned(&self.pending.transfer_dones).insert(transfer_id, done_tx);

        let init_res = self
            .sender
            .send(Message::FileTransferInit(FileTransferInitMsg {
                transfer_id,
                direction,
                remote_path: remote_path.into(),
                total_size,
                offset: 0,
                sha256: expected_sha256,
            }))
            .await;

        if let Err(e) = init_res {
            self.cleanup_transfer(transfer_id);
            return Err(ClientError::Transport(e));
        }

        let ack = match tokio::time::timeout(FILE_OP_TIMEOUT, ack_rx).await {
            Ok(Ok(ack)) => ack,
            Ok(Err(_)) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Closed);
            }
            Err(_) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Timeout(
                    "FileTransferAck timed out".to_string(),
                ));
            }
        };

        if !ack.accepted {
            self.cleanup_transfer(transfer_id);
            return Err(ClientError::TransferRejected(ack.error));
        }

        let resume_offset = ack.resume_offset.min(total_size);
        let mut file = tokio::fs::File::open(local_path).await?;
        if resume_offset > 0 {
            file.seek(std::io::SeekFrom::Start(resume_offset)).await?;
        }

        let mut offset = resume_offset;
        if total_size == 0 || offset >= total_size {
            self.sender
                .send(Message::FileTransferChunk(FileTransferChunkMsg {
                    transfer_id,
                    offset,
                    is_last: true,
                    data: Bytes::new(),
                }))
                .await?;
            progress_cb(TransferProgress {
                transfer_id,
                bytes_transferred: total_size,
                total_bytes: total_size,
            });
        } else {
            let mut buf = vec![0u8; FILE_CHUNK_SIZE];
            while offset < total_size {
                let n = file.read(&mut buf).await?;
                if n == 0 {
                    break;
                }
                let next_offset = offset.saturating_add(n as u64);
                let is_last = next_offset >= total_size;
                let data = Bytes::copy_from_slice(&buf[..n]);
                if let Err(e) = self
                    .sender
                    .send(Message::FileTransferChunk(FileTransferChunkMsg {
                        transfer_id,
                        offset,
                        is_last,
                        data,
                    }))
                    .await
                {
                    self.cleanup_transfer(transfer_id);
                    return Err(ClientError::Transport(e));
                }
                offset = next_offset;
                progress_cb(TransferProgress {
                    transfer_id,
                    bytes_transferred: offset,
                    total_bytes: total_size,
                });
            }
        }

        let done = match tokio::time::timeout(FILE_TRANSFER_DONE_TIMEOUT, done_rx).await {
            Ok(Ok(done)) => done,
            Ok(Err(_)) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Closed);
            }
            Err(_) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Timeout(
                    "FileTransferDone timed out".to_string(),
                ));
            }
        };

        self.cleanup_transfer(transfer_id);
        if !done.ok {
            return Err(ClientError::RemoteError(done.error));
        }
        if done.sha256 != expected_sha256 {
            return Err(ClientError::ChecksumMismatch {
                expected: hex::encode(expected_sha256),
                actual: hex::encode(done.sha256),
            });
        }
        Ok(())
    }

    /// Download a remote file from the Host with chunked streaming, progress callbacks,
    /// and end-to-end SHA-256 verification.
    pub async fn download_file<F>(
        &self,
        remote_path: impl Into<String>,
        local_path: impl AsRef<Path>,
        mut progress_cb: F,
    ) -> Result<(), ClientError>
    where
        F: FnMut(TransferProgress) + Send,
    {
        let local_path = local_path.as_ref();
        if let Some(parent) = local_path.parent()
            && !parent.as_os_str().is_empty()
        {
            tokio::fs::create_dir_all(parent).await?;
        }

        let transfer_id = self.next_transfer_id.fetch_add(1, Ordering::Relaxed);
        let (ack_tx, ack_rx) = oneshot::channel();
        let (done_tx, done_rx) = oneshot::channel();
        let (chunk_tx, mut chunk_rx) = mpsc::channel(DOWNLOAD_CHUNK_CAP);

        lock_unpoisoned(&self.pending.transfer_acks).insert(transfer_id, ack_tx);
        lock_unpoisoned(&self.pending.transfer_dones).insert(transfer_id, done_tx);
        lock_unpoisoned(&self.pending.download_chunks).insert(transfer_id, chunk_tx);

        let init_res = self
            .sender
            .send(Message::FileTransferInit(FileTransferInitMsg {
                transfer_id,
                direction: FileDirection::Download,
                remote_path: remote_path.into(),
                total_size: 0,
                offset: 0,
                sha256: [0u8; 32],
            }))
            .await;

        if let Err(e) = init_res {
            self.cleanup_transfer(transfer_id);
            return Err(ClientError::Transport(e));
        }

        let ack = match tokio::time::timeout(FILE_OP_TIMEOUT, ack_rx).await {
            Ok(Ok(ack)) => ack,
            Ok(Err(_)) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Closed);
            }
            Err(_) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Timeout(
                    "FileTransferAck timed out".to_string(),
                ));
            }
        };

        if !ack.accepted {
            self.cleanup_transfer(transfer_id);
            return Err(ClientError::TransferRejected(ack.error));
        }

        let mut file = tokio::fs::File::create(local_path).await?;
        let mut hasher = Sha256::new();
        let mut received: u64 = 0;

        loop {
            match tokio::time::timeout(FILE_TRANSFER_DONE_TIMEOUT, chunk_rx.recv()).await {
                Ok(Some(chunk)) => {
                    if !chunk.data.is_empty() {
                        file.write_all(&chunk.data).await?;
                        hasher.update(&chunk.data);
                        received = received.saturating_add(chunk.data.len() as u64);
                    }
                    progress_cb(TransferProgress {
                        transfer_id,
                        bytes_transferred: received,
                        total_bytes: received,
                    });
                    if chunk.is_last {
                        break;
                    }
                }
                Ok(None) => break,
                Err(_) => {
                    self.cleanup_transfer(transfer_id);
                    return Err(ClientError::Timeout(
                        "FileTransferChunk timed out".to_string(),
                    ));
                }
            }
        }

        file.flush().await?;
        let actual_sha256: [u8; 32] = hasher.finalize().into();

        let done = match tokio::time::timeout(FILE_TRANSFER_DONE_TIMEOUT, done_rx).await {
            Ok(Ok(done)) => done,
            Ok(Err(_)) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Closed);
            }
            Err(_) => {
                self.cleanup_transfer(transfer_id);
                return Err(ClientError::Timeout(
                    "FileTransferDone timed out".to_string(),
                ));
            }
        };

        self.cleanup_transfer(transfer_id);
        if !done.ok {
            return Err(ClientError::RemoteError(done.error));
        }
        if done.sha256 != actual_sha256 {
            return Err(ClientError::ChecksumMismatch {
                expected: hex::encode(done.sha256),
                actual: hex::encode(actual_sha256),
            });
        }
        Ok(())
    }

    /// Start zero-reencode `.mp4` recording of incoming video frames.
    pub async fn start_recording(&self, mp4_path: impl AsRef<Path>) -> Result<(), ClientError> {
        let mut task_guard = self.recorder_task.lock().await;
        if task_guard.is_some() {
            return Err(ClientError::Recording(
                "recording already in progress".to_string(),
            ));
        }

        let (codec_format, fps) = {
            let cfg = lock_unpoisoned(&self.current_stream_cfg);
            let fmt = match cfg.codec {
                VideoCodec::H264 => "h264",
                VideoCodec::H265 => "hevc",
            };
            (fmt, cfg.fps.max(1))
        };

        let path = mp4_path.as_ref().to_path_buf();
        let mut recorder =
            tokio::task::spawn_blocking(move || Mp4Recorder::start(&path, codec_format, fps))
                .await
                .map_err(|e| ClientError::Recording(format!("recorder init task failed: {e}")))??;

        let (tx, mut rx) = mpsc::channel::<Bytes>(RECORDER_CHANNEL_CAP);
        if let Some(sps_pps) = lock_unpoisoned(&self.latest_codec_config)
            .as_ref()
            .map(|f| f.data.clone())
        {
            let _ = tx.try_send(sps_pps);
        }

        *lock_unpoisoned(&self.recorder_tx) = Some(tx);
        self.recording.store(true, Ordering::Relaxed);

        let handle = tokio::task::spawn_blocking(move || {
            while let Some(chunk) = rx.blocking_recv() {
                if let Err(e) = recorder.write_annex_b(&chunk) {
                    warn!(error = %e, "MP4 recorder write failed");
                    break;
                }
            }
            recorder.finish()
        });
        *task_guard = Some(handle);

        let _ = self.request_keyframe().await;
        Ok(())
    }

    /// Stop active `.mp4` recording and finalize the container file.
    pub async fn stop_recording(&self) -> Result<PathBuf, ClientError> {
        let mut task_guard = self.recorder_task.lock().await;
        *lock_unpoisoned(&self.recorder_tx) = None;
        self.recording.store(false, Ordering::Relaxed);

        let Some(handle) = task_guard.take() else {
            return Err(ClientError::Recording("no active recording".to_string()));
        };

        let out_path = handle
            .await
            .map_err(|e| ClientError::Recording(format!("recorder join failed: {e}")))??;
        Ok(out_path)
    }

    /// Request a keyframe, decode the next H.264 frame via `SwH264Decoder`, and save it as PNG.
    pub async fn snapshot_png(
        &self,
        out_path: impl AsRef<Path>,
    ) -> Result<DecodedFrame, ClientError> {
        let out_path = out_path.as_ref().to_path_buf();
        let mut video_rx = self.subscribe_video();
        let cached_config = lock_unpoisoned(&self.latest_codec_config)
            .as_ref()
            .map(|f| f.data.clone());

        let _ = self.request_keyframe().await;

        let (pkt_tx, mut pkt_rx) = mpsc::channel::<Bytes>(32);
        let decode_handle =
            tokio::task::spawn_blocking(move || -> Result<DecodedFrame, ClientError> {
                let mut decoder = SwH264Decoder::new()?;
                if let Some(cfg) = cached_config {
                    let _ = decoder.decode(&cfg);
                }
                while let Some(pkt) = pkt_rx.blocking_recv() {
                    if let Some(frame) = decoder.decode(&pkt)? {
                        if let Some(parent) = out_path.parent()
                            && !parent.as_os_str().is_empty()
                        {
                            std::fs::create_dir_all(parent)?;
                        }
                        frame.save_png(&out_path)?;
                        return Ok(frame);
                    }
                }
                Err(ClientError::Timeout(
                    "no decodable H.264 frame received for snapshot".to_string(),
                ))
            });

        let feed_fut = async {
            loop {
                tokio::select! {
                    _ = pkt_tx.closed() => break,
                    recv = video_rx.recv() => {
                        match recv {
                            Ok(vf) => {
                                if pkt_tx.send(vf.data).await.is_err() {
                                    break;
                                }
                            }
                            Err(broadcast::error::RecvError::Lagged(_)) => continue,
                            Err(broadcast::error::RecvError::Closed) => break,
                        }
                    }
                }
            }
        };

        let _ = tokio::time::timeout(SNAPSHOT_TIMEOUT, feed_fut).await;
        drop(pkt_tx);

        decode_handle.await.map_err(|e| {
            ClientError::Media(MediaError::OpenH264(format!("decode task failed: {e}")))
        })?
    }

    /// Gracefully disconnect the session, stop background tasks, and tear down any ADB agent.
    pub async fn disconnect(&self) -> Result<(), ClientError> {
        if self.connected.swap(false, Ordering::SeqCst) {
            let _ = self
                .sender
                .send(Message::Disconnect(DisconnectMsg {
                    code: 1000,
                    reason: "client_disconnect".to_string(),
                }))
                .await;
        }
        let _ = self.shutdown_tx.send(true);
        self.pending.clear_all();

        // Finalize any active recorder cleanly if still running.
        if self.recording.load(Ordering::Relaxed) {
            let _ = self.stop_recording().await;
        }

        let mut tasks = self.tasks.lock().await;
        for handle in tasks.drain(..) {
            handle.abort();
        }

        if let Some(adb) = self.adb_handle.lock().await.take() {
            let _ = adb.stop().await;
        }

        info!(session_id = %self.summary.session_id, "remote session disconnected");
        Ok(())
    }

    fn cleanup_transfer(&self, transfer_id: u64) {
        lock_unpoisoned(&self.pending.transfer_acks).remove(&transfer_id);
        lock_unpoisoned(&self.pending.transfer_dones).remove(&transfer_id);
        lock_unpoisoned(&self.pending.download_chunks).remove(&transfer_id);
    }
}

async fn compute_file_sha256(path: &Path) -> Result<(u64, [u8; 32]), ClientError> {
    let mut file = tokio::fs::File::open(path).await?;
    let mut hasher = Sha256::new();
    let mut total: u64 = 0;
    let mut buf = vec![0u8; FILE_CHUNK_SIZE];
    loop {
        let n = file.read(&mut buf).await?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        total = total.saturating_add(n as u64);
    }
    Ok((total, hasher.finalize().into()))
}

#[allow(clippy::too_many_arguments)]
async fn run_reader_loop<R: AsyncRead + Unpin>(
    session_id: String,
    local_device_id: String,
    sender: PrioritySender,
    mut reader: FrameReader<R>,
    stats: Arc<TransportStats>,
    video_tx: broadcast::Sender<VideoFrameMsg>,
    audio_tx: broadcast::Sender<AudioFrameMsg>,
    clipboard_tx: broadcast::Sender<ClipboardSyncMsg>,
    device_state_tx: watch::Sender<DeviceStateMsg>,
    connected: Arc<AtomicBool>,
    metrics_tracker: Arc<StdMutex<MetricsTracker>>,
    latest_codec_config: Arc<StdMutex<Option<VideoFrameMsg>>>,
    last_clipboard_hash: Arc<StdMutex<Option<[u8; 32]>>>,
    recorder_tx: Arc<StdMutex<Option<mpsc::Sender<Bytes>>>>,
    pending: Arc<PendingRequests>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    loop {
        let frame_res = tokio::select! {
            res = reader.read_frame() => res,
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
                continue;
            }
        };

        let frame = match frame_res {
            Ok(f) => f,
            Err(e) => {
                debug!(%session_id, error = %e, "session reader loop ended");
                break;
            }
        };

        match frame.message {
            Message::VideoFrame(vf) => {
                if vf.is_codec_config() {
                    *lock_unpoisoned(&latest_codec_config) = Some(vf.clone());
                }
                lock_unpoisoned(&metrics_tracker).record_video(&vf);
                if let Some(rec_tx) = lock_unpoisoned(&recorder_tx).as_ref() {
                    let _ = rec_tx.try_send(vf.data.clone());
                }
                let _ = video_tx.send(vf);
            }
            Message::AudioFrame(af) => {
                lock_unpoisoned(&metrics_tracker).record_audio();
                let _ = audio_tx.send(af);
            }
            Message::ClipboardSync(clip) => {
                if clip.origin_id == local_device_id {
                    trace!(%session_id, "suppressed clipboard echo by origin_id");
                    continue;
                }
                let computed_hash: [u8; 32] = Sha256::digest(clip.text.as_bytes()).into();
                let mut last_hash = lock_unpoisoned(&last_clipboard_hash);
                if *last_hash == Some(clip.content_hash) || *last_hash == Some(computed_hash) {
                    trace!(%session_id, "suppressed clipboard echo by content_hash");
                    continue;
                }
                *last_hash = Some(computed_hash);
                drop(last_hash);
                let _ = clipboard_tx.send(clip);
            }
            Message::DeviceState(state) => {
                {
                    let mut tracker = lock_unpoisoned(&metrics_tracker);
                    if state.width > 0 && state.height > 0 {
                        tracker.width = state.width;
                        tracker.height = state.height;
                        tracker.rotation = state.rotation;
                    }
                }
                let _ = device_state_tx.send(state);
            }
            Message::Ping(ping) => {
                let _ = sender.try_send(Message::Pong(PongMsg {
                    client_timestamp_us: ping.client_timestamp_us,
                    server_timestamp_us: now_micros(),
                }));
            }
            Message::Pong(pong) => {
                let rtt = now_micros().saturating_sub(pong.client_timestamp_us);
                stats.last_rtt_us.store(rtt, Ordering::Relaxed);
                trace!(%session_id, rtt_us = rtt, "updated session RTT");
            }
            Message::FileListResp(resp) => {
                if let Some(tx) = lock_unpoisoned(&pending.file_lists).remove(&resp.req_id) {
                    let _ = tx.send(resp);
                }
            }
            Message::FileOpResp(resp) => {
                if let Some(tx) = lock_unpoisoned(&pending.file_ops).remove(&resp.req_id) {
                    let _ = tx.send(resp);
                }
            }
            Message::FileTransferAck(ack) => {
                if let Some(tx) = lock_unpoisoned(&pending.transfer_acks).remove(&ack.transfer_id) {
                    let _ = tx.send(ack);
                }
            }
            Message::FileTransferChunk(chunk) => {
                let maybe_tx = lock_unpoisoned(&pending.download_chunks)
                    .get(&chunk.transfer_id)
                    .cloned();
                if let Some(tx) = maybe_tx {
                    let is_last = chunk.is_last;
                    let tid = chunk.transfer_id;
                    if tx.send(chunk).await.is_err() || is_last {
                        lock_unpoisoned(&pending.download_chunks).remove(&tid);
                    }
                }
            }
            Message::FileTransferDone(done) => {
                lock_unpoisoned(&pending.download_chunks).remove(&done.transfer_id);
                if let Some(tx) = lock_unpoisoned(&pending.transfer_dones).remove(&done.transfer_id)
                {
                    let _ = tx.send(done);
                }
            }
            Message::Disconnect(disc) => {
                info!(%session_id, code = disc.code, reason = %disc.reason, "peer disconnected");
                break;
            }
            other => {
                trace!(%session_id, msg_type = ?other.msg_type(), "ignoring unhandled message");
            }
        }
    }

    connected.store(false, Ordering::SeqCst);
    pending.clear_all();
}

async fn run_ping_loop(
    session_id: String,
    sender: PrioritySender,
    connected: Arc<AtomicBool>,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let mut ticker = tokio::time::interval(PING_INTERVAL);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // Skip immediate first tick? No, sending an immediate ping populates RTT fast.
    loop {
        tokio::select! {
            _ = ticker.tick() => {
                if !connected.load(Ordering::Relaxed) {
                    break;
                }
                let ping = Message::Ping(PingMsg {
                    client_timestamp_us: now_micros(),
                });
                if let Err(e) = sender.send(ping).await {
                    debug!(%session_id, error = %e, "ping send failed; stopping ping loop");
                    break;
                }
            }
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() {
                    break;
                }
            }
        }
    }
}
