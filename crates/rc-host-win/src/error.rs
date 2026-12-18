use thiserror::Error;

/// Unified error type for the Windows Host (`rc-host-win`).
#[derive(Debug, Error)]
pub enum HostError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("protocol error: {0}")]
    Proto(#[from] rc_proto::ProtoError),

    #[error("security error: {0}")]
    Security(#[from] rc_security::SecurityError),

    #[error("transport error: {0}")]
    Transport(#[from] rc_transport::TransportError),

    #[error("discovery error: {0}")]
    Discovery(#[from] rc_discovery::DiscoveryError),

    #[error("media error: {0}")]
    Media(#[from] rc_media::MediaError),

    #[error("screen capture error: {0}")]
    Capture(String),

    #[error("video encoder error: {0}")]
    Encoder(String),

    #[error("audio capture error: {0}")]
    Audio(String),

    #[error("input injection error: {0}")]
    Input(String),

    #[error("clipboard error: {0}")]
    Clipboard(String),

    #[error("windows API error: {0}")]
    Win32(String),
}
