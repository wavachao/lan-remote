use thiserror::Error;

#[derive(Debug, Error)]
pub enum SecurityError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("certificate generation failed: {0}")]
    CertGen(String),

    #[error("invalid PEM material: {0}")]
    InvalidPem(String),

    #[error("TLS configuration error: {0}")]
    TlsConfig(String),

    #[error("JSON serialization error: {0}")]
    Json(#[from] serde_json::Error),

    #[error("fingerprint mismatch for peer {peer_id}: expected {expected}, got {actual}")]
    FingerprintMismatch {
        peer_id: String,
        expected: String,
        actual: String,
    },

    #[error("authentication failed")]
    AuthFailed,
}
