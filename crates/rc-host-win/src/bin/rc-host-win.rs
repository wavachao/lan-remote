//! Standalone CLI entrypoint for running the Windows Host (`rc-host-win`).

use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;

use anyhow::Result;
use clap::Parser;
use rc_host_win::{EncoderPreference, WindowsHostConfig, WindowsHostServer, default_file_root};
use rc_proto::DEFAULT_TCP_PORT;
use tracing::info;
use tracing_subscriber::EnvFilter;

#[derive(Debug, Parser)]
#[command(
    name = "rc-host-win",
    about = "LAN Remote Control Windows Host (DXGI/GDI screen stream, WASAPI loopback, SendInput, files, clipboard)"
)]
struct Args {
    /// IP address to bind the TCP listener to.
    #[arg(long, default_value = "0.0.0.0")]
    bind: IpAddr,

    /// TCP port to listen on.
    #[arg(long, default_value_t = DEFAULT_TCP_PORT)]
    port: u16,

    /// 6-digit pairing PIN (auto-generated if omitted).
    #[arg(long)]
    pin: Option<String>,

    /// Custom device ID advertised in Hello and LAN discovery.
    #[arg(long)]
    device_id: Option<String>,

    /// Human-readable device name.
    #[arg(long)]
    device_name: Option<String>,

    /// Root directory exposed to remote file browser / transfer.
    #[arg(long)]
    file_root: Option<PathBuf>,

    /// Disable TLS 1.3 transport (plain TCP — for local diagnostics only).
    #[arg(long, default_value_t = false)]
    no_tls: bool,

    /// Disable UDP LAN discovery beacon broadcasting.
    #[arg(long, default_value_t = false)]
    no_discovery: bool,

    /// Validate input events without invoking real Win32 SendInput.
    #[arg(long, default_value_t = false)]
    dry_run_input: bool,

    /// Directory to persist TLS certificate & private key.
    #[arg(long)]
    identity_dir: Option<PathBuf>,

    /// JSON file path to persist trusted controller tokens.
    #[arg(long)]
    trusted_store: Option<PathBuf>,

    /// Prefer FFmpeg hardware H.264 encoder (NVENC / Media Foundation) with OpenH264 fallback.
    #[arg(long, default_value_t = false)]
    hw_encode: bool,
}

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info")),
        )
        .init();

    let args = Args::parse();
    let mut config = WindowsHostConfig {
        bind_addr: SocketAddr::new(args.bind, args.port),
        pin: args.pin,
        use_tls: !args.no_tls,
        enable_discovery: !args.no_discovery,
        file_root: args.file_root.unwrap_or_else(default_file_root),
        dry_run_input: args.dry_run_input,
        identity_dir: args.identity_dir,
        trusted_store_path: args.trusted_store,
        encoder_preference: if args.hw_encode {
            EncoderPreference::FfmpegHardware
        } else {
            EncoderPreference::Software
        },
        ..WindowsHostConfig::default()
    };

    if let Some(id) = args.device_id {
        config.device_id = id;
    }
    if let Some(name) = args.device_name {
        config.device_name = name;
    }

    let file_root_display = config.file_root.display().to_string();
    let handle = WindowsHostServer::start(config).await?;

    info!(
        addr = %handle.local_addr(),
        device_id = %handle.device_id(),
        fingerprint = %handle.fingerprint(),
        file_root = %file_root_display,
        "Windows Host ready — press Ctrl+C to stop"
    );
    // Print pairing details to stdout for operator convenience (never log raw PIN via tracing).
    println!("Listening:   {}", handle.local_addr());
    println!("Pairing PIN: {}", handle.pin());
    println!("Fingerprint: {}", handle.fingerprint());
    println!("File Root:   {file_root_display}");

    tokio::signal::ctrl_c().await?;
    info!("Ctrl+C received; shutting down Windows Host");
    handle.stop().await;
    Ok(())
}
