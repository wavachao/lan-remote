use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use rc_adb::{AdbClient, DEFAULT_AGENT_REMOTE_PORT, find_free_local_port};
use rc_proto::{
    HelloMsg, KeyEventMsg, Message, PROTOCOL_VERSION, Platform, StreamConfigMsg, SystemActionType,
    TouchEventMsg, capabilities, role_flags,
};
use rc_security::{DeviceIdentity, TrustedPeerStore, generate_random_32};
use rc_transport::{
    ClientAuth, TransportError, client_handshake, connect_plain, connect_tls, split_framed,
};
use tokio::sync::RwLock;
use tokio::task::JoinSet;
use tracing::{debug, info};

use crate::error::ClientError;
use crate::session::RemoteSession;
use crate::types::{ConnectionKind, SessionSummary};

const ADB_CONNECT_ATTEMPTS: usize = 25;
const ADB_CONNECT_BACKOFF: Duration = Duration::from_millis(200);

/// Multi-device Controller engine managing concurrent [`RemoteSession`]s, TOFU trust store,
/// ADB agent lifecycle, and parallel Group Control fan-out.
pub struct SessionManager {
    identity: DeviceIdentity,
    device_name: String,
    trust_store: Arc<RwLock<TrustedPeerStore>>,
    sessions: Arc<RwLock<HashMap<String, Arc<RemoteSession>>>>,
    next_session_seq: AtomicU64,
}

impl SessionManager {
    /// Construct a [`SessionManager`] with a persistent or in-memory [`TrustedPeerStore`].
    pub fn new(
        identity: DeviceIdentity,
        device_name: impl Into<String>,
        trust_store: TrustedPeerStore,
    ) -> Self {
        Self {
            identity,
            device_name: device_name.into(),
            trust_store: Arc::new(RwLock::new(trust_store)),
            sessions: Arc::new(RwLock::new(HashMap::new())),
            next_session_seq: AtomicU64::new(1),
        }
    }

    /// Construct an ephemeral [`SessionManager`] with a freshly generated identity and in-memory trust store.
    pub fn ephemeral(
        device_id: impl Into<String>,
        device_name: impl Into<String>,
    ) -> Result<Self, ClientError> {
        let identity = DeviceIdentity::generate(device_id)?;
        Ok(Self::new(
            identity,
            device_name,
            TrustedPeerStore::in_memory(),
        ))
    }

    pub fn identity(&self) -> &DeviceIdentity {
        &self.identity
    }

    pub fn trust_store(&self) -> Arc<RwLock<TrustedPeerStore>> {
        Arc::clone(&self.trust_store)
    }

    fn local_hello(&self) -> HelloMsg {
        let platform = if cfg!(windows) {
            Platform::Windows
        } else if cfg!(target_os = "macos") {
            Platform::MacOs
        } else if cfg!(target_os = "linux") {
            Platform::Linux
        } else {
            Platform::Unknown
        };
        HelloMsg {
            protocol_version: PROTOCOL_VERSION,
            device_id: self.identity.device_id.clone(),
            device_name: self.device_name.clone(),
            platform,
            role_flags: role_flags::CONTROLLER,
            capabilities: capabilities::ALL_WINDOWS_HOST,
            screen_width: 0,
            screen_height: 0,
            rotation: 0,
            cert_fingerprint: self.identity.fingerprint.clone(),
        }
    }

    fn allocate_session_id(&self, peer_device_id: &str) -> String {
        let n = self.next_session_seq.fetch_add(1, Ordering::Relaxed);
        format!("{peer_device_id}-{n}")
    }

    /// Connect to a remote Host over TLS 1.3 with handshake and TOFU SHA-256 fingerprint pinning.
    pub async fn connect_lan(
        &self,
        addr: SocketAddr,
        pin_or_token: ClientAuth,
        expected_fp: Option<String>,
        stream_cfg: StreamConfigMsg,
    ) -> Result<SessionSummary, ClientError> {
        let (tls_stream, peer_fp) = connect_tls(addr, expected_fp).await?;
        let (sender, mut reader, writer_task) = split_framed(tls_stream);

        let outcome =
            match client_handshake(&sender, &mut reader, self.local_hello(), pin_or_token).await {
                Ok(out) => out,
                Err(e) => {
                    writer_task.abort();
                    return Err(ClientError::Transport(e));
                }
            };

        if let Some(ref fp) = peer_fp {
            if let Err(e) = self
                .trust_store
                .read()
                .await
                .verify_fingerprint(&outcome.peer_hello.device_id, fp)
            {
                writer_task.abort();
                return Err(ClientError::Security(e));
            }
            if let Err(e) = self.trust_store.write().await.trust_peer(
                &outcome.peer_hello.device_id,
                &outcome.peer_hello.device_name,
                fp,
                &outcome.auth_result.session_token,
            ) {
                writer_task.abort();
                return Err(ClientError::Security(e));
            }
        }

        if let Err(e) = sender.send(Message::StreamConfig(stream_cfg.clone())).await {
            writer_task.abort();
            return Err(ClientError::Transport(e));
        }

        let summary = SessionSummary {
            session_id: self.allocate_session_id(&outcome.peer_hello.device_id),
            protocol_session_id: outcome.auth_result.session_id,
            peer_device_id: outcome.peer_hello.device_id,
            peer_name: outcome.peer_hello.device_name,
            platform: outcome.peer_hello.platform,
            capabilities: outcome.auth_result.granted_capabilities,
            screen_width: outcome.peer_hello.screen_width,
            screen_height: outcome.peer_hello.screen_height,
            rotation: outcome.peer_hello.rotation,
            remote_addr: addr.to_string(),
            connection_kind: ConnectionKind::LanTls,
            peer_fingerprint: peer_fp,
        };

        let session = RemoteSession::spawn(
            summary.clone(),
            self.identity.device_id.clone(),
            sender,
            reader,
            writer_task,
            stream_cfg,
            None,
        );

        self.sessions
            .write()
            .await
            .insert(summary.session_id.clone(), session);
        info!(session_id = %summary.session_id, %addr, "connected LAN TLS session");
        Ok(summary)
    }

    /// Launch `android-agent` over ADB, connect via local forwarded TCP, authenticate with
    /// `ClientAuth::AdbToken`, and send initial `StreamConfig`.
    pub async fn connect_adb(
        &self,
        serial: &str,
        dex_path: &Path,
        stream_cfg: StreamConfigMsg,
    ) -> Result<SessionSummary, ClientError> {
        let adb = AdbClient::new()?;
        let local_port = find_free_local_port()?;
        let remote_port = DEFAULT_AGENT_REMOTE_PORT;
        let token = hex::encode(generate_random_32());

        let mut handle = adb
            .launch_android_agent(serial, dex_path, local_port, remote_port, &token)
            .await?;
        let local_addr = handle.local_addr();

        let mut last_err: Option<TransportError> = None;
        let mut connected_parts = None;

        for attempt in 1..=ADB_CONNECT_ATTEMPTS {
            if !handle.is_running() {
                let _ = handle.stop().await;
                return Err(ClientError::RemoteError(
                    "android-agent exited before accepting connection".to_string(),
                ));
            }
            match connect_plain(local_addr).await {
                Ok(tcp) => {
                    let (sender, mut reader, writer_task) = split_framed(tcp);
                    match client_handshake(
                        &sender,
                        &mut reader,
                        self.local_hello(),
                        ClientAuth::AdbToken(token.clone()),
                    )
                    .await
                    {
                        Ok(outcome) => {
                            connected_parts = Some((sender, reader, writer_task, outcome));
                            break;
                        }
                        Err(e @ TransportError::AuthRejected(_)) => {
                            writer_task.abort();
                            let _ = handle.stop().await;
                            return Err(ClientError::Transport(e));
                        }
                        Err(e) => {
                            writer_task.abort();
                            debug!(
                                serial = %serial,
                                attempt,
                                error = %e,
                                "waiting for android-agent handshake"
                            );
                            last_err = Some(e);
                        }
                    }
                }
                Err(e) => {
                    debug!(serial = %serial, attempt, error = %e, "waiting for android-agent socket");
                    last_err = Some(e);
                }
            }
            tokio::time::sleep(ADB_CONNECT_BACKOFF).await;
        }

        let Some((sender, reader, writer_task, outcome)) = connected_parts else {
            let _ = handle.stop().await;
            return Err(match last_err {
                Some(e) => ClientError::Transport(e),
                None => ClientError::Timeout("timed out connecting to android-agent".to_string()),
            });
        };

        if let Err(e) = sender.send(Message::StreamConfig(stream_cfg.clone())).await {
            writer_task.abort();
            let _ = handle.stop().await;
            return Err(ClientError::Transport(e));
        }

        let summary = SessionSummary {
            session_id: self.allocate_session_id(&outcome.peer_hello.device_id),
            protocol_session_id: outcome.auth_result.session_id,
            peer_device_id: outcome.peer_hello.device_id,
            peer_name: outcome.peer_hello.device_name,
            platform: outcome.peer_hello.platform,
            capabilities: outcome.auth_result.granted_capabilities,
            screen_width: outcome.peer_hello.screen_width,
            screen_height: outcome.peer_hello.screen_height,
            rotation: outcome.peer_hello.rotation,
            remote_addr: format!("adb://{serial} ({local_addr})"),
            connection_kind: ConnectionKind::Adb,
            peer_fingerprint: None,
        };

        let session = RemoteSession::spawn(
            summary.clone(),
            self.identity.device_id.clone(),
            sender,
            reader,
            writer_task,
            stream_cfg,
            Some(handle),
        );

        self.sessions
            .write()
            .await
            .insert(summary.session_id.clone(), session);
        info!(session_id = %summary.session_id, serial = %serial, "connected ADB agent session");
        Ok(summary)
    }

    /// Connect over plain TCP directly (useful for loopback / emulator forwarded tests).
    pub async fn connect_plain_direct(
        &self,
        addr: SocketAddr,
        auth: ClientAuth,
        stream_cfg: StreamConfigMsg,
    ) -> Result<SessionSummary, ClientError> {
        let tcp = connect_plain(addr).await?;
        let (sender, mut reader, writer_task) = split_framed(tcp);

        let outcome = match client_handshake(&sender, &mut reader, self.local_hello(), auth).await {
            Ok(out) => out,
            Err(e) => {
                writer_task.abort();
                return Err(ClientError::Transport(e));
            }
        };

        if let Err(e) = sender.send(Message::StreamConfig(stream_cfg.clone())).await {
            writer_task.abort();
            return Err(ClientError::Transport(e));
        }

        let summary = SessionSummary {
            session_id: self.allocate_session_id(&outcome.peer_hello.device_id),
            protocol_session_id: outcome.auth_result.session_id,
            peer_device_id: outcome.peer_hello.device_id,
            peer_name: outcome.peer_hello.device_name,
            platform: outcome.peer_hello.platform,
            capabilities: outcome.auth_result.granted_capabilities,
            screen_width: outcome.peer_hello.screen_width,
            screen_height: outcome.peer_hello.screen_height,
            rotation: outcome.peer_hello.rotation,
            remote_addr: addr.to_string(),
            connection_kind: ConnectionKind::PlainDirect,
            peer_fingerprint: None,
        };

        let session = RemoteSession::spawn(
            summary.clone(),
            self.identity.device_id.clone(),
            sender,
            reader,
            writer_task,
            stream_cfg,
            None,
        );

        self.sessions
            .write()
            .await
            .insert(summary.session_id.clone(), session);
        info!(session_id = %summary.session_id, %addr, "connected plain direct session");
        Ok(summary)
    }

    /// Disconnect and remove a session by `session_id`.
    pub async fn disconnect(&self, session_id: &str) -> Result<(), ClientError> {
        let session = self
            .sessions
            .write()
            .await
            .remove(session_id)
            .ok_or_else(|| ClientError::SessionNotFound(session_id.to_string()))?;
        session.disconnect().await
    }

    /// Disconnect all active sessions.
    pub async fn disconnect_all(&self) {
        let drained: Vec<Arc<RemoteSession>> = {
            let mut guard = self.sessions.write().await;
            guard.drain().map(|(_, s)| s).collect()
        };
        for session in drained {
            let _ = session.disconnect().await;
        }
    }

    /// Return summaries of all currently registered sessions.
    pub async fn list_sessions(&self) -> Vec<SessionSummary> {
        self.sessions
            .read()
            .await
            .values()
            .map(|s| s.summary().clone())
            .collect()
    }

    /// Look up an active session by `session_id`.
    pub async fn get_session(&self, session_id: &str) -> Option<Arc<RemoteSession>> {
        self.sessions.read().await.get(session_id).cloned()
    }

    /// Concurrently fan out a [`TouchEventMsg`] to multiple sessions (Group Control).
    pub async fn broadcast_touch(
        &self,
        session_ids: &[String],
        event: TouchEventMsg,
    ) -> Vec<(String, Result<(), ClientError>)> {
        self.broadcast(session_ids, move |session| {
            let ev = event.clone();
            async move { session.send_touch(ev).await }
        })
        .await
    }

    /// Concurrently fan out a [`KeyEventMsg`] to multiple sessions (Group Control).
    pub async fn broadcast_key(
        &self,
        session_ids: &[String],
        event: KeyEventMsg,
    ) -> Vec<(String, Result<(), ClientError>)> {
        self.broadcast(session_ids, move |session| {
            let ev = event.clone();
            async move { session.send_key(ev).await }
        })
        .await
    }

    /// Concurrently fan out a `TextInput` message to multiple sessions (Group Control).
    pub async fn broadcast_text(
        &self,
        session_ids: &[String],
        text: String,
    ) -> Vec<(String, Result<(), ClientError>)> {
        self.broadcast(session_ids, move |session| {
            let t = text.clone();
            async move { session.send_text(t).await }
        })
        .await
    }

    /// Concurrently fan out a [`SystemActionType`] to multiple sessions (Group Control).
    pub async fn broadcast_system_action(
        &self,
        session_ids: &[String],
        action: SystemActionType,
    ) -> Vec<(String, Result<(), ClientError>)> {
        self.broadcast(session_ids, move |session| async move {
            session.send_system_action(action).await
        })
        .await
    }

    async fn broadcast<F, Fut>(
        &self,
        session_ids: &[String],
        op: F,
    ) -> Vec<(String, Result<(), ClientError>)>
    where
        F: Fn(Arc<RemoteSession>) -> Fut + Send + Sync + 'static,
        Fut: std::future::Future<Output = Result<(), ClientError>> + Send + 'static,
    {
        let resolved: Vec<(String, Option<Arc<RemoteSession>>)> = {
            let map = self.sessions.read().await;
            session_ids
                .iter()
                .map(|id| (id.clone(), map.get(id).cloned()))
                .collect()
        };

        let mut results = Vec::with_capacity(resolved.len());
        let mut join_set = JoinSet::new();
        let op = Arc::new(op);

        for (id, maybe_session) in resolved {
            match maybe_session {
                Some(session) => {
                    let op_clone = Arc::clone(&op);
                    join_set.spawn(async move { (id, op_clone(session).await) });
                }
                None => {
                    results.push((id.clone(), Err(ClientError::SessionNotFound(id))));
                }
            }
        }

        while let Some(joined) = join_set.join_next().await {
            match joined {
                Ok(pair) => results.push(pair),
                Err(e) => results.push((
                    "<join-error>".to_string(),
                    Err(ClientError::RemoteError(e.to_string())),
                )),
            }
        }

        results
    }
}
