//! Sandboxed bidirectional file transfer and directory operations service for Windows Host.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::UNIX_EPOCH;

use bytes::Bytes;
use rc_proto::{
    FILE_CHUNK_SIZE, FileDirection, FileEntry, FileListReqMsg, FileListRespMsg, FileOpReqMsg,
    FileOpRespMsg, FileOpType, FileTransferAckMsg, FileTransferChunkMsg, FileTransferDoneMsg,
    FileTransferInitMsg, Message,
};
use rc_transport::{PrioritySender, sanitize_path};
use sha2::{Digest, Sha256};
use tokio::fs::{self, File};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tracing::{debug, info, warn};

/// Default file transfer root directory (`%USERPROFILE%\Downloads` -> `%USERPROFILE%` -> `.`).
pub fn default_file_root() -> PathBuf {
    if let Ok(profile) = std::env::var("USERPROFILE") {
        let profile_path = PathBuf::from(profile);
        let downloads = profile_path.join("Downloads");
        if downloads.is_dir() {
            return downloads;
        }
        if profile_path.is_dir() {
            return profile_path;
        }
    }
    std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."))
}

struct ActiveUpload {
    final_path: PathBuf,
    temp_path: PathBuf,
    file: File,
    expected_sha256: [u8; 32],
    written: u64,
    hasher: Sha256,
}

/// Per-session file service scoped strictly under `root`.
pub struct FileService {
    root: PathBuf,
    active_uploads: HashMap<u64, ActiveUpload>,
}

impl FileService {
    pub fn new(root: PathBuf) -> Self {
        Self {
            root,
            active_uploads: HashMap::new(),
        }
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    /// Handle `FileListReq` and send `FileListResp` over `P3`.
    pub async fn handle_file_list(&self, req: FileListReqMsg, sender: &PrioritySender) {
        let resp = match sanitize_path(&self.root, &req.path) {
            Ok(target) => match list_directory(&target).await {
                Ok(entries) => FileListRespMsg {
                    req_id: req.req_id,
                    ok: true,
                    error: String::new(),
                    entries,
                },
                Err(err) => FileListRespMsg {
                    req_id: req.req_id,
                    ok: false,
                    error: err,
                    entries: Vec::new(),
                },
            },
            Err(e) => FileListRespMsg {
                req_id: req.req_id,
                ok: false,
                error: e.to_string(),
                entries: Vec::new(),
            },
        };
        let _ = sender.send(Message::FileListResp(resp)).await;
    }

    /// Handle `FileOpReq` (`MkDir`, `Delete`) and send `FileOpResp` over `P3`.
    pub async fn handle_file_op(&self, req: FileOpReqMsg, sender: &PrioritySender) {
        let resp = match req.op {
            FileOpType::InstallApk => FileOpRespMsg {
                req_id: req.req_id,
                ok: false,
                error: "InstallApk is not supported on Windows host".to_string(),
            },
            FileOpType::MkDir => match sanitize_path(&self.root, &req.path) {
                Ok(target) => match fs::create_dir_all(&target).await {
                    Ok(()) => FileOpRespMsg {
                        req_id: req.req_id,
                        ok: true,
                        error: String::new(),
                    },
                    Err(e) => FileOpRespMsg {
                        req_id: req.req_id,
                        ok: false,
                        error: e.to_string(),
                    },
                },
                Err(e) => FileOpRespMsg {
                    req_id: req.req_id,
                    ok: false,
                    error: e.to_string(),
                },
            },
            FileOpType::Delete => match sanitize_path(&self.root, &req.path) {
                Ok(target) => {
                    if target == self.root {
                        FileOpRespMsg {
                            req_id: req.req_id,
                            ok: false,
                            error: "refusing to delete file root directory".to_string(),
                        }
                    } else {
                        match delete_path(&target).await {
                            Ok(()) => FileOpRespMsg {
                                req_id: req.req_id,
                                ok: true,
                                error: String::new(),
                            },
                            Err(err) => FileOpRespMsg {
                                req_id: req.req_id,
                                ok: false,
                                error: err,
                            },
                        }
                    }
                }
                Err(e) => FileOpRespMsg {
                    req_id: req.req_id,
                    ok: false,
                    error: e.to_string(),
                },
            },
        };
        let _ = sender.send(Message::FileOpResp(resp)).await;
    }

    /// Handle `FileTransferInit` for Upload (Controller -> Host) or Download (Host -> Controller).
    pub async fn handle_transfer_init(
        &mut self,
        init: FileTransferInitMsg,
        sender: &PrioritySender,
    ) {
        match init.direction {
            FileDirection::ApkInstall => {
                let _ = sender
                    .send(Message::FileTransferAck(FileTransferAckMsg {
                        transfer_id: init.transfer_id,
                        accepted: false,
                        resume_offset: 0,
                        error: "ApkInstall is not supported on Windows host".to_string(),
                    }))
                    .await;
            }
            FileDirection::Upload => {
                self.start_upload(init, sender).await;
            }
            FileDirection::Download => {
                self.start_download(init, sender).await;
            }
        }
    }

    async fn start_upload(&mut self, init: FileTransferInitMsg, sender: &PrioritySender) {
        let final_path = match sanitize_path(&self.root, &init.remote_path) {
            Ok(p) => p,
            Err(e) => {
                let _ = sender
                    .send(Message::FileTransferAck(FileTransferAckMsg {
                        transfer_id: init.transfer_id,
                        accepted: false,
                        resume_offset: 0,
                        error: e.to_string(),
                    }))
                    .await;
                return;
            }
        };

        let Some(file_name) = final_path.file_name().and_then(|n| n.to_str()) else {
            let _ = sender
                .send(Message::FileTransferAck(FileTransferAckMsg {
                    transfer_id: init.transfer_id,
                    accepted: false,
                    resume_offset: 0,
                    error: "upload path must specify a file name".to_string(),
                }))
                .await;
            return;
        };

        let Some(parent) = final_path.parent() else {
            let _ = sender
                .send(Message::FileTransferAck(FileTransferAckMsg {
                    transfer_id: init.transfer_id,
                    accepted: false,
                    resume_offset: 0,
                    error: "upload path has no parent directory".to_string(),
                }))
                .await;
            return;
        };

        if let Err(e) = fs::create_dir_all(parent).await {
            let _ = sender
                .send(Message::FileTransferAck(FileTransferAckMsg {
                    transfer_id: init.transfer_id,
                    accepted: false,
                    resume_offset: 0,
                    error: format!("failed to create parent directory: {e}"),
                }))
                .await;
            return;
        }

        let temp_name = format!(".{file_name}.rcpart.{}", init.transfer_id);
        let temp_path = parent.join(temp_name);

        let file = match File::create(&temp_path).await {
            Ok(f) => f,
            Err(e) => {
                let _ = sender
                    .send(Message::FileTransferAck(FileTransferAckMsg {
                        transfer_id: init.transfer_id,
                        accepted: false,
                        resume_offset: 0,
                        error: format!("failed to create temp file: {e}"),
                    }))
                    .await;
                return;
            }
        };

        if let Some(prev) = self.active_uploads.insert(
            init.transfer_id,
            ActiveUpload {
                final_path: final_path.clone(),
                temp_path,
                file,
                expected_sha256: init.sha256,
                written: 0,
                hasher: Sha256::new(),
            },
        ) {
            drop(prev.file);
            let _ = fs::remove_file(&prev.temp_path).await;
        }

        debug!(
            transfer_id = init.transfer_id,
            path = %final_path.display(),
            total_size = init.total_size,
            "accepted file upload"
        );
        let _ = sender
            .send(Message::FileTransferAck(FileTransferAckMsg {
                transfer_id: init.transfer_id,
                accepted: true,
                resume_offset: 0,
                error: String::new(),
            }))
            .await;
    }

    /// Handle incoming `FileTransferChunk` for an active Upload.
    pub async fn handle_transfer_chunk(
        &mut self,
        chunk: FileTransferChunkMsg,
        sender: &PrioritySender,
    ) {
        let Some(upload) = self.active_uploads.get_mut(&chunk.transfer_id) else {
            let _ = sender
                .send(Message::FileTransferDone(FileTransferDoneMsg {
                    transfer_id: chunk.transfer_id,
                    ok: false,
                    sha256: [0u8; 32],
                    error: format!("unknown upload transfer_id {}", chunk.transfer_id),
                }))
                .await;
            return;
        };

        if chunk.offset != upload.written {
            let err_msg = format!(
                "out-of-order upload chunk: expected offset {}, got {}",
                upload.written, chunk.offset
            );
            if let Some(failed) = self.active_uploads.remove(&chunk.transfer_id) {
                drop(failed.file);
                let _ = fs::remove_file(&failed.temp_path).await;
            }
            let _ = sender
                .send(Message::FileTransferDone(FileTransferDoneMsg {
                    transfer_id: chunk.transfer_id,
                    ok: false,
                    sha256: [0u8; 32],
                    error: err_msg,
                }))
                .await;
            return;
        }

        if !chunk.data.is_empty() {
            if let Err(e) = upload.file.write_all(&chunk.data).await {
                if let Some(failed) = self.active_uploads.remove(&chunk.transfer_id) {
                    drop(failed.file);
                    let _ = fs::remove_file(&failed.temp_path).await;
                }
                let _ = sender
                    .send(Message::FileTransferDone(FileTransferDoneMsg {
                        transfer_id: chunk.transfer_id,
                        ok: false,
                        sha256: [0u8; 32],
                        error: format!("write failed: {e}"),
                    }))
                    .await;
                return;
            }
            upload.hasher.update(&chunk.data);
            upload.written = upload.written.saturating_add(chunk.data.len() as u64);
        }

        if !chunk.is_last {
            return;
        }

        let Some(mut completed) = self.active_uploads.remove(&chunk.transfer_id) else {
            return;
        };
        if let Err(e) = completed.file.flush().await {
            drop(completed.file);
            let _ = fs::remove_file(&completed.temp_path).await;
            let _ = sender
                .send(Message::FileTransferDone(FileTransferDoneMsg {
                    transfer_id: chunk.transfer_id,
                    ok: false,
                    sha256: [0u8; 32],
                    error: format!("flush failed: {e}"),
                }))
                .await;
            return;
        }
        // Explicitly close file handle before renaming on Windows.
        drop(completed.file);

        let actual_sha: [u8; 32] = completed.hasher.finalize().into();
        if completed.expected_sha256 != [0u8; 32] && actual_sha != completed.expected_sha256 {
            let _ = fs::remove_file(&completed.temp_path).await;
            let _ = sender
                .send(Message::FileTransferDone(FileTransferDoneMsg {
                    transfer_id: chunk.transfer_id,
                    ok: false,
                    sha256: actual_sha,
                    error: "sha256 verification failed".to_string(),
                }))
                .await;
            return;
        }

        // Atomic rename on same filesystem; replace existing target if needed on Windows.
        if let Err(first_err) = fs::rename(&completed.temp_path, &completed.final_path).await {
            let _ = fs::remove_file(&completed.final_path).await;
            if let Err(second_err) = fs::rename(&completed.temp_path, &completed.final_path).await {
                let _ = fs::remove_file(&completed.temp_path).await;
                let _ = sender
                    .send(Message::FileTransferDone(FileTransferDoneMsg {
                        transfer_id: chunk.transfer_id,
                        ok: false,
                        sha256: actual_sha,
                        error: format!("atomic rename failed: {first_err}; retry: {second_err}"),
                    }))
                    .await;
                return;
            }
        }

        info!(
            transfer_id = chunk.transfer_id,
            bytes = completed.written,
            path = %completed.final_path.display(),
            "completed file upload"
        );
        let _ = sender
            .send(Message::FileTransferDone(FileTransferDoneMsg {
                transfer_id: chunk.transfer_id,
                ok: true,
                sha256: actual_sha,
                error: String::new(),
            }))
            .await;
    }

    async fn start_download(&self, init: FileTransferInitMsg, sender: &PrioritySender) {
        let path = match sanitize_path(&self.root, &init.remote_path) {
            Ok(p) => p,
            Err(e) => {
                let _ = sender
                    .send(Message::FileTransferAck(FileTransferAckMsg {
                        transfer_id: init.transfer_id,
                        accepted: false,
                        resume_offset: 0,
                        error: e.to_string(),
                    }))
                    .await;
                return;
            }
        };

        let meta = match fs::metadata(&path).await {
            Ok(m) if m.is_file() => m,
            Ok(_) => {
                let _ = sender
                    .send(Message::FileTransferAck(FileTransferAckMsg {
                        transfer_id: init.transfer_id,
                        accepted: false,
                        resume_offset: 0,
                        error: "requested download path is not a regular file".to_string(),
                    }))
                    .await;
                return;
            }
            Err(e) => {
                let _ = sender
                    .send(Message::FileTransferAck(FileTransferAckMsg {
                        transfer_id: init.transfer_id,
                        accepted: false,
                        resume_offset: 0,
                        error: e.to_string(),
                    }))
                    .await;
                return;
            }
        };

        let total_size = meta.len();
        if init.offset > total_size {
            let _ = sender
                .send(Message::FileTransferAck(FileTransferAckMsg {
                    transfer_id: init.transfer_id,
                    accepted: false,
                    resume_offset: 0,
                    error: format!("offset {} exceeds file size {total_size}", init.offset),
                }))
                .await;
            return;
        }

        if sender
            .send(Message::FileTransferAck(FileTransferAckMsg {
                transfer_id: init.transfer_id,
                accepted: true,
                resume_offset: init.offset,
                error: String::new(),
            }))
            .await
            .is_err()
        {
            return;
        }

        let tx = sender.clone();
        let transfer_id = init.transfer_id;
        let start_offset = init.offset;
        tokio::spawn(async move {
            stream_download_file(transfer_id, path, total_size, start_offset, tx).await;
        });
    }

    /// Clean up any incomplete upload temp files when the session disconnects.
    pub async fn cleanup(&mut self) {
        for (_, upload) in self.active_uploads.drain() {
            drop(upload.file);
            let _ = fs::remove_file(&upload.temp_path).await;
        }
    }
}

async fn stream_download_file(
    transfer_id: u64,
    path: PathBuf,
    total_size: u64,
    start_offset: u64,
    sender: PrioritySender,
) {
    let mut file = match File::open(&path).await {
        Ok(f) => f,
        Err(e) => {
            let _ = sender
                .send(Message::FileTransferDone(FileTransferDoneMsg {
                    transfer_id,
                    ok: false,
                    sha256: [0u8; 32],
                    error: format!("failed to open file: {e}"),
                }))
                .await;
            return;
        }
    };

    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; FILE_CHUNK_SIZE];

    // If resuming from a non-zero offset, hash the skipped prefix so the final SHA-256 covers the full file.
    if start_offset > 0 {
        let mut remaining_prefix = start_offset;
        while remaining_prefix > 0 {
            let to_read = (remaining_prefix as usize).min(buf.len());
            match file.read(&mut buf[..to_read]).await {
                Ok(0) => break,
                Ok(n) => {
                    hasher.update(&buf[..n]);
                    remaining_prefix -= n as u64;
                }
                Err(e) => {
                    let _ = sender
                        .send(Message::FileTransferDone(FileTransferDoneMsg {
                            transfer_id,
                            ok: false,
                            sha256: [0u8; 32],
                            error: format!("failed to hash resume prefix: {e}"),
                        }))
                        .await;
                    return;
                }
            }
        }
        if let Err(e) = file.seek(std::io::SeekFrom::Start(start_offset)).await {
            let _ = sender
                .send(Message::FileTransferDone(FileTransferDoneMsg {
                    transfer_id,
                    ok: false,
                    sha256: [0u8; 32],
                    error: format!("seek failed: {e}"),
                }))
                .await;
            return;
        }
    }

    if total_size == start_offset {
        let _ = sender
            .send(Message::FileTransferChunk(FileTransferChunkMsg {
                transfer_id,
                offset: start_offset,
                is_last: true,
                data: Bytes::new(),
            }))
            .await;
        let sha: [u8; 32] = hasher.finalize().into();
        let _ = sender
            .send(Message::FileTransferDone(FileTransferDoneMsg {
                transfer_id,
                ok: true,
                sha256: sha,
                error: String::new(),
            }))
            .await;
        return;
    }

    let mut offset = start_offset;
    loop {
        match file.read(&mut buf).await {
            Ok(0) => break,
            Ok(n) => {
                hasher.update(&buf[..n]);
                let next_offset = offset.saturating_add(n as u64);
                let is_last = next_offset >= total_size;
                let chunk_msg = FileTransferChunkMsg {
                    transfer_id,
                    offset,
                    is_last,
                    data: Bytes::copy_from_slice(&buf[..n]),
                };
                if sender
                    .send(Message::FileTransferChunk(chunk_msg))
                    .await
                    .is_err()
                {
                    warn!(transfer_id, "download aborted: transport closed");
                    return;
                }
                offset = next_offset;
                if is_last {
                    break;
                }
            }
            Err(e) => {
                let _ = sender
                    .send(Message::FileTransferDone(FileTransferDoneMsg {
                        transfer_id,
                        ok: false,
                        sha256: [0u8; 32],
                        error: format!("read error: {e}"),
                    }))
                    .await;
                return;
            }
        }
    }

    let sha: [u8; 32] = hasher.finalize().into();
    info!(
        transfer_id,
        bytes = offset.saturating_sub(start_offset),
        path = %path.display(),
        "completed file download stream"
    );
    let _ = sender
        .send(Message::FileTransferDone(FileTransferDoneMsg {
            transfer_id,
            ok: true,
            sha256: sha,
            error: String::new(),
        }))
        .await;
}

async fn list_directory(dir: &Path) -> Result<Vec<FileEntry>, String> {
    let mut rd = fs::read_dir(dir).await.map_err(|e| e.to_string())?;
    let mut entries = Vec::new();

    while let Some(entry) = rd.next_entry().await.map_err(|e| e.to_string())? {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.ends_with(".rcpart") || name.contains(".rcpart.") {
            continue;
        }
        let Ok(meta) = entry.metadata().await else {
            continue;
        };
        let is_dir = meta.is_dir();
        let size = if is_dir { 0 } else { meta.len() };
        let modified_ms = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        entries.push(FileEntry {
            name,
            is_dir,
            size,
            modified_ms,
        });
    }

    entries.sort_by(|a, b| {
        b.is_dir
            .cmp(&a.is_dir)
            .then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase()))
    });
    Ok(entries)
}

async fn delete_path(target: &Path) -> Result<(), String> {
    let meta = fs::metadata(target).await.map_err(|e| e.to_string())?;
    if meta.is_dir() {
        fs::remove_dir_all(target).await.map_err(|e| e.to_string())
    } else {
        fs::remove_file(target).await.map_err(|e| e.to_string())
    }
}
