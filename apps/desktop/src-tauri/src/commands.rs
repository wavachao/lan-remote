//! Typed Tauri v2 IPC command surface bridging the React frontend to
//! `rc-client`, `rc-discovery`, `rc-adb`, `rc-host-win`, and `rc-security`.

use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::PathBuf;

use rc_adb::{AdbDevice, AppProvisionResult, PERSISTENT_AGENT_PORT, PersistentAgentDeployResult};
use rc_client::{SessionMetrics, SessionSummary, default_stream_config};
use rc_discovery::DiscoveredDevice;
use rc_host_win::{
    ConnectedClientInfo, EncoderPreference, WindowsHostConfig, WindowsHostServer, default_file_root,
};
use rc_proto::{
    DEFAULT_TCP_PORT, FileDirection, FileEntry, KeyEventMsg, MouseEventMsg, StreamConfigMsg,
    SystemActionType, TouchEventMsg,
};
use rc_security::{TrustedPeer, generate_pin};
use rc_transport::ClientAuth;
use serde::{Deserialize, Serialize};
use tauri::State;
use tracing::info;

use crate::native_dialog::{
    DefaultLocalPaths, PickFilesOptions, PickFolderOptions, open_in_file_manager as open_in_fm,
    pick_files_async, pick_folder_async, resolve_default_local_paths,
};
use crate::state::{
    AppState, LocalHostRuntime, SavedDevice, detect_local_lan_ips, find_android_agent_dex,
    find_android_app_apk, now_ms,
};

#[derive(Debug, Clone, Deserialize)]
pub struct ConnectLanRequest {
    pub host: String,
    pub port: u16,
    pub pin: Option<String>,
    pub use_tls: bool,
    pub expected_fingerprint: Option<String>,
    pub peer_device_id: Option<String>,
    pub stream_config: Option<StreamConfigMsg>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ConnectAdbRequest {
    pub serial: String,
    pub dex_path: Option<String>,
    pub stream_config: Option<StreamConfigMsg>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct StartLocalHostRequest {
    pub port: Option<u16>,
    pub pin: Option<String>,
    pub device_name: Option<String>,
    pub use_tls: Option<bool>,
    pub enable_discovery: Option<bool>,
    pub file_root: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct LocalHostStatus {
    pub running: bool,
    pub device_id: Option<String>,
    pub device_name: Option<String>,
    pub lan_ips: Vec<String>,
    pub port: Option<u16>,
    pub pin: Option<String>,
    pub fingerprint: Option<String>,
    pub use_tls: bool,
    pub file_root: Option<String>,
    pub connected_clients: Vec<ConnectedClientInfo>,
}

#[derive(Debug, Clone, Serialize)]
pub struct GroupActionResult {
    pub session_id: String,
    pub ok: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
pub struct SnapshotResult {
    pub path: String,
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Clone, Serialize)]
pub struct RecordingResult {
    pub path: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct DeployPersistentAgentRequest {
    pub serial: String,
    pub port: Option<u16>,
    pub pin: Option<String>,
    pub auto_connect: Option<bool>,
}

#[derive(Debug, Clone, Serialize)]
pub struct DeployPersistentAgentResponse {
    pub deploy: PersistentAgentDeployResult,
    pub pin: String,
    pub session: Option<SessionSummary>,
    pub connect_warning: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ProvisionAndroidAppRequest {
    pub serial: String,
    pub apk_path: Option<String>,
    pub host_port: Option<u16>,
    pub host_pin: Option<String>,
    pub enable_boot_autostart: Option<bool>,
}

#[derive(Debug, Clone, Serialize)]
pub struct ProvisionAndroidAppResponse {
    pub result: AppProvisionResult,
    pub pin: String,
}

fn map_group_results(
    results: Vec<(String, Result<(), rc_client::ClientError>)>,
) -> Vec<GroupActionResult> {
    results
        .into_iter()
        .map(|(session_id, res)| match res {
            Ok(()) => GroupActionResult {
                session_id,
                ok: true,
                error: None,
            },
            Err(e) => GroupActionResult {
                session_id,
                ok: false,
                error: Some(e.to_string()),
            },
        })
        .collect()
}

fn sanitize_filename_component(raw: &str) -> String {
    let cleaned: String = raw
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect();
    if cleaned.is_empty() {
        "session".to_string()
    } else {
        cleaned
    }
}

async fn resolve_socket_addr(host: &str, port: u16) -> Result<SocketAddr, String> {
    let trimmed = host.trim();
    if trimmed.is_empty() {
        return Err("host address cannot be empty".to_string());
    }
    if let Ok(ip) = trimmed.parse::<IpAddr>() {
        return Ok(SocketAddr::new(ip, port));
    }
    let mut addrs = tokio::net::lookup_host((trimmed, port))
        .await
        .map_err(|e| format!("failed to resolve '{trimmed}:{port}': {e}"))?;
    addrs
        .next()
        .ok_or_else(|| format!("no address resolved for '{trimmed}:{port}'"))
}

// ---------------------------------------------------------------------------
// Discovery, ADB & Media Bridge
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn list_discovered_devices(
    state: State<'_, AppState>,
) -> Result<Vec<DiscoveredDevice>, String> {
    match &state.discovery {
        Some(scanner) => {
            let mut devices = scanner.devices().await;
            devices.sort_by(|a, b| a.beacon.device_name.cmp(&b.beacon.device_name));
            Ok(devices)
        }
        None => Ok(Vec::new()),
    }
}

#[tauri::command]
pub async fn list_adb_devices(state: State<'_, AppState>) -> Result<Vec<AdbDevice>, String> {
    let adb = state.adb_client()?;
    adb.list_devices().await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn connect_adb_wireless(
    state: State<'_, AppState>,
    host_port: String,
) -> Result<String, String> {
    let adb = state.adb_client()?;
    adb.connect_wireless(host_port.trim())
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub fn get_media_ws_port(state: State<'_, AppState>) -> u16 {
    state.media_ws_port
}

// ---------------------------------------------------------------------------
// Session Lifecycle
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn connect_lan_device(
    state: State<'_, AppState>,
    request: ConnectLanRequest,
) -> Result<SessionSummary, String> {
    let addr = resolve_socket_addr(&request.host, request.port).await?;
    let stream_cfg = request.stream_config.unwrap_or_else(default_stream_config);

    let pin_trimmed = request
        .pin
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let auth = if let Some(pin) = pin_trimmed {
        ClientAuth::Pin(pin.to_string())
    } else if let Some(ref peer_id) = request.peer_device_id {
        let store = state.session_manager.trust_store();
        let maybe_token = store
            .read()
            .await
            .get(peer_id)
            .and_then(TrustedPeer::session_token);
        if let Some(tok) = maybe_token {
            ClientAuth::SessionToken(tok)
        } else {
            let saved_pin = state
                .saved_devices
                .lock()
                .await
                .find_by_peer_id(peer_id)
                .and_then(|d| d.pin.clone())
                .filter(|p| !p.trim().is_empty());
            match saved_pin {
                Some(p) => ClientAuth::Pin(p),
                None => {
                    return Err(
                        "PIN is required for first-time connection to this device".to_string()
                    );
                }
            }
        }
    } else {
        return Err("PIN is required to connect".to_string());
    };

    let expected_fp = request
        .expected_fingerprint
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    let summary = if request.use_tls {
        state
            .session_manager
            .connect_lan(addr, auth, expected_fp.clone(), stream_cfg)
            .await
            .map_err(|e| e.to_string())?
    } else {
        state
            .session_manager
            .connect_plain_direct(addr, auth, stream_cfg)
            .await
            .map_err(|e| e.to_string())?
    };

    // Remember successfully connected LAN device for quick 1-click reconnect
    let saved_id = format!("{}:{}", summary.peer_device_id, request.port);
    let existing_auto = state
        .saved_devices
        .lock()
        .await
        .find_by_peer_id(&summary.peer_device_id)
        .map(|d| d.auto_connect)
        .unwrap_or(false);
    let _ = state.saved_devices.lock().await.upsert(SavedDevice {
        id: saved_id,
        name: summary.peer_name.clone(),
        host: request.host.trim().to_string(),
        port: request.port,
        pin: pin_trimmed.map(str::to_string),
        use_tls: request.use_tls,
        peer_device_id: Some(summary.peer_device_id.clone()),
        expected_fingerprint: summary.peer_fingerprint.clone().or(expected_fp),
        is_privileged_agent: !request.use_tls && request.port == PERSISTENT_AGENT_PORT,
        adb_endpoint: None,
        auto_connect: existing_auto,
        last_connected_ms: now_ms(),
    });

    Ok(summary)
}

#[tauri::command]
pub async fn connect_adb_device(
    state: State<'_, AppState>,
    request: ConnectAdbRequest,
) -> Result<SessionSummary, String> {
    let serial = request.serial.trim();
    if serial.is_empty() {
        return Err("ADB serial cannot be empty".to_string());
    }

    let dex_path = match request
        .dex_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(explicit) => PathBuf::from(explicit),
        None => find_android_agent_dex().ok_or_else(|| {
            "android-agent.dex not found; build apps/android-agent first or specify dex_path"
                .to_string()
        })?,
    };

    if !dex_path.is_file() {
        return Err(format!(
            "android-agent DEX file does not exist: {}",
            dex_path.display()
        ));
    }

    let stream_cfg = request.stream_config.unwrap_or_else(default_stream_config);
    state
        .session_manager
        .connect_adb(serial, &dex_path, stream_cfg)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn disconnect_device(
    state: State<'_, AppState>,
    session_id: String,
) -> Result<(), String> {
    state
        .session_manager
        .disconnect(&session_id)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn list_sessions(state: State<'_, AppState>) -> Result<Vec<SessionSummary>, String> {
    let mut sessions = state.session_manager.list_sessions().await;
    sessions.sort_by(|a, b| a.session_id.cmp(&b.session_id));
    Ok(sessions)
}

#[tauri::command]
pub async fn get_session_metrics(
    state: State<'_, AppState>,
    session_id: String,
) -> Result<SessionMetrics, String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    Ok(session.metrics())
}

#[tauri::command]
pub async fn update_stream_config(
    state: State<'_, AppState>,
    session_id: String,
    config: StreamConfigMsg,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session
        .update_stream_config(config)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn request_keyframe(
    state: State<'_, AppState>,
    session_id: String,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session.request_keyframe().await.map_err(|e| e.to_string())
}

// ---------------------------------------------------------------------------
// Input & Group Control
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn send_touch(
    state: State<'_, AppState>,
    session_id: String,
    event: TouchEventMsg,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session.send_touch(event).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn send_mouse(
    state: State<'_, AppState>,
    session_id: String,
    event: MouseEventMsg,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session.send_mouse(event).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn send_key(
    state: State<'_, AppState>,
    session_id: String,
    event: KeyEventMsg,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session.send_key(event).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn send_text(
    state: State<'_, AppState>,
    session_id: String,
    text: String,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session.send_text(text).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn send_system_action(
    state: State<'_, AppState>,
    session_id: String,
    action: SystemActionType,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session
        .send_system_action(action)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn broadcast_group_touch(
    state: State<'_, AppState>,
    session_ids: Vec<String>,
    event: TouchEventMsg,
) -> Result<Vec<GroupActionResult>, String> {
    let results = state
        .session_manager
        .broadcast_touch(&session_ids, event)
        .await;
    Ok(map_group_results(results))
}

#[tauri::command]
pub async fn broadcast_group_key(
    state: State<'_, AppState>,
    session_ids: Vec<String>,
    event: KeyEventMsg,
) -> Result<Vec<GroupActionResult>, String> {
    let results = state
        .session_manager
        .broadcast_key(&session_ids, event)
        .await;
    Ok(map_group_results(results))
}

#[tauri::command]
pub async fn broadcast_group_text(
    state: State<'_, AppState>,
    session_ids: Vec<String>,
    text: String,
) -> Result<Vec<GroupActionResult>, String> {
    let results = state
        .session_manager
        .broadcast_text(&session_ids, text)
        .await;
    Ok(map_group_results(results))
}

#[tauri::command]
pub async fn broadcast_group_system_action(
    state: State<'_, AppState>,
    session_ids: Vec<String>,
    action: SystemActionType,
) -> Result<Vec<GroupActionResult>, String> {
    let results = state
        .session_manager
        .broadcast_system_action(&session_ids, action)
        .await;
    Ok(map_group_results(results))
}

// ---------------------------------------------------------------------------
// Media Recording & Snapshot
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn start_recording(
    state: State<'_, AppState>,
    session_id: String,
    output_path: Option<String>,
) -> Result<RecordingResult, String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;

    let defaults = resolve_default_local_paths(&state.data_dir, &default_file_root());
    let safe_id = sanitize_filename_component(&session_id);
    let path = match output_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(p) => {
            let candidate = PathBuf::from(p);
            let is_mp4 = candidate
                .extension()
                .and_then(|e| e.to_str())
                .is_some_and(|e| e.eq_ignore_ascii_case("mp4"));
            if candidate.is_dir() || !is_mp4 {
                candidate.join(format!("{safe_id}_{}.mp4", now_ms()))
            } else {
                candidate
            }
        }
        None => PathBuf::from(defaults.recordings_dir).join(format!("{safe_id}_{}.mp4", now_ms())),
    };

    if let Some(parent) = path.parent()
        && !parent.as_os_str().is_empty()
    {
        tokio::fs::create_dir_all(parent)
            .await
            .map_err(|e| format!("failed to create recordings directory: {e}"))?;
    }

    session
        .start_recording(&path)
        .await
        .map_err(|e| e.to_string())?;
    Ok(RecordingResult {
        path: path.display().to_string(),
    })
}

#[tauri::command]
pub async fn stop_recording(
    state: State<'_, AppState>,
    session_id: String,
) -> Result<RecordingResult, String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    let path = session.stop_recording().await.map_err(|e| e.to_string())?;
    Ok(RecordingResult {
        path: path.display().to_string(),
    })
}

#[tauri::command]
pub async fn take_snapshot(
    state: State<'_, AppState>,
    session_id: String,
    output_path: Option<String>,
) -> Result<SnapshotResult, String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;

    let defaults = resolve_default_local_paths(&state.data_dir, &default_file_root());
    let safe_id = sanitize_filename_component(&session_id);
    let path = match output_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(p) => {
            let candidate = PathBuf::from(p);
            let is_png = candidate
                .extension()
                .and_then(|e| e.to_str())
                .is_some_and(|e| e.eq_ignore_ascii_case("png"));
            if candidate.is_dir() || !is_png {
                candidate.join(format!("{safe_id}_{}.png", now_ms()))
            } else {
                candidate
            }
        }
        None => PathBuf::from(defaults.snapshots_dir).join(format!("{safe_id}_{}.png", now_ms())),
    };

    if let Some(parent) = path.parent()
        && !parent.as_os_str().is_empty()
    {
        tokio::fs::create_dir_all(parent)
            .await
            .map_err(|e| format!("failed to create snapshots directory: {e}"))?;
    }

    let decoded = session
        .snapshot_png(&path)
        .await
        .map_err(|e| e.to_string())?;
    Ok(SnapshotResult {
        path: path.display().to_string(),
        width: decoded.width,
        height: decoded.height,
    })
}

// ---------------------------------------------------------------------------
// Clipboard
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn send_clipboard(
    state: State<'_, AppState>,
    session_id: String,
    text: String,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session
        .send_clipboard(text)
        .await
        .map_err(|e| e.to_string())
}

// ---------------------------------------------------------------------------
// Files & APK Installation
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn list_remote_files(
    state: State<'_, AppState>,
    session_id: String,
    path: String,
) -> Result<Vec<FileEntry>, String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    let mut entries = session.list_dir(path).await.map_err(|e| e.to_string())?;
    entries.sort_by(|a, b| b.is_dir.cmp(&a.is_dir).then_with(|| a.name.cmp(&b.name)));
    Ok(entries)
}

#[tauri::command]
pub async fn create_remote_dir(
    state: State<'_, AppState>,
    session_id: String,
    path: String,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session.mkdir(path).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn delete_remote_path(
    state: State<'_, AppState>,
    session_id: String,
    path: String,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    session.delete_path(path).await.map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn upload_remote_file(
    state: State<'_, AppState>,
    session_id: String,
    local_path: String,
    remote_path: String,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    let local = PathBuf::from(local_path.trim());
    if !local.is_file() {
        return Err(format!("local file does not exist: {}", local.display()));
    }
    session
        .upload_file(&local, remote_path, FileDirection::Upload, |_| {})
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn download_remote_file(
    state: State<'_, AppState>,
    session_id: String,
    remote_path: String,
    local_path: String,
) -> Result<String, String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;
    let mut dst = PathBuf::from(local_path.trim());
    if dst.is_dir() {
        let base_name = remote_path
            .rsplit(['/', '\\'])
            .find(|s| !s.is_empty())
            .unwrap_or("download.bin");
        dst = dst.join(base_name);
    }
    if let Some(parent) = dst.parent()
        && !parent.as_os_str().is_empty()
    {
        tokio::fs::create_dir_all(parent)
            .await
            .map_err(|e| format!("failed to create download directory: {e}"))?;
    }
    session
        .download_file(remote_path, &dst, |_| {})
        .await
        .map_err(|e| e.to_string())?;
    Ok(dst.display().to_string())
}

#[tauri::command]
pub async fn install_apk_adb(
    state: State<'_, AppState>,
    serial: String,
    apk_path: String,
) -> Result<String, String> {
    let adb = state.adb_client()?;
    let apk = PathBuf::from(apk_path.trim());
    adb.install_apk(serial.trim(), &apk)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn install_apk_remote(
    state: State<'_, AppState>,
    session_id: String,
    remote_path: String,
    local_apk_path: Option<String>,
) -> Result<(), String> {
    let session = state
        .session_manager
        .get_session(&session_id)
        .await
        .ok_or_else(|| format!("session not found: {session_id}"))?;

    if let Some(local_str) = local_apk_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let local = PathBuf::from(local_str);
        if !local.is_file() {
            return Err(format!("APK file does not exist: {}", local.display()));
        }
        let target_remote = if remote_path.trim().is_empty() {
            let fname = local
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("app.apk");
            format!("/data/local/tmp/{fname}")
        } else {
            remote_path.trim().to_string()
        };
        session
            .upload_file(&local, target_remote, FileDirection::ApkInstall, |_| {})
            .await
            .map_err(|e| e.to_string())
    } else {
        session
            .install_apk_remote(remote_path)
            .await
            .map_err(|e| e.to_string())
    }
}

// ---------------------------------------------------------------------------
// Local Windows Host ("允许本机被控")
// ---------------------------------------------------------------------------

async fn build_local_host_status(guard: &Option<LocalHostRuntime>) -> LocalHostStatus {
    let lan_ips = detect_local_lan_ips();
    match guard {
        Some(rt) => {
            let clients = rt.handle.connected_clients().await;
            LocalHostStatus {
                running: true,
                device_id: Some(rt.handle.device_id().to_string()),
                device_name: Some(rt.device_name.clone()),
                lan_ips,
                port: Some(rt.handle.local_addr().port()),
                pin: Some(rt.handle.pin()),
                fingerprint: Some(rt.handle.fingerprint().to_string()),
                use_tls: rt.use_tls,
                file_root: Some(rt.file_root.display().to_string()),
                connected_clients: clients,
            }
        }
        None => LocalHostStatus {
            running: false,
            device_id: None,
            device_name: None,
            lan_ips,
            port: None,
            pin: None,
            fingerprint: None,
            use_tls: true,
            file_root: None,
            connected_clients: Vec::new(),
        },
    }
}

#[tauri::command]
pub async fn start_local_host(
    state: State<'_, AppState>,
    request: Option<StartLocalHostRequest>,
) -> Result<LocalHostStatus, String> {
    let mut guard = state.local_host.lock().await;
    if guard.is_some() {
        return Ok(build_local_host_status(&guard).await);
    }

    let req = request.unwrap_or(StartLocalHostRequest {
        port: None,
        pin: None,
        device_name: None,
        use_tls: None,
        enable_discovery: None,
        file_root: None,
    });

    let port = req.port.unwrap_or(DEFAULT_TCP_PORT);
    let use_tls = req.use_tls.unwrap_or(true);
    let enable_discovery = req.enable_discovery.unwrap_or(true);
    let device_name = req
        .device_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| {
            std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows-Host".to_string())
        });
    let file_root = req
        .file_root
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(default_file_root);

    let host_identity_dir = state.data_dir.join("host_identity");
    let host_trust_path = state.data_dir.join("host_trusted_peers.json");
    let device_id = format!("{}-host", state.session_manager.identity().device_id);

    let config = WindowsHostConfig {
        bind_addr: SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port),
        device_id,
        device_name: device_name.clone(),
        pin: req
            .pin
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string),
        use_tls,
        enable_discovery,
        file_root: file_root.clone(),
        dry_run_input: false,
        identity_dir: Some(host_identity_dir),
        trusted_store_path: Some(host_trust_path),
        encoder_preference: EncoderPreference::Auto,
    };

    let handle = WindowsHostServer::start(config)
        .await
        .map_err(|e| e.to_string())?;
    info!(
        port = handle.local_addr().port(),
        "local Windows Host enabled"
    );

    *guard = Some(LocalHostRuntime {
        handle,
        device_name,
        use_tls,
        file_root,
        started_at_ms: now_ms(),
    });

    Ok(build_local_host_status(&guard).await)
}

#[tauri::command]
pub async fn stop_local_host(state: State<'_, AppState>) -> Result<LocalHostStatus, String> {
    let runtime = {
        let mut guard = state.local_host.lock().await;
        guard.take()
    };
    if let Some(rt) = runtime {
        rt.handle.stop().await;
        info!("local Windows Host disabled");
    }
    let guard = state.local_host.lock().await;
    Ok(build_local_host_status(&guard).await)
}

#[tauri::command]
pub async fn get_local_host_status(state: State<'_, AppState>) -> Result<LocalHostStatus, String> {
    let guard = state.local_host.lock().await;
    Ok(build_local_host_status(&guard).await)
}

#[tauri::command]
pub async fn rotate_local_host_pin(state: State<'_, AppState>) -> Result<String, String> {
    let guard = state.local_host.lock().await;
    let Some(rt) = guard.as_ref() else {
        return Err("local Windows Host is not running".to_string());
    };
    Ok(rt.handle.rotate_pin())
}

#[tauri::command]
pub async fn kick_local_host_client(
    state: State<'_, AppState>,
    session_id: u64,
) -> Result<bool, String> {
    let guard = state.local_host.lock().await;
    let Some(rt) = guard.as_ref() else {
        return Err("local Windows Host is not running".to_string());
    };
    Ok(rt.handle.kick_client(session_id).await)
}

// ---------------------------------------------------------------------------
// Trusted Peers (TOFU)
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn list_trusted_peers(state: State<'_, AppState>) -> Result<Vec<TrustedPeer>, String> {
    let store = state.session_manager.trust_store();
    let mut peers = store.read().await.list();
    peers.sort_by_key(|a| std::cmp::Reverse(a.last_seen_ms));
    Ok(peers)
}

#[tauri::command]
pub async fn revoke_trusted_peer(
    state: State<'_, AppState>,
    device_id: String,
) -> Result<bool, String> {
    let store = state.session_manager.trust_store();
    let res = store
        .write()
        .await
        .revoke(&device_id)
        .map_err(|e| e.to_string())?;
    Ok(res)
}

// ---------------------------------------------------------------------------
// Saved Devices, Persistent LAN Agent & One-Click App Provisioning
// ---------------------------------------------------------------------------

#[tauri::command]
pub async fn list_saved_devices(state: State<'_, AppState>) -> Result<Vec<SavedDevice>, String> {
    Ok(state.saved_devices.lock().await.list())
}

#[tauri::command]
pub async fn upsert_saved_device(
    state: State<'_, AppState>,
    device: SavedDevice,
) -> Result<Vec<SavedDevice>, String> {
    state.saved_devices.lock().await.upsert(device)
}

#[tauri::command]
pub async fn delete_saved_device(
    state: State<'_, AppState>,
    id: String,
) -> Result<Vec<SavedDevice>, String> {
    state.saved_devices.lock().await.remove(&id)
}

#[tauri::command]
pub async fn set_saved_device_auto_connect(
    state: State<'_, AppState>,
    id: String,
    auto_connect: bool,
) -> Result<Vec<SavedDevice>, String> {
    state
        .saved_devices
        .lock()
        .await
        .set_auto_connect(&id, auto_connect)
}

#[tauri::command]
pub async fn enable_adb_tcpip(
    state: State<'_, AppState>,
    serial: String,
    port: Option<u16>,
) -> Result<String, String> {
    let adb = state.adb_client()?;
    let tcp_port = port.unwrap_or(5555);
    adb.enable_tcpip(serial.trim(), tcp_port)
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn deploy_persistent_agent(
    state: State<'_, AppState>,
    request: DeployPersistentAgentRequest,
) -> Result<DeployPersistentAgentResponse, String> {
    let serial = request.serial.trim();
    if serial.is_empty() {
        return Err("ADB serial cannot be empty".to_string());
    }
    let dex_path = find_android_agent_dex()
        .ok_or_else(|| "android-agent.dex not found; build apps/android-agent first".to_string())?;
    let port = request.port.unwrap_or(PERSISTENT_AGENT_PORT);
    let pin = request
        .pin
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(generate_pin);
    let auto_connect = request.auto_connect.unwrap_or(true);

    let adb = state.adb_client()?;
    let deploy = adb
        .deploy_persistent_agent(serial, &dex_path, port, &pin)
        .await
        .map_err(|e| e.to_string())?;

    let saved_id = format!("{}:{}", deploy.device_id, deploy.port);
    let _ = state.saved_devices.lock().await.upsert(SavedDevice {
        id: saved_id,
        name: format!("{} (特权常驻)", deploy.device_name),
        host: deploy.device_ip.clone(),
        port: deploy.port,
        pin: Some(pin.clone()),
        use_tls: false,
        peer_device_id: Some(deploy.device_id.clone()),
        expected_fingerprint: None,
        is_privileged_agent: true,
        adb_endpoint: Some(serial.to_string()),
        auto_connect,
        last_connected_ms: now_ms(),
    });

    // Immediately connect directly over LAN (no ADB forward needed!)
    let mut session = None;
    let mut connect_warning = None;
    if let Ok(addr) = resolve_socket_addr(&deploy.device_ip, deploy.port).await {
        match state
            .session_manager
            .connect_plain_direct(addr, ClientAuth::Pin(pin.clone()), default_stream_config())
            .await
        {
            Ok(summary) => session = Some(summary),
            Err(e) => {
                connect_warning = Some(format!(
                    "常驻服务已部署，但局域网直连失败 ({}:{}): {e}",
                    deploy.device_ip, deploy.port
                ));
            }
        }
    }

    Ok(DeployPersistentAgentResponse {
        deploy,
        pin,
        session,
        connect_warning,
    })
}

#[tauri::command]
pub async fn stop_persistent_agent(
    state: State<'_, AppState>,
    serial: String,
) -> Result<(), String> {
    let adb = state.adb_client()?;
    adb.stop_persistent_agent(serial.trim())
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
pub async fn provision_android_app(
    state: State<'_, AppState>,
    request: ProvisionAndroidAppRequest,
) -> Result<ProvisionAndroidAppResponse, String> {
    let serial = request.serial.trim();
    if serial.is_empty() {
        return Err("ADB serial cannot be empty".to_string());
    }
    let apk_path = match request
        .apk_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(explicit) => Some(PathBuf::from(explicit)),
        None => find_android_app_apk(),
    };
    let host_port = request.host_port.unwrap_or(DEFAULT_TCP_PORT);
    let pin = request
        .host_pin
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(generate_pin);
    let enable_boot_autostart = request.enable_boot_autostart.unwrap_or(true);

    let adb = state.adb_client()?;
    let result = adb
        .provision_android_app(
            serial,
            apk_path.as_deref(),
            host_port,
            &pin,
            enable_boot_autostart,
        )
        .await
        .map_err(|e| e.to_string())?;

    let saved_id = format!("android-app-{}:{}", result.device_ip, result.port);
    let _ = state.saved_devices.lock().await.upsert(SavedDevice {
        id: saved_id,
        name: format!("Android 独立保底 ({})", result.device_ip),
        host: result.device_ip.clone(),
        port: result.port,
        pin: Some(pin.clone()),
        use_tls: true,
        peer_device_id: None,
        expected_fingerprint: None,
        is_privileged_agent: false,
        adb_endpoint: Some(serial.to_string()),
        auto_connect: false,
        last_connected_ms: now_ms(),
    });

    Ok(ProvisionAndroidAppResponse { result, pin })
}

// ---------------------------------------------------------------------------
// Native File / Folder Pickers & OS Explorer Integration
// ---------------------------------------------------------------------------

fn extract_owner_hwnd(window: &tauri::WebviewWindow) -> Option<isize> {
    #[cfg(windows)]
    {
        window.hwnd().ok().map(|h| h.0 as isize)
    }
    #[cfg(not(windows))]
    {
        let _ = window;
        None
    }
}

#[tauri::command]
pub async fn pick_local_files(
    window: tauri::WebviewWindow,
    options: Option<PickFilesOptions>,
) -> Result<Vec<String>, String> {
    let hwnd = extract_owner_hwnd(&window);
    pick_files_async(hwnd, options.unwrap_or_default()).await
}

#[tauri::command]
pub async fn pick_local_folder(
    window: tauri::WebviewWindow,
    options: Option<PickFolderOptions>,
) -> Result<Option<String>, String> {
    let hwnd = extract_owner_hwnd(&window);
    pick_folder_async(hwnd, options.unwrap_or_default()).await
}

#[tauri::command]
pub fn open_in_file_manager(path: String) -> Result<(), String> {
    open_in_fm(&path)
}

#[tauri::command]
pub fn get_default_local_paths(state: State<'_, AppState>) -> Result<DefaultLocalPaths, String> {
    Ok(resolve_default_local_paths(
        &state.data_dir,
        &default_file_root(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_filename_component_strips_path_separators() {
        assert_eq!(sanitize_filename_component("win/host:1"), "win_host_1");
        assert_eq!(sanitize_filename_component("pixel-7_2"), "pixel-7_2");
        assert_eq!(sanitize_filename_component(""), "session");
    }

    #[test]
    fn map_group_results_preserves_order_and_errors() {
        let input = vec![
            ("s1".to_string(), Ok(())),
            (
                "s2".to_string(),
                Err(rc_client::ClientError::SessionNotFound("s2".to_string())),
            ),
        ];
        let out = map_group_results(input);
        assert_eq!(out.len(), 2);
        assert!(out[0].ok);
        assert!(out[0].error.is_none());
        assert!(!out[1].ok);
        assert!(out[1].error.as_deref().unwrap_or("").contains("s2"));
    }
}
