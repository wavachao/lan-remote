//! Native OS file/folder picker dialogs and Explorer reveal helpers.
//!
//! Runs Win32 `IFileOpenDialog` on a dedicated STA thread so it never blocks
//! the Tokio async runtime and never collides with MTA-initialized worker threads.

use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use tokio::sync::oneshot;

/// File extension filter entry for native open-file dialogs.
#[derive(Debug, Clone, Deserialize)]
pub struct FileFilterSpec {
    pub name: String,
    /// Semicolon-delimited glob pattern, e.g. `"*.apk"` or `"*.png;*.jpg"`.
    pub pattern: String,
}

/// Options for picking one or more local files.
#[derive(Debug, Clone, Default, Deserialize)]
pub struct PickFilesOptions {
    pub title: Option<String>,
    pub initial_dir: Option<String>,
    #[serde(default)]
    pub filters: Vec<FileFilterSpec>,
    #[serde(default)]
    pub multiple: bool,
}

/// Options for picking a local folder.
#[derive(Debug, Clone, Default, Deserialize)]
pub struct PickFolderOptions {
    pub title: Option<String>,
    pub initial_dir: Option<String>,
}

/// User-friendly local default directories exposed to the frontend.
#[derive(Debug, Clone, Serialize)]
pub struct DefaultLocalPaths {
    pub downloads_dir: String,
    pub snapshots_dir: String,
    pub recordings_dir: String,
    pub host_file_root: String,
}

/// Resolve user-friendly default directories on the local machine.
pub fn resolve_default_local_paths(data_dir: &Path, host_file_root: &Path) -> DefaultLocalPaths {
    let user_home = std::env::var("USERPROFILE")
        .or_else(|_| std::env::var("HOME"))
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .map(PathBuf::from);

    let downloads_dir = user_home
        .as_ref()
        .map(|h| h.join("Downloads"))
        .filter(|p| p.is_dir())
        .or_else(|| user_home.as_ref().map(|h| h.join("Downloads")))
        .unwrap_or_else(|| data_dir.join("downloads"));

    let snapshots_dir = user_home
        .as_ref()
        .map(|h| h.join("Pictures").join("LANRemote"))
        .unwrap_or_else(|| data_dir.join("snapshots"));

    let recordings_dir = user_home
        .as_ref()
        .map(|h| h.join("Videos").join("LANRemote"))
        .unwrap_or_else(|| data_dir.join("recordings"));

    DefaultLocalPaths {
        downloads_dir: downloads_dir.display().to_string(),
        snapshots_dir: snapshots_dir.display().to_string(),
        recordings_dir: recordings_dir.display().to_string(),
        host_file_root: host_file_root.display().to_string(),
    }
}

/// Open a native OS file picker dialog asynchronously without blocking Tokio.
pub async fn pick_files_async(
    owner_hwnd: Option<isize>,
    options: PickFilesOptions,
) -> Result<Vec<String>, String> {
    let (tx, rx) = oneshot::channel();
    std::thread::Builder::new()
        .name("rc-file-dialog".to_string())
        .spawn(move || {
            let res = pick_files_blocking(owner_hwnd, &options);
            let _ = tx.send(res);
        })
        .map_err(|e| format!("failed to spawn file dialog thread: {e}"))?;

    rx.await
        .map_err(|_| "file dialog worker terminated unexpectedly".to_string())?
}

/// Open a native OS folder picker dialog asynchronously without blocking Tokio.
pub async fn pick_folder_async(
    owner_hwnd: Option<isize>,
    options: PickFolderOptions,
) -> Result<Option<String>, String> {
    let (tx, rx) = oneshot::channel();
    std::thread::Builder::new()
        .name("rc-folder-dialog".to_string())
        .spawn(move || {
            let res = pick_folder_blocking(owner_hwnd, &options);
            let _ = tx.send(res);
        })
        .map_err(|e| format!("failed to spawn folder dialog thread: {e}"))?;

    rx.await
        .map_err(|_| "folder dialog worker terminated unexpectedly".to_string())?
}

/// Reveal a file or open a directory in the native OS file manager.
pub fn open_in_file_manager(raw_path: &str) -> Result<(), String> {
    let trimmed = raw_path.trim();
    if trimmed.is_empty() {
        return Err("path cannot be empty".to_string());
    }
    let path = PathBuf::from(trimmed);

    #[cfg(windows)]
    {
        use std::process::Command;

        if path.is_file() {
            let arg = format!("/select,{}", path.display());
            Command::new("explorer.exe")
                .arg(arg)
                .spawn()
                .map_err(|e| format!("failed to launch Explorer: {e}"))?;
            return Ok(());
        }

        let target_dir = if path.is_dir() {
            path
        } else if let Some(parent) = path.parent()
            && parent.is_dir()
        {
            parent.to_path_buf()
        } else {
            // Create requested directory if it looks like a managed save folder (no file extension)
            if path.extension().is_none() && std::fs::create_dir_all(&path).is_ok() {
                path
            } else {
                return Err(format!("path does not exist: {}", path.display()));
            }
        };

        Command::new("explorer.exe")
            .arg(target_dir)
            .spawn()
            .map_err(|e| format!("failed to launch Explorer: {e}"))?;
        Ok(())
    }

    #[cfg(not(windows))]
    {
        let _ = path;
        Err("file manager reveal is only supported on Windows in this build".to_string())
    }
}

#[cfg(windows)]
fn pick_files_blocking(
    owner_hwnd: Option<isize>,
    options: &PickFilesOptions,
) -> Result<Vec<String>, String> {
    use windows::Win32::Foundation::{ERROR_CANCELLED, HWND};
    use windows::Win32::System::Com::{
        CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED, CoCreateInstance, CoInitializeEx,
        CoTaskMemFree, CoUninitialize,
    };
    use windows::Win32::UI::Shell::Common::COMDLG_FILTERSPEC;
    use windows::Win32::UI::Shell::{
        FOS_ALLOWMULTISELECT, FOS_FILEMUSTEXIST, FOS_FORCEFILESYSTEM, FOS_PATHMUSTEXIST,
        FileOpenDialog, IFileOpenDialog, IShellItem, SHCreateItemFromParsingName,
        SIGDN_FILESYSPATH,
    };
    use windows::core::{HSTRING, PCWSTR};

    struct ComStaGuard {
        should_uninit: bool,
    }
    impl Drop for ComStaGuard {
        fn drop(&mut self) {
            if self.should_uninit {
                // SAFETY: Paired with successful CoInitializeEx on the same thread.
                unsafe { CoUninitialize() };
            }
        }
    }

    // SAFETY: Running on a dedicated OS thread with Win32 COM STA initialization.
    unsafe {
        let hr = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let _guard = ComStaGuard {
            should_uninit: hr.is_ok(),
        };

        let dialog: IFileOpenDialog = CoCreateInstance(&FileOpenDialog, None, CLSCTX_INPROC_SERVER)
            .map_err(|e| format!("failed to create Windows file dialog: {e}"))?;

        let mut flags = dialog
            .GetOptions()
            .map_err(|e| format!("failed to query dialog options: {e}"))?;
        flags |= FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST | FOS_FILEMUSTEXIST;
        if options.multiple {
            flags |= FOS_ALLOWMULTISELECT;
        }
        dialog
            .SetOptions(flags)
            .map_err(|e| format!("failed to set dialog options: {e}"))?;

        if let Some(title) = options
            .title
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            let title_h = HSTRING::from(title);
            let _ = dialog.SetTitle(&title_h);
        }

        if let Some(dir) = options
            .initial_dir
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            && Path::new(dir).is_dir()
        {
            let dir_h = HSTRING::from(dir);
            if let Ok(folder_item) = SHCreateItemFromParsingName::<_, _, IShellItem>(&dir_h, None) {
                let _ = dialog.SetFolder(&folder_item);
            }
        }

        // Keep owned UTF-16 buffers alive until Show() completes.
        let mut owned_filters: Vec<(HSTRING, HSTRING)> = Vec::new();
        for f in &options.filters {
            if !f.name.trim().is_empty() && !f.pattern.trim().is_empty() {
                owned_filters.push((
                    HSTRING::from(f.name.trim()),
                    HSTRING::from(f.pattern.trim()),
                ));
            }
        }
        if !owned_filters.is_empty() {
            let specs: Vec<COMDLG_FILTERSPEC> = owned_filters
                .iter()
                .map(|(name, pattern)| COMDLG_FILTERSPEC {
                    pszName: PCWSTR::from_raw(name.as_ptr()),
                    pszSpec: PCWSTR::from_raw(pattern.as_ptr()),
                })
                .collect();
            let _ = dialog.SetFileTypes(&specs);
        }

        let hwnd = owner_hwnd
            .map(|h| HWND(h as *mut core::ffi::c_void))
            .unwrap_or_default();

        if let Err(err) = dialog.Show(hwnd) {
            if err.code() == windows::core::HRESULT::from_win32(ERROR_CANCELLED.0) {
                return Ok(Vec::new());
            }
            return Err(format!("file dialog failed: {err}"));
        }

        let mut selected = Vec::new();
        if options.multiple {
            let items = dialog
                .GetResults()
                .map_err(|e| format!("failed to read selected files: {e}"))?;
            let count = items
                .GetCount()
                .map_err(|e| format!("failed to count selected files: {e}"))?;
            for i in 0..count {
                if let Ok(item) = items.GetItemAt(i)
                    && let Ok(pwstr) = item.GetDisplayName(SIGDN_FILESYSPATH)
                {
                    let path_str = pwstr.to_string().unwrap_or_default();
                    CoTaskMemFree(Some(pwstr.0.cast()));
                    if !path_str.is_empty() {
                        selected.push(path_str);
                    }
                }
            }
        } else if let Ok(item) = dialog.GetResult()
            && let Ok(pwstr) = item.GetDisplayName(SIGDN_FILESYSPATH)
        {
            let path_str = pwstr.to_string().unwrap_or_default();
            CoTaskMemFree(Some(pwstr.0.cast()));
            if !path_str.is_empty() {
                selected.push(path_str);
            }
        }

        Ok(selected)
    }
}

#[cfg(windows)]
fn pick_folder_blocking(
    owner_hwnd: Option<isize>,
    options: &PickFolderOptions,
) -> Result<Option<String>, String> {
    use windows::Win32::Foundation::{ERROR_CANCELLED, HWND};
    use windows::Win32::System::Com::{
        CLSCTX_INPROC_SERVER, COINIT_APARTMENTTHREADED, CoCreateInstance, CoInitializeEx,
        CoTaskMemFree, CoUninitialize,
    };
    use windows::Win32::UI::Shell::{
        FOS_FORCEFILESYSTEM, FOS_PATHMUSTEXIST, FOS_PICKFOLDERS, FileOpenDialog, IFileOpenDialog,
        IShellItem, SHCreateItemFromParsingName, SIGDN_FILESYSPATH,
    };
    use windows::core::HSTRING;

    struct ComStaGuard {
        should_uninit: bool,
    }
    impl Drop for ComStaGuard {
        fn drop(&mut self) {
            if self.should_uninit {
                // SAFETY: Paired with successful CoInitializeEx on the same thread.
                unsafe { CoUninitialize() };
            }
        }
    }

    // SAFETY: Running on a dedicated OS thread with Win32 COM STA initialization.
    unsafe {
        let hr = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let _guard = ComStaGuard {
            should_uninit: hr.is_ok(),
        };

        let dialog: IFileOpenDialog = CoCreateInstance(&FileOpenDialog, None, CLSCTX_INPROC_SERVER)
            .map_err(|e| format!("failed to create Windows folder dialog: {e}"))?;

        let mut flags = dialog
            .GetOptions()
            .map_err(|e| format!("failed to query dialog options: {e}"))?;
        flags |= FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST;
        dialog
            .SetOptions(flags)
            .map_err(|e| format!("failed to set dialog options: {e}"))?;

        if let Some(title) = options
            .title
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            let title_h = HSTRING::from(title);
            let _ = dialog.SetTitle(&title_h);
        }

        if let Some(dir) = options
            .initial_dir
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            && Path::new(dir).is_dir()
        {
            let dir_h = HSTRING::from(dir);
            if let Ok(folder_item) = SHCreateItemFromParsingName::<_, _, IShellItem>(&dir_h, None) {
                let _ = dialog.SetFolder(&folder_item);
            }
        }

        let hwnd = owner_hwnd
            .map(|h| HWND(h as *mut core::ffi::c_void))
            .unwrap_or_default();

        if let Err(err) = dialog.Show(hwnd) {
            if err.code() == windows::core::HRESULT::from_win32(ERROR_CANCELLED.0) {
                return Ok(None);
            }
            return Err(format!("folder dialog failed: {err}"));
        }

        let item = dialog
            .GetResult()
            .map_err(|e| format!("failed to read selected folder: {e}"))?;
        let pwstr = item
            .GetDisplayName(SIGDN_FILESYSPATH)
            .map_err(|e| format!("failed to resolve folder path: {e}"))?;
        let path_str = pwstr.to_string().unwrap_or_default();
        CoTaskMemFree(Some(pwstr.0.cast()));
        if path_str.is_empty() {
            Ok(None)
        } else {
            Ok(Some(path_str))
        }
    }
}

#[cfg(not(windows))]
fn pick_files_blocking(
    _owner_hwnd: Option<isize>,
    _options: &PickFilesOptions,
) -> Result<Vec<String>, String> {
    Err("native file dialog is only implemented on Windows".to_string())
}

#[cfg(not(windows))]
fn pick_folder_blocking(
    _owner_hwnd: Option<isize>,
    _options: &PickFolderOptions,
) -> Result<Option<String>, String> {
    Err("native folder dialog is only implemented on Windows".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resolve_default_local_paths_returns_non_empty_paths() {
        let data_dir = PathBuf::from("C:\\temp\\rc-data");
        let host_root = PathBuf::from("C:\\temp\\rc-host");
        let paths = resolve_default_local_paths(&data_dir, &host_root);
        assert!(!paths.downloads_dir.is_empty());
        assert!(!paths.snapshots_dir.is_empty());
        assert!(!paths.recordings_dir.is_empty());
        assert_eq!(paths.host_file_root, host_root.display().to_string());
    }
}
