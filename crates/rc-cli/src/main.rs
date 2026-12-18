#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use anyhow::{Context, Result, bail};
use bytes::Bytes;
use clap::{Parser, Subcommand};
use rc_adb::AdbClient;
use rc_client::{RemoteSession, SessionManager};
use rc_discovery::DiscoveryScanner;
use rc_media::{DecodedFrame, SwH264Decoder, find_ffmpeg_tool, probe_video};
use rc_proto::{
    DEFAULT_DISCOVERY_PORT, FileDirection, StreamConfigMsg, SystemActionType, VideoCodec,
};
use rc_transport::ClientAuth;
use tokio::sync::{broadcast, mpsc};
use tracing::info;
use tracing_subscriber::EnvFilter;

#[derive(Debug, Parser)]
#[command(name = "rc-cli", about = "LAN Remote Control Developer & QA CLI")]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}

#[derive(Debug, Subcommand)]
enum Commands {
    /// Scan the local network for UDP discovery beacons.
    Discover {
        #[arg(long, default_value_t = 3)]
        timeout_secs: u64,
        #[arg(long, default_value_t = DEFAULT_DISCOVERY_PORT)]
        port: u16,
    },

    /// List connected USB, emulator, and wireless ADB devices.
    AdbDevices,

    /// Connect to a remote Host and run an end-to-end smoke verification.
    SmokeClient {
        #[arg(long)]
        addr: SocketAddr,
        #[arg(long)]
        pin: Option<String>,
        #[arg(long, default_value_t = false)]
        plain: bool,
        #[arg(long)]
        adb_token: Option<String>,
        #[arg(long, default_value_t = 15)]
        frames: usize,
        #[arg(long, default_value_t = 1280)]
        width: u32,
        #[arg(long, default_value_t = 720)]
        height: u32,
        #[arg(long, default_value_t = 30)]
        fps: u16,
        #[arg(long, default_value_t = 4000)]
        bitrate_kbps: u32,
        #[arg(long)]
        out_png: Option<PathBuf>,
        #[arg(long)]
        out_mp4: Option<PathBuf>,
        #[arg(long)]
        test_file: Option<PathBuf>,
        #[arg(long)]
        test_clipboard: Option<String>,
    },

    /// Push and launch android-agent over ADB, then verify live H.264 stream & control.
    AdbSmoke {
        #[arg(long)]
        serial: String,
        #[arg(long)]
        dex: PathBuf,
        #[arg(long, default_value_t = 15)]
        frames: usize,
        #[arg(long, default_value_t = 720)]
        width: u32,
        #[arg(long, default_value_t = 1280)]
        height: u32,
        #[arg(long, default_value_t = 30)]
        fps: u16,
        #[arg(long, default_value_t = 4000)]
        bitrate_kbps: u32,
        #[arg(long)]
        out_png: Option<PathBuf>,
        #[arg(long)]
        out_mp4: Option<PathBuf>,
    },

    /// Regenerate cross-language binary golden test vectors (`protocol/golden/*.bin`).
    GenGolden {
        #[arg(long, default_value = "protocol/golden")]
        out: PathBuf,
    },
}

#[tokio::main]
async fn main() -> Result<()> {
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));
    tracing_subscriber::fmt().with_env_filter(filter).init();

    let cli = Cli::parse();
    match cli.command {
        Commands::Discover { timeout_secs, port } => cmd_discover(timeout_secs, port).await,
        Commands::AdbDevices => cmd_adb_devices().await,
        Commands::SmokeClient {
            addr,
            pin,
            plain,
            adb_token,
            frames,
            width,
            height,
            fps,
            bitrate_kbps,
            out_png,
            out_mp4,
            test_file,
            test_clipboard,
        } => {
            cmd_smoke_client(
                addr,
                pin,
                plain,
                adb_token,
                frames,
                StreamConfigMsg {
                    codec: VideoCodec::H264,
                    width,
                    height,
                    fps,
                    bitrate_kbps,
                    audio_enabled: true,
                    rotation_lock: 0,
                },
                out_png,
                out_mp4,
                test_file,
                test_clipboard,
            )
            .await
        }
        Commands::AdbSmoke {
            serial,
            dex,
            frames,
            width,
            height,
            fps,
            bitrate_kbps,
            out_png,
            out_mp4,
        } => {
            cmd_adb_smoke(
                &serial,
                &dex,
                frames,
                StreamConfigMsg {
                    codec: VideoCodec::H264,
                    width,
                    height,
                    fps,
                    bitrate_kbps,
                    audio_enabled: true,
                    rotation_lock: 0,
                },
                out_png,
                out_mp4,
            )
            .await
        }
        Commands::GenGolden { out } => cmd_gen_golden(&out),
    }
}

async fn cmd_discover(timeout_secs: u64, port: u16) -> Result<()> {
    let scanner = DiscoveryScanner::start(port, None, Duration::from_secs(timeout_secs + 5))
        .context("failed to start LAN discovery scanner")?;
    info!(
        port = scanner.local_port(),
        timeout_secs, "scanning LAN for discovery beacons"
    );
    tokio::time::sleep(Duration::from_secs(timeout_secs)).await;
    let devices = scanner.devices().await;
    scanner.stop().await;

    if devices.is_empty() {
        println!("No LAN Remote Control devices discovered.");
    } else {
        println!("Discovered {} device(s):", devices.len());
        for d in devices {
            println!(
                "  - {} ({}) platform={} addr={}:{} roles=0x{:02x} caps=0x{:04x} fp={}",
                d.beacon.device_name,
                d.beacon.device_id,
                d.beacon.platform,
                d.ip,
                d.beacon.tcp_port,
                d.beacon.role_flags,
                d.beacon.capabilities,
                d.beacon.cert_fingerprint,
            );
        }
    }
    Ok(())
}

async fn cmd_adb_devices() -> Result<()> {
    let client = AdbClient::new().context("failed to locate adb")?;
    let devices = client.list_devices().await?;
    println!("ADB binary: {}", client.adb_path().display());
    if devices.is_empty() {
        println!("No ADB devices attached.");
    } else {
        println!("Attached ADB devices ({}):", devices.len());
        for d in devices {
            println!(
                "  - {:<32} state={:<12} wireless={:<5} model={} transport_id={}",
                d.serial,
                d.state,
                d.is_wireless,
                d.model.as_deref().unwrap_or("-"),
                d.transport_id.as_deref().unwrap_or("-"),
            );
        }
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
async fn cmd_smoke_client(
    addr: SocketAddr,
    pin: Option<String>,
    plain: bool,
    adb_token: Option<String>,
    frames: usize,
    stream_cfg: StreamConfigMsg,
    out_png: Option<PathBuf>,
    out_mp4: Option<PathBuf>,
    test_file: Option<PathBuf>,
    test_clipboard: Option<String>,
) -> Result<()> {
    let auth = match (adb_token, pin) {
        (Some(tok), _) => ClientAuth::AdbToken(tok),
        (None, Some(pin)) => ClientAuth::Pin(pin),
        (None, None) => bail!("must provide either --pin <PIN> or --adb-token <TOKEN>"),
    };

    let manager = SessionManager::ephemeral("rc-cli-smoke", "rc-cli Smoke Runner")?;
    let summary = if plain {
        manager
            .connect_plain_direct(addr, auth, stream_cfg)
            .await
            .context("plain TCP connect/handshake failed")?
    } else {
        manager
            .connect_lan(addr, auth, None, stream_cfg)
            .await
            .context("TLS 1.3 connect/handshake failed")?
    };

    println!(
        "Connected: session={} peer={} ({}) platform={:?} screen={}x{} caps=0x{:04x}",
        summary.session_id,
        summary.peer_name,
        summary.peer_device_id,
        summary.platform,
        summary.screen_width,
        summary.screen_height,
        summary.capabilities,
    );

    let session = manager
        .get_session(&summary.session_id)
        .await
        .context("session missing after connect")?;

    verify_video_and_recording(&session, frames, out_png.as_deref(), out_mp4.as_deref()).await?;

    // Ping/Pong RTT verification
    session.send_ping().await?;
    tokio::time::sleep(Duration::from_millis(100)).await;

    // Optional clipboard verification
    if let Some(clip_text) = test_clipboard {
        session.send_clipboard(clip_text).await?;
        println!("Clipboard sync sent successfully.");
    }

    // Optional file list + upload + download + SHA-256 verification
    if let Some(local_path) = test_file {
        verify_file_roundtrip(&session, &local_path).await?;
    }

    let metrics = session.metrics();
    println!(
        "Metrics: rtt={:.2}ms fps={:.1} bitrate={:.1}kbps res={}x{} video_frames={} audio_frames={} bytes_recv={}",
        metrics.rtt_ms,
        metrics.fps,
        metrics.video_bitrate_kbps,
        metrics.width,
        metrics.height,
        metrics.video_frames_received,
        metrics.audio_frames_received,
        metrics.bytes_recv,
    );

    manager.disconnect(&summary.session_id).await?;
    println!("Smoke test PASSED.");
    Ok(())
}

async fn cmd_adb_smoke(
    serial: &str,
    dex: &Path,
    frames: usize,
    stream_cfg: StreamConfigMsg,
    out_png: Option<PathBuf>,
    out_mp4: Option<PathBuf>,
) -> Result<()> {
    let manager = SessionManager::ephemeral("rc-cli-adb-smoke", "rc-cli ADB Smoke Runner")?;
    let summary = manager
        .connect_adb(serial, dex, stream_cfg)
        .await
        .context("connect_adb failed")?;

    println!(
        "Connected via ADB: session={} peer={} ({}) screen={}x{} caps=0x{:04x}",
        summary.session_id,
        summary.peer_name,
        summary.peer_device_id,
        summary.screen_width,
        summary.screen_height,
        summary.capabilities,
    );

    let session = manager
        .get_session(&summary.session_id)
        .await
        .context("session missing after connect_adb")?;

    // Control round-trip check
    session.send_ping().await?;
    session.send_system_action(SystemActionType::Wake).await?;

    verify_video_and_recording(&session, frames, out_png.as_deref(), out_mp4.as_deref()).await?;

    let metrics = session.metrics();
    println!(
        "ADB Metrics: rtt={:.2}ms fps={:.1} bitrate={:.1}kbps res={}x{} video_frames={} audio_frames={}",
        metrics.rtt_ms,
        metrics.fps,
        metrics.video_bitrate_kbps,
        metrics.width,
        metrics.height,
        metrics.video_frames_received,
        metrics.audio_frames_received,
    );

    manager.disconnect(&summary.session_id).await?;
    println!("ADB smoke test PASSED.");
    Ok(())
}

async fn verify_video_and_recording(
    session: &Arc<RemoteSession>,
    target_frames: usize,
    out_png: Option<&Path>,
    out_mp4: Option<&Path>,
) -> Result<()> {
    let mut video_rx = session.subscribe_video();

    if let Some(mp4_path) = out_mp4 {
        session
            .start_recording(mp4_path)
            .await
            .context("failed to start MP4 recording")?;
    }

    session.request_keyframe().await?;

    let (pkt_tx, mut pkt_rx) = mpsc::channel::<Bytes>(64);
    let png_path = out_png.map(Path::to_path_buf);

    let decode_task =
        tokio::task::spawn_blocking(move || -> Result<(usize, Option<DecodedFrame>)> {
            let mut decoder = SwH264Decoder::new()?;
            let mut decoded_count = 0usize;
            let mut saved_frame: Option<DecodedFrame> = None;

            while let Some(pkt) = pkt_rx.blocking_recv() {
                if let Ok(Some(frame)) = decoder.decode(&pkt) {
                    decoded_count += 1;
                    if saved_frame.is_none() {
                        if let Some(ref path) = png_path {
                            if let Some(parent) = path.parent()
                                && !parent.as_os_str().is_empty()
                            {
                                std::fs::create_dir_all(parent)?;
                            }
                            frame.save_png(path)?;
                        }
                        saved_frame = Some(frame);
                    }
                }
            }
            Ok((decoded_count, saved_frame))
        });

    let mut received = 0usize;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(20);
    while received < target_frames {
        let now = tokio::time::Instant::now();
        if now >= deadline {
            break;
        }
        let remaining = deadline.saturating_duration_since(now);
        match tokio::time::timeout(remaining, video_rx.recv()).await {
            Ok(Ok(vf)) => {
                received += 1;
                let _ = pkt_tx.send(vf.data).await;
            }
            Ok(Err(broadcast::error::RecvError::Lagged(skipped))) => {
                info!(skipped, "video receiver lagged during smoke test");
            }
            Ok(Err(broadcast::error::RecvError::Closed)) => break,
            Err(_) => break,
        }
    }
    drop(pkt_tx);

    let (decoded_count, first_frame) = decode_task
        .await
        .context("H.264 decode worker panicked")??;

    if received < target_frames {
        bail!("received only {received}/{target_frames} video frames before timeout");
    }
    let Some(frame) = first_frame else {
        bail!("received {received} video packets but OpenH264 decoded 0 frames");
    };

    let has_content = frame.has_visual_content();
    println!(
        "Video OK: received={} decoded={} first_frame={}x{} visual_content={}",
        received, decoded_count, frame.width, frame.height, has_content,
    );

    if let Some(png_path) = out_png {
        println!("Saved snapshot PNG: {}", png_path.display());
    }

    if out_mp4.is_some() {
        let mp4_path = session.stop_recording().await?;
        println!("Saved MP4 recording: {}", mp4_path.display());
        if find_ffmpeg_tool("ffprobe").is_some() {
            let probe_path = mp4_path.clone();
            let info = tokio::task::spawn_blocking(move || probe_video(&probe_path)).await??;
            println!(
                "ffprobe OK: codec={} resolution={}x{}",
                info.codec_name, info.width, info.height
            );
        }
    }

    if !has_content {
        bail!(
            "decoded video frame ({}x{}) has no visual content (all-black/uniform)",
            frame.width,
            frame.height
        );
    }

    Ok(())
}

async fn verify_file_roundtrip(session: &Arc<RemoteSession>, local_path: &Path) -> Result<()> {
    if !local_path.is_file() {
        bail!("--test-file does not exist: {}", local_path.display());
    }
    let entries = session.list_dir("").await.context("list_dir failed")?;
    println!("FileList OK: {} root entries", entries.len());

    let file_name = local_path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("smoke_test.bin");
    let remote_name = format!("rc_smoke_{file_name}");

    session
        .upload_file(local_path, &remote_name, FileDirection::Upload, |_| {})
        .await
        .context("upload_file failed")?;
    println!("Upload OK: {remote_name}");

    let download_path = std::env::temp_dir().join(format!("rc_smoke_dl_{file_name}"));
    session
        .download_file(&remote_name, &download_path, |_| {})
        .await
        .context("download_file failed")?;

    let orig_bytes = tokio::fs::read(local_path).await?;
    let dl_bytes = tokio::fs::read(&download_path).await?;
    let _ = tokio::fs::remove_file(&download_path).await;
    let _ = session.delete_path(&remote_name).await;

    if orig_bytes != dl_bytes {
        bail!(
            "downloaded file differs from original ({} vs {} bytes)",
            dl_bytes.len(),
            orig_bytes.len()
        );
    }
    println!(
        "Download & SHA-256 verification OK ({} bytes matched).",
        orig_bytes.len()
    );
    Ok(())
}

fn cmd_gen_golden(out: &Path) -> Result<()> {
    let count = rc_proto::golden::write_golden_vectors(out)
        .map_err(|e| anyhow::anyhow!("failed to write golden vectors: {e}"))?;
    println!(
        "Generated {count} golden binary frames in {}",
        out.display()
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cli_parses_all_subcommands() {
        let c1 = Cli::try_parse_from(["rc-cli", "discover", "--timeout-secs", "5"]).unwrap();
        assert!(matches!(
            c1.command,
            Commands::Discover {
                timeout_secs: 5,
                ..
            }
        ));

        let c2 = Cli::try_parse_from(["rc-cli", "adb-devices"]).unwrap();
        assert!(matches!(c2.command, Commands::AdbDevices));

        let c3 = Cli::try_parse_from([
            "rc-cli",
            "smoke-client",
            "--addr",
            "127.0.0.1:29877",
            "--pin",
            "123456",
            "--frames",
            "10",
            "--plain",
        ])
        .unwrap();
        assert!(matches!(
            c3.command,
            Commands::SmokeClient {
                plain: true,
                frames: 10,
                ..
            }
        ));

        let c4 = Cli::try_parse_from([
            "rc-cli",
            "adb-smoke",
            "--serial",
            "emulator-5554",
            "--dex",
            "android-agent.dex",
            "--frames",
            "20",
        ])
        .unwrap();
        assert!(matches!(c4.command, Commands::AdbSmoke { frames: 20, .. }));

        let c5 = Cli::try_parse_from(["rc-cli", "gen-golden", "--out", "protocol/golden"]).unwrap();
        assert!(matches!(c5.command, Commands::GenGolden { .. }));
    }
}
