use thiserror::Error;

/// Errors produced while encoding, decoding, or validating wire protocol frames.
#[derive(Debug, Error, Clone, PartialEq, Eq)]
pub enum ProtoError {
    #[error("invalid frame magic: expected [0x52, 0x43], got [{0:#04x}, {1:#04x}]")]
    InvalidMagic(u8, u8),

    #[error("unsupported protocol version: {0}")]
    UnsupportedVersion(u8),

    #[error("invalid priority value: {0}")]
    InvalidPriority(u8),

    #[error("unknown message type: {0:#04x}")]
    UnknownMessageType(u8),

    #[error("payload too large: {0} bytes (max {1})")]
    PayloadTooLarge(usize, usize),

    #[error("unexpected end of buffer: needed {needed} bytes, only {remaining} available")]
    UnexpectedEof { needed: usize, remaining: usize },

    #[error("invalid boolean byte: {0:#04x}")]
    InvalidBool(u8),

    #[error("invalid enum discriminant {value} for {kind}")]
    InvalidEnum { kind: &'static str, value: u8 },

    #[error("invalid UTF-8 string in payload")]
    InvalidUtf8,

    #[error("invalid floating-point coordinate: {0}")]
    InvalidCoordinate(&'static str),

    #[error("trailing {0} unread bytes in message payload")]
    TrailingBytes(usize),

    #[error("invalid discovery beacon: {0}")]
    InvalidBeacon(String),
}
