use thiserror::Error;

#[derive(Debug, Error)]
pub enum ClientError {
    #[error("transport error: {0}")]
    Transport(#[from] rc_transport::TransportError),

    #[error("security error: {0}")]
    Security(#[from] rc_security::SecurityError),

    #[error("protocol error: {0}")]
    Proto(#[from] rc_proto::ProtoError),

    #[error("media error: {0}")]
    Media(#[from] rc_media::MediaError),

    #[error("ADB error: {0}")]
    Adb(#[from] rc_adb::AdbError),

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("session not found: {0}")]
    SessionNotFound(String),

    #[error("remote host error: {0}")]
    RemoteError(String),

    #[error("operation timed out: {0}")]
    Timeout(String),

    #[error("file transfer rejected: {0}")]
    TransferRejected(String),

    #[error("file SHA-256 mismatch: expected {expected}, got {actual}")]
    ChecksumMismatch { expected: String, actual: String },

    #[error("recording error: {0}")]
    Recording(String),

    #[error("session closed")]
    Closed,
}
