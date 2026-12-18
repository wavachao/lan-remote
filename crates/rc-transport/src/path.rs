use std::path::{Component, Path, PathBuf};

use crate::error::TransportError;

/// Normalize and strictly sanitize a remote relative path under `root`.
/// Rejects null bytes, drive prefixes, and `..` traversal escaping `root`.
pub fn sanitize_path(root: &Path, remote_path: &str) -> Result<PathBuf, TransportError> {
    if remote_path.contains('\0') {
        return Err(TransportError::UnsafePath("null byte in path".to_string()));
    }
    let trimmed = remote_path.trim().replace('\\', "/");
    let rel_str = trimmed.trim_start_matches('/');
    let mut clean = PathBuf::new();

    for comp in Path::new(rel_str).components() {
        match comp {
            Component::Normal(part) => clean.push(part),
            Component::CurDir => {}
            Component::ParentDir => {
                if !clean.pop() {
                    return Err(TransportError::UnsafePath(format!(
                        "path traversal rejected: {remote_path}"
                    )));
                }
            }
            Component::Prefix(_) | Component::RootDir => {
                return Err(TransportError::UnsafePath(format!(
                    "absolute/prefix path rejected: {remote_path}"
                )));
            }
        }
    }

    Ok(root.join(clean))
}
