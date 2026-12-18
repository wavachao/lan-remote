use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::{Deserialize, Serialize};

use crate::error::SecurityError;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TrustedPeer {
    pub device_id: String,
    pub device_name: String,
    pub fingerprint: String,
    pub session_token_hex: String,
    pub last_seen_ms: u64,
}

impl TrustedPeer {
    pub fn session_token(&self) -> Option<[u8; 32]> {
        let bytes = hex::decode(&self.session_token_hex).ok()?;
        if bytes.len() != 32 {
            return None;
        }
        let mut out = [0u8; 32];
        out.copy_from_slice(&bytes);
        Some(out)
    }
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct StoreFile {
    peers: HashMap<String, TrustedPeer>,
}

/// Persistent TOFU (Trust-On-First-Use) peer store.
#[derive(Debug)]
pub struct TrustedPeerStore {
    path: Option<PathBuf>,
    peers: HashMap<String, TrustedPeer>,
}

impl TrustedPeerStore {
    pub fn in_memory() -> Self {
        Self {
            path: None,
            peers: HashMap::new(),
        }
    }

    pub fn load(path: impl AsRef<Path>) -> Result<Self, SecurityError> {
        let path = path.as_ref().to_path_buf();
        if !path.exists() {
            return Ok(Self {
                path: Some(path),
                peers: HashMap::new(),
            });
        }
        let content = std::fs::read_to_string(&path)?;
        let file: StoreFile = serde_json::from_str(&content)?;
        Ok(Self {
            path: Some(path),
            peers: file.peers,
        })
    }

    pub fn save(&self) -> Result<(), SecurityError> {
        let Some(path) = &self.path else {
            return Ok(());
        };
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let file = StoreFile {
            peers: self.peers.clone(),
        };
        let json = serde_json::to_string_pretty(&file)?;
        std::fs::write(path, json)?;
        Ok(())
    }

    /// Check if `device_id` is pinned; if pinned, ensure `fingerprint` matches.
    pub fn verify_fingerprint(
        &self,
        device_id: &str,
        fingerprint: &str,
    ) -> Result<(), SecurityError> {
        if let Some(existing) = self.peers.get(device_id)
            && existing.fingerprint != fingerprint
        {
            return Err(SecurityError::FingerprintMismatch {
                peer_id: device_id.to_string(),
                expected: existing.fingerprint.clone(),
                actual: fingerprint.to_string(),
            });
        }
        Ok(())
    }

    /// Pin or update a trusted peer after successful authentication.
    pub fn trust_peer(
        &mut self,
        device_id: impl Into<String>,
        device_name: impl Into<String>,
        fingerprint: impl Into<String>,
        session_token: &[u8; 32],
    ) -> Result<(), SecurityError> {
        let device_id = device_id.into();
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        self.peers.insert(
            device_id.clone(),
            TrustedPeer {
                device_id,
                device_name: device_name.into(),
                fingerprint: fingerprint.into(),
                session_token_hex: hex::encode(session_token),
                last_seen_ms: now,
            },
        );
        self.save()
    }

    pub fn get(&self, device_id: &str) -> Option<&TrustedPeer> {
        self.peers.get(device_id)
    }

    pub fn revoke(&mut self, device_id: &str) -> Result<bool, SecurityError> {
        let removed = self.peers.remove(device_id).is_some();
        if removed {
            self.save()?;
        }
        Ok(removed)
    }

    pub fn list(&self) -> Vec<TrustedPeer> {
        self.peers.values().cloned().collect()
    }
}
