//! Shared Tauri desktop application state: `SessionManager`, LAN `DiscoveryScanner`,
//! local `WindowsHostServer` handle, ADB helper paths, and media WebSocket port.

use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result};
use rc_adb::AdbClient;
use rc_client::SessionManager;
use rc_discovery::DiscoveryScanner;
use rc_host_win::HostHandle;
use rc_proto::DEFAULT_DISCOVERY_PORT;
use rc_security::{DeviceIdentity, TrustedPeerStore, generate_random_32};
use serde::{Deserialize, Serialize};
use tokio::sync::Mutex;
use tracing::{info, warn};

use crate::media_ws::MediaWsServer;

const DISCOVERY_PEER_TTL: Duration = Duration::from_secs(12);

/// A saved/remembered remote device profile persisted in `saved_devices.json`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct SavedDevice {
    pub id: String,
    pub name: String,
    pub host: String,
    pub port: u16,
    pub pin: Option<String>,
    pub use_tls: bool,
    pub peer_device_id: Option<String>,
    pub expected_fingerprint: Option<String>,
    pub is_privileged_agent: bool,
    pub adb_endpoint: Option<String>,
    pub auto_connect: bool,
    pub last_connected_ms: u64,
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct SavedDeviceFile {
    devices: Vec<SavedDevice>,
}

/// Persistent store of remembered LAN/agent devices for 1-click & startup auto-reconnect.
#[derive(Debug)]
pub struct SavedDeviceStore {
    path: PathBuf,
    devices: Vec<SavedDevice>,
}

impl SavedDeviceStore {
    pub fn load(path: impl Into<PathBuf>) -> Self {
        let path = path.into();
        if let Ok(content) = std::fs::read_to_string(&path)
            && let Ok(parsed) = serde_json::from_str::<SavedDeviceFile>(&content)
        {
            return Self {
                path,
                devices: parsed.devices,
            };
        }
        Self {
            path,
            devices: Vec::new(),
        }
    }

    pub fn list(&self) -> Vec<SavedDevice> {
        let mut out = self.devices.clone();
        out.sort_by_key(|d| std::cmp::Reverse(d.last_connected_ms));
        out
    }

    pub fn find_by_peer_id(&self, peer_device_id: &str) -> Option<&SavedDevice> {
        self.devices
            .iter()
            .find(|d| d.peer_device_id.as_deref() == Some(peer_device_id))
    }

    pub fn upsert(&mut self, mut device: SavedDevice) -> Result<Vec<SavedDevice>, String> {
        if device.last_connected_ms == 0 {
            device.last_connected_ms = now_ms();
        }
        if let Some(existing) = self.devices.iter_mut().find(|d| {
            d.id == device.id
                || (device.peer_device_id.is_some()
                    && d.peer_device_id == device.peer_device_id
                    && d.port == device.port)
        }) {
            // Preserve existing PIN or auto_connect if caller left PIN blank
            if device.pin.as_deref().unwrap_or("").trim().is_empty() {
                device.pin = existing.pin.clone();
            }
            if device.adb_endpoint.is_none() {
                device.adb_endpoint = existing.adb_endpoint.clone();
            }
            *existing = device;
        } else {
            self.devices.push(device);
        }
        self.save()?;
        Ok(self.list())
    }

    pub fn remove(&mut self, id: &str) -> Result<Vec<SavedDevice>, String> {
        self.devices.retain(|d| d.id != id);
        self.save()?;
        Ok(self.list())
    }

    pub fn set_auto_connect(
        &mut self,
        id: &str,
        auto_connect: bool,
    ) -> Result<Vec<SavedDevice>, String> {
        if let Some(existing) = self.devices.iter_mut().find(|d| d.id == id) {
            existing.auto_connect = auto_connect;
            self.save()?;
        }
        Ok(self.list())
    }

    fn save(&self) -> Result<(), String> {
        if let Some(parent) = self.path.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|e| format!("failed to create saved devices directory: {e}"))?;
        }
        let file = SavedDeviceFile {
            devices: self.devices.clone(),
        };
        let json = serde_json::to_string_pretty(&file)
            .map_err(|e| format!("failed to serialize saved devices: {e}"))?;
        std::fs::write(&self.path, json)
            .map_err(|e| format!("failed to write saved devices: {e}"))?;
        Ok(())
    }
}

/// Metadata for the optional running local Windows Host ("允许本机被控").
pub struct LocalHostRuntime {
    pub handle: HostHandle,
    pub device_name: String,
    pub use_tls: bool,
    pub file_root: PathBuf,
    pub started_at_ms: u64,
}

/// Global Tauri-managed application state shared across all IPC commands.
pub struct AppState {
    pub session_manager: Arc<SessionManager>,
    pub discovery: Option<DiscoveryScanner>,
    pub local_host: Arc<Mutex<Option<LocalHostRuntime>>>,
    pub saved_devices: Arc<Mutex<SavedDeviceStore>>,
    pub media_ws_port: u16,
    pub data_dir: PathBuf,
    _media_ws: MediaWsServer,
}

impl AppState {
    /// Initialize persistent identity/trust store, LAN discovery scanner, and local media WS bridge.
    pub async fn initialize() -> Result<Self> {
        let data_dir = resolve_data_dir();
        let identity_dir = data_dir.join("identity");
        let trusted_path = data_dir.join("trusted_peers.json");

        let host_name =
            std::env::var("COMPUTERNAME").unwrap_or_else(|_| "LAN-Remote-Desktop".to_string());
        let device_id = load_or_create_device_id(&data_dir);

        let identity = DeviceIdentity::load_or_generate(&identity_dir, &device_id)
            .or_else(|e| {
                warn!(error = %e, "falling back to ephemeral device identity");
                DeviceIdentity::generate(&device_id)
            })
            .context("failed to create desktop device identity")?;

        let trust_store = TrustedPeerStore::load(&trusted_path).unwrap_or_else(|e| {
            warn!(error = %e, "falling back to in-memory trusted peer store");
            TrustedPeerStore::in_memory()
        });

        let session_manager = Arc::new(SessionManager::new(
            identity,
            host_name.clone(),
            trust_store,
        ));

        let discovery = match DiscoveryScanner::start(
            DEFAULT_DISCOVERY_PORT,
            Some(device_id.clone()),
            DISCOVERY_PEER_TTL,
        ) {
            Ok(scanner) => {
                info!(
                    port = scanner.local_port(),
                    "LAN discovery scanner listening"
                );
                Some(scanner)
            }
            Err(e) => {
                warn!(
                    error = %e,
                    "failed to bind default discovery port; trying ephemeral fallback"
                );
                DiscoveryScanner::start(0, Some(device_id), DISCOVERY_PEER_TTL).ok()
            }
        };

        let media_ws = MediaWsServer::start(Arc::clone(&session_manager)).await?;
        let media_ws_port = media_ws.port();
        let saved_devices = Arc::new(Mutex::new(SavedDeviceStore::load(
            data_dir.join("saved_devices.json"),
        )));

        Ok(Self {
            session_manager,
            discovery,
            local_host: Arc::new(Mutex::new(None)),
            saved_devices,
            media_ws_port,
            data_dir,
            _media_ws: media_ws,
        })
    }

    /// Construct a fresh [`AdbClient`] on demand so newly installed/configured `adb` is picked up.
    pub fn adb_client(&self) -> Result<AdbClient, String> {
        AdbClient::new().map_err(|e| e.to_string())
    }
}

/// Resolve the local persistent state directory (`%LOCALAPPDATA%\lan-remote-control` on Windows).
pub fn resolve_data_dir() -> PathBuf {
    if let Ok(local_app_data) = std::env::var("LOCALAPPDATA")
        && !local_app_data.trim().is_empty()
    {
        return PathBuf::from(local_app_data).join("lan-remote-control");
    }
    if let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME"))
        && !home.trim().is_empty()
    {
        return PathBuf::from(home).join(".lan-remote-control");
    }
    std::env::temp_dir().join("lan-remote-control")
}

fn load_or_create_device_id(data_dir: &Path) -> String {
    let id_file = data_dir.join("device_id.txt");
    if let Ok(existing) = std::fs::read_to_string(&id_file) {
        let trimmed = existing.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    let rand_bytes = generate_random_32();
    let new_id = format!(
        "desk-{:02x}{:02x}{:02x}{:02x}",
        rand_bytes[0], rand_bytes[1], rand_bytes[2], rand_bytes[3]
    );
    if std::fs::create_dir_all(data_dir).is_ok() {
        let _ = std::fs::write(&id_file, &new_id);
    }
    new_id
}

/// Detect the primary local LAN IPv4 address using non-transmitting UDP route resolution.
pub fn detect_local_lan_ips() -> Vec<String> {
    let mut ips = Vec::new();
    for probe in ["192.168.1.1:80", "10.0.0.1:80", "8.8.8.8:80"] {
        if let Ok(sock) = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))
            && sock.connect(probe).is_ok()
            && let Ok(local_addr) = sock.local_addr()
        {
            let ip = local_addr.ip();
            if !ip.is_loopback() && !ip.is_unspecified() {
                let s = ip.to_string();
                if !ips.contains(&s) {
                    ips.push(s);
                }
            }
        }
    }
    if ips.is_empty() {
        ips.push(IpAddr::V4(Ipv4Addr::LOCALHOST).to_string());
    }
    ips
}

/// Auto-locate `apps/android-agent/build/android-agent.dex` relative to CWD, executable, or repo root.
pub fn find_android_agent_dex() -> Option<PathBuf> {
    let relative_candidates = [
        PathBuf::from("apps/android-agent/build/android-agent.dex"),
        PathBuf::from("../android-agent/build/android-agent.dex"),
        PathBuf::from("../../apps/android-agent/build/android-agent.dex"),
        PathBuf::from("../../../apps/android-agent/build/android-agent.dex"),
        PathBuf::from("android-agent.dex"),
    ];

    if let Ok(cwd) = std::env::current_dir() {
        for rel in &relative_candidates {
            let candidate = cwd.join(rel);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
        // Walk up ancestors to locate the repository root cleanly.
        let mut cursor = Some(cwd.as_path());
        while let Some(dir) = cursor {
            let candidate = dir.join("apps/android-agent/build/android-agent.dex");
            if candidate.is_file() {
                return Some(candidate);
            }
            cursor = dir.parent();
        }
    }

    if let Ok(exe) = std::env::current_exe()
        && let Some(exe_dir) = exe.parent()
    {
        for rel in &relative_candidates {
            let candidate = exe_dir.join(rel);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
        let mut cursor = Some(exe_dir);
        while let Some(dir) = cursor {
            let candidate = dir.join("apps/android-agent/build/android-agent.dex");
            if candidate.is_file() {
                return Some(candidate);
            }
            cursor = dir.parent();
        }
    }

    None
}

/// Auto-locate `apps/android/app/build/outputs/apk/debug/app-debug.apk` relative to CWD, exe, or repo root.
pub fn find_android_app_apk() -> Option<PathBuf> {
    let relative_candidates = [
        PathBuf::from("apps/android/app/build/outputs/apk/debug/app-debug.apk"),
        PathBuf::from("../android/app/build/outputs/apk/debug/app-debug.apk"),
        PathBuf::from("../../android/app/build/outputs/apk/debug/app-debug.apk"),
        PathBuf::from("../../../android/app/build/outputs/apk/debug/app-debug.apk"),
        PathBuf::from("app-debug.apk"),
    ];

    if let Ok(cwd) = std::env::current_dir() {
        for rel in &relative_candidates {
            let candidate = cwd.join(rel);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
        let mut cursor = Some(cwd.as_path());
        while let Some(dir) = cursor {
            let candidate = dir.join("apps/android/app/build/outputs/apk/debug/app-debug.apk");
            if candidate.is_file() {
                return Some(candidate);
            }
            cursor = dir.parent();
        }
    }

    if let Ok(exe) = std::env::current_exe()
        && let Some(exe_dir) = exe.parent()
    {
        for rel in &relative_candidates {
            let candidate = exe_dir.join(rel);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
        let mut cursor = Some(exe_dir);
        while let Some(dir) = cursor {
            let candidate = dir.join("apps/android/app/build/outputs/apk/debug/app-debug.apk");
            if candidate.is_file() {
                return Some(candidate);
            }
            cursor = dir.parent();
        }
    }

    None
}

/// Current wall-clock time in milliseconds since UNIX epoch.
pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detect_local_lan_ips_returns_at_least_one_valid_ip() {
        let ips = detect_local_lan_ips();
        assert!(!ips.is_empty());
        for ip in ips {
            assert!(ip.parse::<IpAddr>().is_ok(), "invalid IP returned: {ip}");
        }
    }

    #[test]
    fn resolve_data_dir_is_non_empty() {
        let dir = resolve_data_dir();
        assert!(!dir.as_os_str().is_empty());
    }

    #[test]
    fn saved_device_store_roundtrip_and_auto_connect() {
        let tmp = std::env::temp_dir().join(format!("rc_saved_test_{}.json", now_ms()));
        let mut store = SavedDeviceStore::load(&tmp);
        let dev = SavedDevice {
            id: "dev-1:29878".to_string(),
            name: "Studio Android".to_string(),
            host: "192.168.1.50".to_string(),
            port: 29878,
            pin: Some("123456".to_string()),
            use_tls: false,
            peer_device_id: Some("android-agent-123456".to_string()),
            expected_fingerprint: None,
            is_privileged_agent: true,
            adb_endpoint: Some("192.168.1.50:38749".to_string()),
            auto_connect: true,
            last_connected_ms: 100,
        };
        let list = store.upsert(dev).unwrap();
        assert_eq!(list.len(), 1);
        assert!(list[0].auto_connect);

        let reloaded = SavedDeviceStore::load(&tmp);
        assert_eq!(reloaded.list().len(), 1);
        assert_eq!(
            reloaded
                .find_by_peer_id("android-agent-123456")
                .and_then(|d| d.pin.as_deref()),
            Some("123456")
        );

        let updated = store.set_auto_connect("dev-1:29878", false).unwrap();
        assert!(!updated[0].auto_connect);
        let empty = store.remove("dev-1:29878").unwrap();
        assert!(empty.is_empty());
        let _ = std::fs::remove_file(&tmp);
    }
}
