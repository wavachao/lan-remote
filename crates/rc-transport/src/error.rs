use thiserror::Error;

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("protocol error: {0}")]
    Proto(#[from] rc_proto::ProtoError),

    #[error("security error: {0}")]
    Security(#[from] rc_security::SecurityError),

    #[error("connection closed")]
    Closed,

    #[error("authentication rejected: {0}")]
    AuthRejected(String),

    #[error("unexpected handshake message")]
    UnexpectedHandshake,

    #[error("invalid or unsafe file path: {0}")]
    UnsafePath(String),
}
