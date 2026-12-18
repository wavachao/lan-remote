//! Safe Win32 Unicode clipboard service with SHA-256 loop-prevention and local change polling.

use std::sync::Mutex;
use std::sync::atomic::{AtomicU32, Ordering};
use std::time::Duration;

use rc_proto::ClipboardSyncMsg;
use sha2::{Digest, Sha256};
use tracing::trace;
use windows::Win32::Foundation::{GlobalFree, HANDLE, HGLOBAL, HWND};
use windows::Win32::System::DataExchange::{
    CloseClipboard, EmptyClipboard, GetClipboardData, GetClipboardSequenceNumber, OpenClipboard,
    SetClipboardData,
};
use windows::Win32::System::Memory::{
    GMEM_MOVEABLE, GlobalAlloc, GlobalLock, GlobalSize, GlobalUnlock,
};
use windows::Win32::System::Ole::CF_UNICODETEXT;

use crate::error::HostError;

/// RAII guard ensuring `CloseClipboard` is always called once `OpenClipboard` succeeds.
struct ClipboardOpenGuard;

impl ClipboardOpenGuard {
    fn open() -> Result<Self, HostError> {
        for _ in 0..5 {
            // SAFETY: Opening clipboard without an owner window is valid for read/write.
            if unsafe { OpenClipboard(HWND::default()) }.is_ok() {
                return Ok(Self);
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        Err(HostError::Clipboard(
            "OpenClipboard failed after retries (clipboard busy)".to_string(),
        ))
    }
}

impl Drop for ClipboardOpenGuard {
    fn drop(&mut self) {
        // SAFETY: Matches the successful `OpenClipboard` call in `open()`.
        let _ = unsafe { CloseClipboard() };
    }
}

/// RAII guard ensuring `GlobalUnlock` is always invoked after `GlobalLock`.
struct GlobalLockGuard(HGLOBAL);

impl Drop for GlobalLockGuard {
    fn drop(&mut self) {
        // SAFETY: `self.0` was successfully locked via `GlobalLock`.
        let _ = unsafe { GlobalUnlock(self.0) };
    }
}

/// Read Unicode text from the real Windows clipboard (`CF_UNICODETEXT`).
pub fn read_win32_clipboard_text() -> Result<Option<String>, HostError> {
    let _guard = ClipboardOpenGuard::open()?;
    let fmt = u32::from(CF_UNICODETEXT.0);
    // SAFETY: Clipboard is open via `_guard`.
    let handle = match unsafe { GetClipboardData(fmt) } {
        Ok(h) if !h.is_invalid() => h,
        _ => return Ok(None),
    };

    let hglobal = HGLOBAL(handle.0);
    // SAFETY: `hglobal` is owned by the clipboard while open.
    let byte_size = unsafe { GlobalSize(hglobal) };
    if byte_size < 2 {
        return Ok(None);
    }

    // SAFETY: Locking `hglobal` to read its UTF-16 contents; `_unlock` unlocks on drop.
    let ptr = unsafe { GlobalLock(hglobal) };
    if ptr.is_null() {
        return Err(HostError::Clipboard("GlobalLock returned null".to_string()));
    }
    let _unlock = GlobalLockGuard(hglobal);

    let max_u16 = byte_size / 2;
    // SAFETY: `ptr` points to at least `max_u16` `u16` values while locked.
    let slice = unsafe { std::slice::from_raw_parts(ptr.cast::<u16>(), max_u16) };
    let nul_pos = slice.iter().position(|&c| c == 0).unwrap_or(slice.len());
    Ok(Some(String::from_utf16_lossy(&slice[..nul_pos])))
}

/// Write Unicode text to the real Windows clipboard (`CF_UNICODETEXT`).
pub fn write_win32_clipboard_text(text: &str) -> Result<(), HostError> {
    let _guard = ClipboardOpenGuard::open()?;

    let mut utf16: Vec<u16> = text.encode_utf16().collect();
    utf16.push(0);
    let byte_len = utf16
        .len()
        .checked_mul(std::mem::size_of::<u16>())
        .ok_or_else(|| HostError::Clipboard("clipboard text size overflow".to_string()))?;

    // SAFETY: Allocates moveable global memory for clipboard ownership transfer.
    let hglobal = unsafe { GlobalAlloc(GMEM_MOVEABLE, byte_len) }
        .map_err(|e| HostError::Clipboard(format!("GlobalAlloc failed: {e}")))?;

    // Copy UTF-16 buffer into allocated global memory.
    let copy_res = (|| -> Result<(), HostError> {
        // SAFETY: `hglobal` was just allocated with `byte_len` bytes.
        let ptr = unsafe { GlobalLock(hglobal) };
        if ptr.is_null() {
            return Err(HostError::Clipboard("GlobalLock returned null".to_string()));
        }
        let _unlock = GlobalLockGuard(hglobal);
        // SAFETY: Destination has exact capacity `byte_len` bytes.
        unsafe {
            std::ptr::copy_nonoverlapping(utf16.as_ptr().cast::<u8>(), ptr.cast::<u8>(), byte_len);
        }
        Ok(())
    })();

    if let Err(e) = copy_res {
        // SAFETY: Transfer to Windows did not happen; we still own `hglobal`.
        let _ = unsafe { GlobalFree(hglobal) };
        return Err(e);
    }

    // SAFETY: Clipboard is open via `_guard`.
    if let Err(e) = unsafe { EmptyClipboard() } {
        let _ = unsafe { GlobalFree(hglobal) };
        return Err(HostError::Clipboard(format!("EmptyClipboard failed: {e}")));
    }

    let fmt = u32::from(CF_UNICODETEXT.0);
    // SAFETY: Passing `hglobal` to `SetClipboardData`; on success Windows owns the memory.
    if let Err(e) = unsafe { SetClipboardData(fmt, HANDLE(hglobal.0)) } {
        let _ = unsafe { GlobalFree(hglobal) };
        return Err(HostError::Clipboard(format!(
            "SetClipboardData failed: {e}"
        )));
    }

    Ok(())
}

/// Compute SHA-256 digest of UTF-8 clipboard text.
pub fn hash_clipboard_text(text: &str) -> [u8; 32] {
    Sha256::digest(text.as_bytes()).into()
}

/// Thread-safe clipboard service with echo-loop suppression (`origin_id` + `sha256`).
pub struct ClipboardService {
    device_id: String,
    in_memory_only: bool,
    memory_text: Mutex<Option<String>>,
    last_hash: Mutex<Option<[u8; 32]>>,
    last_seq: AtomicU32,
}

impl ClipboardService {
    /// Create a clipboard service. When `in_memory_only` is `true`, clipboard operations
    /// use an isolated in-memory store (safe for headless/CI tests without clobbering host clipboard).
    pub fn new(device_id: impl Into<String>, in_memory_only: bool) -> Self {
        let initial_seq = if in_memory_only {
            0
        } else {
            // SAFETY: Thread-safe Win32 query returning current clipboard sequence number.
            unsafe { GetClipboardSequenceNumber() }
        };
        Self {
            device_id: device_id.into(),
            in_memory_only,
            memory_text: Mutex::new(None),
            last_hash: Mutex::new(None),
            last_seq: AtomicU32::new(initial_seq),
        }
    }

    /// Apply an incoming remote `ClipboardSyncMsg` if it is neither from our own `device_id`
    /// nor identical to the last synced content hash. Returns `Ok(true)` if applied.
    pub fn apply_remote(&self, msg: &ClipboardSyncMsg) -> Result<bool, HostError> {
        if msg.origin_id == self.device_id {
            trace!("ignoring self-originated ClipboardSync");
            return Ok(false);
        }

        let computed_hash = hash_clipboard_text(&msg.text);
        {
            let guard = self
                .last_hash
                .lock()
                .map_err(|_| HostError::Clipboard("clipboard hash mutex poisoned".to_string()))?;
            if *guard == Some(computed_hash) {
                trace!("ignoring duplicate ClipboardSync content hash");
                return Ok(false);
            }
        }

        if self.in_memory_only {
            let mut mem = self
                .memory_text
                .lock()
                .map_err(|_| HostError::Clipboard("memory clipboard mutex poisoned".to_string()))?;
            *mem = Some(msg.text.clone());
        } else {
            write_win32_clipboard_text(&msg.text)?;
            // SAFETY: Refresh sequence number so our own write isn't re-emitted by the poller.
            let seq = unsafe { GetClipboardSequenceNumber() };
            self.last_seq.store(seq, Ordering::Relaxed);
        }

        let mut guard = self
            .last_hash
            .lock()
            .map_err(|_| HostError::Clipboard("clipboard hash mutex poisoned".to_string()))?;
        *guard = Some(computed_hash);
        Ok(true)
    }

    /// Simulate or write local clipboard text (primarily useful for tests and local tools).
    pub fn set_local_text(&self, text: &str) -> Result<(), HostError> {
        if self.in_memory_only {
            let mut mem = self
                .memory_text
                .lock()
                .map_err(|_| HostError::Clipboard("memory clipboard mutex poisoned".to_string()))?;
            *mem = Some(text.to_string());
            self.last_seq.fetch_add(1, Ordering::Relaxed);
            Ok(())
        } else {
            write_win32_clipboard_text(text)
        }
    }

    /// Read current text from the configured clipboard backend.
    pub fn current_text(&self) -> Result<Option<String>, HostError> {
        if self.in_memory_only {
            let mem = self
                .memory_text
                .lock()
                .map_err(|_| HostError::Clipboard("memory clipboard mutex poisoned".to_string()))?;
            Ok(mem.clone())
        } else {
            read_win32_clipboard_text()
        }
    }

    /// Poll for a local clipboard change since the last check.
    /// Emits `Some(ClipboardSyncMsg)` only when new non-empty text differs from `last_hash`.
    pub fn poll_local_change(&self) -> Result<Option<ClipboardSyncMsg>, HostError> {
        if !self.in_memory_only {
            // SAFETY: Thread-safe Win32 query.
            let seq = unsafe { GetClipboardSequenceNumber() };
            let prev = self.last_seq.load(Ordering::Relaxed);
            if seq == prev {
                return Ok(None);
            }
            self.last_seq.store(seq, Ordering::Relaxed);
        }

        let Some(text) = self.current_text()? else {
            return Ok(None);
        };
        if text.is_empty() {
            return Ok(None);
        }

        let hash = hash_clipboard_text(&text);
        let mut guard = self
            .last_hash
            .lock()
            .map_err(|_| HostError::Clipboard("clipboard hash mutex poisoned".to_string()))?;
        if *guard == Some(hash) {
            return Ok(None);
        }
        *guard = Some(hash);
        Ok(Some(ClipboardSyncMsg {
            origin_id: self.device_id.clone(),
            content_hash: hash,
            text,
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clipboard_service_suppresses_echo_loops() {
        let svc = ClipboardService::new("win-host-1", true);

        // Self-originated message must be ignored.
        let self_msg = ClipboardSyncMsg::from_text("win-host-1", "hello");
        assert!(!svc.apply_remote(&self_msg).unwrap());

        // Remote message is applied and does NOT trigger a local poll echo.
        let remote_msg = ClipboardSyncMsg::from_text("android-1", "你好剪贴板");
        assert!(svc.apply_remote(&remote_msg).unwrap());
        assert_eq!(svc.current_text().unwrap().as_deref(), Some("你好剪贴板"));
        assert!(svc.poll_local_change().unwrap().is_none());

        // Duplicate remote message with same content is suppressed.
        assert!(!svc.apply_remote(&remote_msg).unwrap());

        // Genuine local change emits a ClipboardSyncMsg once.
        svc.set_local_text("updated locally").unwrap();
        let emitted = svc.poll_local_change().unwrap().unwrap();
        assert_eq!(emitted.origin_id, "win-host-1");
        assert_eq!(emitted.text, "updated locally");
        assert_eq!(emitted.content_hash, hash_clipboard_text("updated locally"));
        assert!(svc.poll_local_change().unwrap().is_none());
    }
}
