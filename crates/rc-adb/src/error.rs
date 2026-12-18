use thiserror::Error;

#[derive(Debug, Error)]
pub enum AdbError {
    #[error("adb executable not found in known paths or PATH")]
    NotFound,

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("adb command `{command}` failed (code={code:?}): {stderr}")]
    CommandFailed {
        command: String,
        code: Option<i32>,
        stderr: String,
    },

    #[error("invalid argument: {0}")]
    InvalidArgument(String),

    #[error("invalid adb output: {0}")]
    InvalidOutput(String),
}
