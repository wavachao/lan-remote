#![cfg_attr(test, allow(clippy::unwrap_used, clippy::expect_used, clippy::panic))]

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use rc_proto::{DEFAULT_DISCOVERY_PORT, DiscoveryBeacon};
use serde::{Deserialize, Serialize};
use socket2::{Domain, Protocol, Socket, Type};
use thiserror::Error;
use tokio::net::UdpSocket;
use tokio::sync::{RwLock, watch};
use tracing::{debug, trace, warn};

#[derive(Debug, Error)]
pub enum DiscoveryError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    #[error("protocol error: {0}")]
    Proto(#[from] rc_proto::ProtoError),
}

/// A discovered peer on the LAN.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscoveredDevice {
    pub beacon: DiscoveryBeacon,
    pub ip: IpAddr,
    pub last_seen_ms: u64,
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn bind_reusable_udp(port: u16) -> Result<UdpSocket, DiscoveryError> {
    let sock = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    sock.set_reuse_address(true)?;
    sock.set_broadcast(true)?;
    sock.set_nonblocking(true)?;
    let addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), port);
    sock.bind(&addr.into())?;
    let std_sock: std::net::UdpSocket = sock.into();
    Ok(UdpSocket::from_std(std_sock)?)
}

/// Broadcasts this device's [`DiscoveryBeacon`] periodically over LAN UDP.
pub struct DiscoveryAdvertiser {
    stop_tx: watch::Sender<bool>,
    task: tokio::task::JoinHandle<()>,
}

impl DiscoveryAdvertiser {
    pub fn start(
        beacon: DiscoveryBeacon,
        target: SocketAddr,
        interval: Duration,
    ) -> Result<Self, DiscoveryError> {
        let payload = beacon.encode()?;
        let sock = bind_reusable_udp(0)?;
        let (stop_tx, mut stop_rx) = watch::channel(false);

        let task = tokio::spawn(async move {
            let mut ticker = tokio::time::interval(interval);
            loop {
                tokio::select! {
                    _ = ticker.tick() => {
                        if let Err(e) = sock.send_to(&payload, target).await {
                            trace!(error = %e, %target, "discovery broadcast send failed");
                        }
                    }
                    res = stop_rx.changed() => {
                        if res.is_err() || *stop_rx.borrow() {
                            break;
                        }
                    }
                }
            }
        });

        Ok(Self { stop_tx, task })
    }

    pub fn start_default(beacon: DiscoveryBeacon) -> Result<Self, DiscoveryError> {
        let target = SocketAddr::new(IpAddr::V4(Ipv4Addr::BROADCAST), DEFAULT_DISCOVERY_PORT);
        Self::start(beacon, target, Duration::from_secs(2))
    }

    pub async fn stop(self) {
        let _ = self.stop_tx.send(true);
        let _ = self.task.await;
    }
}

/// Listens for LAN UDP discovery beacons and maintains a live peer table.
pub struct DiscoveryScanner {
    peers: Arc<RwLock<HashMap<String, DiscoveredDevice>>>,
    stop_tx: watch::Sender<bool>,
    task: tokio::task::JoinHandle<()>,
    local_port: u16,
}

impl DiscoveryScanner {
    pub fn start(
        listen_port: u16,
        local_device_id: Option<String>,
        ttl: Duration,
    ) -> Result<Self, DiscoveryError> {
        let sock = bind_reusable_udp(listen_port)?;
        let local_port = sock.local_addr()?.port();
        let peers: Arc<RwLock<HashMap<String, DiscoveredDevice>>> =
            Arc::new(RwLock::new(HashMap::new()));
        let peers_bg = Arc::clone(&peers);
        let (stop_tx, mut stop_rx) = watch::channel(false);

        let task = tokio::spawn(async move {
            let mut buf = vec![0u8; 4096];
            let mut prune = tokio::time::interval(Duration::from_secs(2));
            let ttl_ms = ttl.as_millis() as u64;

            loop {
                tokio::select! {
                    recv = sock.recv_from(&mut buf) => {
                        match recv {
                            Ok((n, src)) => {
                                match DiscoveryBeacon::decode(&buf[..n]) {
                                    Ok(beacon) => {
                                        if local_device_id.as_deref() == Some(beacon.device_id.as_str()) {
                                            continue;
                                        }
                                        debug!(device_id = %beacon.device_id, ip = %src.ip(), "discovered LAN peer");
                                        let mut map = peers_bg.write().await;
                                        map.insert(
                                            beacon.device_id.clone(),
                                            DiscoveredDevice {
                                                beacon,
                                                ip: src.ip(),
                                                last_seen_ms: now_ms(),
                                            },
                                        );
                                    }
                                    Err(e) => {
                                        trace!(error = %e, %src, "ignoring non-beacon UDP packet");
                                    }
                                }
                            }
                            Err(e) => {
                                warn!(error = %e, "discovery UDP recv error");
                                tokio::time::sleep(Duration::from_millis(200)).await;
                            }
                        }
                    }
                    _ = prune.tick() => {
                        let cutoff = now_ms().saturating_sub(ttl_ms);
                        let mut map = peers_bg.write().await;
                        map.retain(|_, v| v.last_seen_ms >= cutoff);
                    }
                    res = stop_rx.changed() => {
                        if res.is_err() || *stop_rx.borrow() {
                            break;
                        }
                    }
                }
            }
        });

        Ok(Self {
            peers,
            stop_tx,
            task,
            local_port,
        })
    }

    pub fn local_port(&self) -> u16 {
        self.local_port
    }

    pub async fn devices(&self) -> Vec<DiscoveredDevice> {
        self.peers.read().await.values().cloned().collect()
    }

    pub async fn stop(self) {
        let _ = self.stop_tx.send(true);
        let _ = self.task.await;
    }
}

#[cfg(test)]
mod tests {
    use rc_proto::{DEFAULT_TCP_PORT, capabilities, role_flags};

    use super::*;

    #[tokio::test]
    async fn advertiser_and_scanner_loopback() {
        let scanner =
            DiscoveryScanner::start(0, Some("self-id".to_string()), Duration::from_secs(10))
                .unwrap();
        let port = scanner.local_port();

        let beacon = DiscoveryBeacon {
            device_id: "android-peer-1".to_string(),
            device_name: "Pixel Emulator".to_string(),
            platform: "android".to_string(),
            role_flags: role_flags::HOST | role_flags::CONTROLLER,
            tcp_port: DEFAULT_TCP_PORT,
            capabilities: capabilities::ALL_ANDROID_APP_HOST,
            cert_fingerprint: "11:22:33".to_string(),
        };

        let adv = DiscoveryAdvertiser::start(
            beacon.clone(),
            SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), port),
            Duration::from_millis(100),
        )
        .unwrap();

        let mut found = false;
        for _ in 0..20 {
            let list = scanner.devices().await;
            if list.iter().any(|d| d.beacon == beacon) {
                found = true;
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
        assert!(found, "scanner should discover advertised loopback peer");

        adv.stop().await;
        scanner.stop().await;
    }
}
