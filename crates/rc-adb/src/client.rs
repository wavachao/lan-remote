use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncBufReadExt, BufReader};
use tokio::process::{Child, Command};
use tokio::task::JoinHandle;
use tracing::{debug, info, trace, warn};

use crate::device::{AdbDevice, parse_adb_devices_output};
use crate::error::AdbError;

/// Remote path on Android where `android-agent.dex` is pushed.
pub const REMOTE_AGENT_DEX_PATH: &str = "/data/local/tmp/android-agent.dex";

/// Remote PID file for the persistent background `android-agent` daemon.
pub const REMOTE_AGENT_PID_PATH: &str = "/data/local/tmp/lanremote-agent.pid";

/// Remote log file for the persistent background `android-agent` daemon.
pub const REMOTE_AGENT_LOG_PATH: &str = "/data/local/tmp/lanremote-agent.log";

/// Default TCP port used by ephemeral ADB-forwarded `android-agent` sessions.
pub const DEFAULT_AGENT_REMOTE_PORT: u16 = rc_proto::DEFAULT_TCP_PORT;

/// Default TCP port used by persistent LAN `android-agent` (distinct from Android App's 29877).
pub const PERSISTENT_AGENT_PORT: u16 = 29878;

/// Package name of the standalone Android Host/Controller app.
pub const ANDROID_APP_PACKAGE: &str = "com.lanremote.app";

/// Component name of the AccessibilityService inside the standalone Android app.
pub const ANDROID_APP_ACCESSIBILITY_SERVICE: &str =
    "com.lanremote.app/com.lanremote.app.host.RemoteAccessibilityService";

/// Result returned after deploying a persistent LAN-discoverable `android-agent` daemon.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PersistentAgentDeployResult {
    pub device_id: String,
    pub device_name: String,
    pub device_ip: String,
    pub port: u16,
    pub pid: Option<u32>,
}

/// Result returned after installing and silently granting permissions to the standalone Android App.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AppProvisionResult {
    pub device_ip: String,
    pub port: u16,
    pub installed_apk: bool,
    pub accessibility_enabled: bool,
    pub project_media_allowed: bool,
    pub battery_whitelisted: bool,
    pub warnings: Vec<String>,
}

/// Auto-locate the `adb` executable via `ADB_PATH`, `ANDROID_HOME` / `ANDROID_SDK_ROOT`,
/// `PATH`, and standard OS Android SDK install directories.
pub fn find_adb() -> Option<PathBuf> {
    let exe_name = if cfg!(windows) { "adb.exe" } else { "adb" };

    if let Ok(explicit) = std::env::var("ADB_PATH") {
        let path = PathBuf::from(explicit);
        if path.is_file() {
            return Some(path);
        }
    }

    for env_key in ["ANDROID_HOME", "ANDROID_SDK_ROOT"] {
        if let Ok(sdk_dir) = std::env::var(env_key) {
            let sdk = PathBuf::from(sdk_dir);
            for rel in [
                Path::new("platform-tools").join(exe_name),
                Path::new("platform-tools")
                    .join("platform-tools")
                    .join(exe_name),
            ] {
                let candidate = sdk.join(rel);
                if candidate.is_file() {
                    return Some(candidate);
                }
            }
        }
    }

    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let candidate = dir.join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }

    if cfg!(windows)
        && let Ok(local_app_data) = std::env::var("LOCALAPPDATA")
    {
        let candidate = PathBuf::from(local_app_data)
            .join("Android")
            .join("Sdk")
            .join("platform-tools")
            .join(exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }

    None
}

/// Allocate an ephemeral free localhost TCP port for ADB port forwarding.
pub fn find_free_local_port() -> Result<u16, AdbError> {
    let listener = TcpListener::bind(SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0))?;
    Ok(listener.local_addr()?.port())
}

/// Validate an ADB launch token to prevent shell metacharacter injection.
pub(crate) fn validate_token(token: &str) -> Result<(), AdbError> {
    if token.is_empty()
        || !token
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
    {
        return Err(AdbError::InvalidArgument(
            "ADB token must be non-empty ASCII alphanumeric, '-', or '_'".to_string(),
        ));
    }
    Ok(())
}

/// Parse the first non-loopback IPv4 address from Android `ip route` or `ip addr` output.
pub(crate) fn parse_ipv4_from_ip_output(output: &str) -> Option<String> {
    let tokens: Vec<&str> = output.split_whitespace().collect();
    for (idx, token) in tokens.iter().enumerate() {
        if *token == "src"
            && let Some(candidate) = tokens.get(idx + 1)
            && let Ok(ip) = candidate.parse::<Ipv4Addr>()
            && !ip.is_loopback()
            && !ip.is_unspecified()
        {
            return Some(ip.to_string());
        }
        if *token == "inet"
            && let Some(cidr) = tokens.get(idx + 1)
            && let Some(ip_str) = cidr.split('/').next()
            && let Ok(ip) = ip_str.parse::<Ipv4Addr>()
            && !ip.is_loopback()
            && !ip.is_unspecified()
        {
            return Some(ip.to_string());
        }
    }
    None
}

/// Parse an IPv4 host from a wireless ADB serial like `192.168.1.50:38749`.
pub(crate) fn parse_ipv4_from_serial(serial: &str) -> Option<String> {
    let (host, _port) = serial.rsplit_once(':')?;
    let ip = host.parse::<Ipv4Addr>().ok()?;
    if ip.is_loopback() || ip.is_unspecified() {
        return None;
    }
    Some(ip.to_string())
}

/// Append `service` to the colon-delimited `enabled_accessibility_services` setting without duplicating it.
pub(crate) fn merge_accessibility_services(existing: &str, service: &str) -> String {
    let mut items: Vec<&str> = existing
        .trim()
        .split(':')
        .map(str::trim)
        .filter(|s| !s.is_empty() && *s != "null")
        .collect();
    if !items.contains(&service) {
        items.push(service);
    }
    items.join(":")
}

/// Extract `deviceId=<id>` from the `LANREMOTE_AGENT_READY` readiness marker line.
pub(crate) fn parse_ready_device_id(log_output: &str) -> Option<String> {
    for line in log_output.lines() {
        if line.contains("LANREMOTE_AGENT_READY") {
            for token in line.split_whitespace() {
                if let Some(id) = token.strip_prefix("deviceId=")
                    && !id.trim().is_empty()
                {
                    return Some(id.trim().to_string());
                }
            }
        }
    }
    None
}

/// Async ADB wrapper backed by `tokio::process::Command`.
#[derive(Debug, Clone)]
pub struct AdbClient {
    adb_path: PathBuf,
}

impl AdbClient {
    /// Locate `adb` automatically and construct an [`AdbClient`].
    pub fn new() -> Result<Self, AdbError> {
        let adb_path = find_adb().ok_or(AdbError::NotFound)?;
        debug!(adb = %adb_path.display(), "located adb executable");
        Ok(Self { adb_path })
    }

    /// Construct an [`AdbClient`] using an explicit path to `adb`.
    pub fn with_path(adb_path: impl Into<PathBuf>) -> Self {
        Self {
            adb_path: adb_path.into(),
        }
    }

    pub fn adb_path(&self) -> &Path {
        &self.adb_path
    }

    async fn run(&self, args: &[&str]) -> Result<String, AdbError> {
        debug!(args = ?args, "executing adb command");
        let mut cmd = Command::new(&self.adb_path);
        cmd.args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(windows)]
        cmd.creation_flags(0x0800_0000);
        let output = cmd.output().await?;

        let stdout = String::from_utf8_lossy(&output.stdout).into_owned();
        let stderr = String::from_utf8_lossy(&output.stderr).into_owned();
        if !output.status.success() {
            let err_msg = if stderr.trim().is_empty() {
                stdout.trim().to_string()
            } else {
                stderr.trim().to_string()
            };
            return Err(AdbError::CommandFailed {
                command: args.join(" "),
                code: output.status.code(),
                stderr: err_msg,
            });
        }
        Ok(stdout)
    }

    /// List all attached USB, emulator, and wireless ADB devices (`adb devices -l`).
    pub async fn list_devices(&self) -> Result<Vec<AdbDevice>, AdbError> {
        let stdout = self.run(&["devices", "-l"]).await?;
        Ok(parse_adb_devices_output(&stdout))
    }

    /// Connect to a wireless ADB endpoint (e.g. `192.168.1.50:5555`).
    pub async fn connect_wireless(&self, host_port: &str) -> Result<String, AdbError> {
        if host_port.trim().is_empty() {
            return Err(AdbError::InvalidArgument(
                "host_port cannot be empty".to_string(),
            ));
        }
        let stdout = self.run(&["connect", host_port]).await?;
        let lower = stdout.to_ascii_lowercase();
        if lower.contains("failed") || lower.contains("cannot") || lower.contains("unable") {
            return Err(AdbError::CommandFailed {
                command: format!("connect {host_port}"),
                code: Some(1),
                stderr: stdout.trim().to_string(),
            });
        }
        Ok(stdout.trim().to_string())
    }

    /// Disconnect from a wireless ADB endpoint.
    pub async fn disconnect_wireless(&self, host_port: &str) -> Result<String, AdbError> {
        if host_port.trim().is_empty() {
            return Err(AdbError::InvalidArgument(
                "host_port cannot be empty".to_string(),
            ));
        }
        let stdout = self.run(&["disconnect", host_port]).await?;
        Ok(stdout.trim().to_string())
    }

    /// Forward `tcp:<local_port>` on the host to `tcp:<remote_port>` on the Android device.
    pub async fn forward_tcp(
        &self,
        serial: &str,
        local_port: u16,
        remote_port: u16,
    ) -> Result<(), AdbError> {
        let local = format!("tcp:{local_port}");
        let remote = format!("tcp:{remote_port}");
        self.run(&["-s", serial, "forward", &local, &remote])
            .await?;
        Ok(())
    }

    /// Remove a previously created `tcp:<local_port>` ADB forward.
    pub async fn remove_forward(&self, serial: &str, local_port: u16) -> Result<(), AdbError> {
        let local = format!("tcp:{local_port}");
        self.run(&["-s", serial, "forward", "--remove", &local])
            .await?;
        Ok(())
    }

    /// Push a local file to a remote path on the device (`adb -s <serial> push`).
    pub async fn push_file(
        &self,
        serial: &str,
        local: &Path,
        remote: &str,
    ) -> Result<(), AdbError> {
        if !local.is_file() {
            return Err(AdbError::InvalidArgument(format!(
                "local file does not exist: {}",
                local.display()
            )));
        }
        let local_str = local.to_str().ok_or_else(|| {
            AdbError::InvalidArgument("local path is not valid UTF-8".to_string())
        })?;
        self.run(&["-s", serial, "push", local_str, remote]).await?;
        Ok(())
    }

    /// Install an APK with replace and grant-runtime-permissions flags (`adb -s <serial> install -r -g`).
    pub async fn install_apk(&self, serial: &str, apk_path: &Path) -> Result<String, AdbError> {
        if !apk_path.is_file() {
            return Err(AdbError::InvalidArgument(format!(
                "APK file does not exist: {}",
                apk_path.display()
            )));
        }
        let apk_str = apk_path
            .to_str()
            .ok_or_else(|| AdbError::InvalidArgument("APK path is not valid UTF-8".to_string()))?;
        let stdout = self
            .run(&["-s", serial, "install", "-r", "-g", apk_str])
            .await?;
        if stdout.contains("Failure") {
            return Err(AdbError::CommandFailed {
                command: format!("-s {serial} install -r -g"),
                code: Some(1),
                stderr: stdout.trim().to_string(),
            });
        }
        Ok(stdout.trim().to_string())
    }

    /// Run an arbitrary shell command on the target Android device.
    pub async fn shell(&self, serial: &str, command: &str) -> Result<String, AdbError> {
        self.run(&["-s", serial, "shell", command]).await
    }

    /// Detect the Android device's active LAN IPv4 address (preferring `wlan0` / default route).
    pub async fn get_device_lan_ip(&self, serial: &str) -> Result<Option<String>, AdbError> {
        if let Ok(out) = self.shell(serial, "ip -4 route get 1.1.1.1").await
            && let Some(ip) = parse_ipv4_from_ip_output(&out)
        {
            return Ok(Some(ip));
        }
        if let Ok(out) = self.shell(serial, "ip -4 addr show wlan0").await
            && let Some(ip) = parse_ipv4_from_ip_output(&out)
        {
            return Ok(Some(ip));
        }
        Ok(parse_ipv4_from_serial(serial))
    }

    /// Switch an ADB device to listen on a fixed TCP port (e.g. `5555`) and return `<ip>:<port>`.
    pub async fn enable_tcpip(&self, serial: &str, port: u16) -> Result<String, AdbError> {
        let lan_ip =
            self.get_device_lan_ip(serial)
                .await?
                .ok_or_else(|| AdbError::CommandFailed {
                    command: format!("-s {serial} tcpip {port}"),
                    code: Some(1),
                    stderr: "unable to detect device Wi-Fi IPv4 address".to_string(),
                })?;
        let port_str = port.to_string();
        self.run(&["-s", serial, "tcpip", &port_str]).await?;
        Ok(format!("{lan_ip}:{port}"))
    }

    /// Stop a previously deployed persistent background `android-agent` daemon if running.
    pub async fn stop_persistent_agent(&self, serial: &str) -> Result<(), AdbError> {
        let stop_cmd = format!(
            "if [ -f {REMOTE_AGENT_PID_PATH} ]; then \
               pid=$(cat {REMOTE_AGENT_PID_PATH}); \
               if [ -n \"$pid\" ]; then kill \"$pid\" 2>/dev/null || true; fi; \
               rm -f {REMOTE_AGENT_PID_PATH}; \
             fi"
        );
        let _ = self.shell(serial, &stop_cmd).await;
        Ok(())
    }

    /// Push `android-agent.dex` and launch it as a detached persistent LAN daemon (`--bind-all --discover`)
    /// so it survives ADB disconnect, desktop restarts, and screen-off until the phone reboots.
    pub async fn deploy_persistent_agent(
        &self,
        serial: &str,
        dex_path: &Path,
        port: u16,
        pin: &str,
    ) -> Result<PersistentAgentDeployResult, AdbError> {
        validate_token(pin)?;

        info!(
            serial = %serial,
            port,
            dex = %dex_path.display(),
            "deploying persistent LAN android-agent"
        );

        self.push_file(serial, dex_path, REMOTE_AGENT_DEX_PATH)
            .await?;
        self.stop_persistent_agent(serial).await?;

        let launch_cmd = format!(
            "rm -f {REMOTE_AGENT_LOG_PATH}; \
             (nohup sh -c 'echo $$ > {REMOTE_AGENT_PID_PATH}; \
             exec env CLASSPATH={REMOTE_AGENT_DEX_PATH} app_process / com.lanremote.agent.AgentMain \
             --port {port} --bind-all --discover --token {pin}' \
             </dev/null >{REMOTE_AGENT_LOG_PATH} 2>&1 &) ; sleep 0.2"
        );
        self.shell(serial, &launch_cmd).await?;

        let mut ready_device_id: Option<String> = None;
        let mut last_log = String::new();
        for _ in 0..25 {
            tokio::time::sleep(Duration::from_millis(200)).await;
            if let Ok(log_out) = self
                .shell(serial, &format!("cat {REMOTE_AGENT_LOG_PATH} 2>/dev/null"))
                .await
            {
                if log_out.contains("LANREMOTE_AGENT_READY") {
                    ready_device_id = parse_ready_device_id(&log_out);
                    last_log = log_out;
                    break;
                }
                last_log = log_out;
            }
        }

        if !last_log.contains("LANREMOTE_AGENT_READY") {
            return Err(AdbError::CommandFailed {
                command: "deploy_persistent_agent".to_string(),
                code: Some(1),
                stderr: format!(
                    "persistent android-agent did not become ready in time: {}",
                    last_log.trim()
                ),
            });
        }

        let pid = self
            .shell(serial, &format!("cat {REMOTE_AGENT_PID_PATH} 2>/dev/null"))
            .await
            .ok()
            .and_then(|s| s.trim().parse::<u32>().ok());

        let mfg = self
            .shell(serial, "getprop ro.product.manufacturer")
            .await
            .unwrap_or_default()
            .trim()
            .to_string();
        let model = self
            .shell(serial, "getprop ro.product.model")
            .await
            .unwrap_or_default()
            .trim()
            .to_string();
        let device_name = if model.is_empty() {
            serial.to_string()
        } else if mfg.is_empty()
            || model
                .to_ascii_lowercase()
                .starts_with(&mfg.to_ascii_lowercase())
        {
            model
        } else {
            format!("{mfg} {model}")
        };

        let device_ip = self
            .get_device_lan_ip(serial)
            .await?
            .unwrap_or_else(|| "127.0.0.1".to_string());
        let device_id = ready_device_id
            .unwrap_or_else(|| format!("android-agent-{}", serial.replace(':', "_")));

        info!(
            serial = %serial,
            device_id = %device_id,
            device_ip = %device_ip,
            port,
            pid = ?pid,
            "persistent LAN android-agent is active"
        );

        Ok(PersistentAgentDeployResult {
            device_id,
            device_name,
            device_ip,
            port,
            pid,
        })
    }

    /// Install (optional) and silently grant all required permissions to the standalone Android App
    /// via ADB (notifications, audio, `PROJECT_MEDIA`, battery whitelist, AccessibilityService),
    /// then start `HostService` with optional boot auto-start.
    pub async fn provision_android_app(
        &self,
        serial: &str,
        apk_path: Option<&Path>,
        host_port: u16,
        host_pin: &str,
        enable_boot_autostart: bool,
    ) -> Result<AppProvisionResult, AdbError> {
        validate_token(host_pin)?;

        let mut warnings = Vec::new();
        let mut installed_apk = false;
        if let Some(apk) = apk_path {
            self.install_apk(serial, apk).await?;
            installed_apk = true;
        }

        // Best-effort runtime permission grants (ignored on older SDK levels where not declared)
        for perm in [
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECORD_AUDIO",
            "android.permission.READ_EXTERNAL_STORAGE",
        ] {
            if let Err(e) = self
                .shell(serial, &format!("pm grant {ANDROID_APP_PACKAGE} {perm}"))
                .await
            {
                debug!(serial = %serial, perm, error = %e, "optional pm grant skipped");
            }
        }

        let project_media_allowed = match self
            .shell(
                serial,
                &format!("appops set {ANDROID_APP_PACKAGE} PROJECT_MEDIA allow"),
            )
            .await
        {
            Ok(_) => true,
            Err(e) => {
                warnings.push(format!("PROJECT_MEDIA allow failed: {e}"));
                false
            }
        };

        for op in [
            "ACCESS_RESTRICTED_SETTINGS",
            "SYSTEM_ALERT_WINDOW",
            "RUN_IN_BACKGROUND",
            "RUN_ANY_IN_BACKGROUND",
            "MANAGE_EXTERNAL_STORAGE",
        ] {
            let _ = self
                .shell(
                    serial,
                    &format!("appops set {ANDROID_APP_PACKAGE} {op} allow"),
                )
                .await;
        }
        let _ = self
            .shell(
                serial,
                &format!(
                    "appops set {ANDROID_APP_PACKAGE} AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore"
                ),
            )
            .await;

        let battery_whitelisted = match self
            .shell(
                serial,
                &format!("dumpsys deviceidle whitelist +{ANDROID_APP_PACKAGE}"),
            )
            .await
        {
            Ok(_) => true,
            Err(e) => {
                warnings.push(format!("battery whitelist failed: {e}"));
                false
            }
        };

        let existing_a11y = self
            .shell(serial, "settings get secure enabled_accessibility_services")
            .await
            .unwrap_or_default();
        let merged_a11y =
            merge_accessibility_services(&existing_a11y, ANDROID_APP_ACCESSIBILITY_SERVICE);
        let accessibility_enabled = match self
            .shell(
                serial,
                &format!(
                    "settings put secure enabled_accessibility_services '{merged_a11y}' && \
                     settings put secure accessibility_enabled 1"
                ),
            )
            .await
        {
            Ok(_) => true,
            Err(e) => {
                warnings.push(format!("AccessibilityService enable failed: {e}"));
                false
            }
        };

        let boot_flag = if enable_boot_autostart {
            "true"
        } else {
            "false"
        };
        let start_cmd = format!(
            "am start -n {ANDROID_APP_PACKAGE}/.MainActivity \
             --ez auto_start_host true \
             --ez auto_request_projection true \
             --ez enable_boot_autostart {boot_flag} \
             --ei host_port {host_port} \
             --es host_pin {host_pin} \
             --ez host_tls true"
        );
        if let Err(e) = self.shell(serial, &start_cmd).await {
            warnings.push(format!("MainActivity launch failed: {e}"));
        }

        let device_ip = self
            .get_device_lan_ip(serial)
            .await?
            .unwrap_or_else(|| "127.0.0.1".to_string());

        Ok(AppProvisionResult {
            device_ip,
            port: host_port,
            installed_apk,
            accessibility_enabled,
            project_media_allowed,
            battery_whitelisted,
            warnings,
        })
    }

    /// Push `android-agent.dex`, configure TCP forwarding, and launch the privileged `app_process`
    /// daemon as a managed [`AdbAgentHandle`] that automatically cleans up on `stop()` or `Drop`.
    pub async fn launch_android_agent(
        &self,
        serial: &str,
        dex_path: &Path,
        local_port: u16,
        remote_port: u16,
        token: &str,
    ) -> Result<AdbAgentHandle, AdbError> {
        validate_token(token)?;

        info!(
            serial = %serial,
            local_port,
            remote_port,
            dex = %dex_path.display(),
            "deploying and launching privileged android-agent"
        );

        self.push_file(serial, dex_path, REMOTE_AGENT_DEX_PATH)
            .await?;
        self.forward_tcp(serial, local_port, remote_port).await?;

        let shell_cmd = format!(
            "CLASSPATH={REMOTE_AGENT_DEX_PATH} app_process / com.lanremote.agent.AgentMain --port {remote_port} --token {token}"
        );

        let mut cmd = Command::new(&self.adb_path);
        cmd.args(["-s", serial, "shell", &shell_cmd])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true);
        #[cfg(windows)]
        cmd.creation_flags(0x0800_0000);
        let mut child = match cmd.spawn() {
            Ok(child) => child,
            Err(e) => {
                let _ = self.remove_forward(serial, local_port).await;
                return Err(AdbError::Io(e));
            }
        };

        let serial_out = serial.to_string();
        let stdout_task = child.stdout.take().map(|out| {
            tokio::spawn(async move {
                let mut lines = BufReader::new(out).lines();
                while let Ok(Some(line)) = lines.next_line().await {
                    trace!(serial = %serial_out, line = %line, "android-agent stdout");
                }
            })
        });

        let serial_err = serial.to_string();
        let stderr_task = child.stderr.take().map(|err| {
            tokio::spawn(async move {
                let mut lines = BufReader::new(err).lines();
                while let Ok(Some(line)) = lines.next_line().await {
                    debug!(serial = %serial_err, line = %line, "android-agent stderr");
                }
            })
        });

        // Give app_process a brief window to catch immediate startup crashes (e.g., bad DEX/class).
        tokio::time::sleep(Duration::from_millis(150)).await;
        if let Ok(Some(status)) = child.try_wait() {
            if let Some(t) = stdout_task {
                t.abort();
            }
            if let Some(t) = stderr_task {
                t.abort();
            }
            let _ = self.remove_forward(serial, local_port).await;
            return Err(AdbError::CommandFailed {
                command: format!("-s {serial} shell app_process AgentMain"),
                code: status.code(),
                stderr: "android-agent exited immediately after launch".to_string(),
            });
        }

        Ok(AdbAgentHandle {
            adb_path: self.adb_path.clone(),
            serial: serial.to_string(),
            local_port,
            remote_port,
            child: Some(child),
            stdout_task,
            stderr_task,
            stopped: false,
        })
    }
}

/// Managed lifecycle handle for a running `android-agent` process and its ADB TCP forward.
pub struct AdbAgentHandle {
    adb_path: PathBuf,
    serial: String,
    local_port: u16,
    remote_port: u16,
    child: Option<Child>,
    stdout_task: Option<JoinHandle<()>>,
    stderr_task: Option<JoinHandle<()>>,
    stopped: bool,
}

impl AdbAgentHandle {
    pub fn serial(&self) -> &str {
        &self.serial
    }

    pub fn local_port(&self) -> u16 {
        self.local_port
    }

    pub fn remote_port(&self) -> u16 {
        self.remote_port
    }

    pub fn local_addr(&self) -> SocketAddr {
        SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), self.local_port)
    }

    /// Check whether the underlying `adb shell app_process` process is still running.
    pub fn is_running(&mut self) -> bool {
        let Some(child) = &mut self.child else {
            return false;
        };
        matches!(child.try_wait(), Ok(None))
    }

    /// Gracefully kill the agent process and remove its ADB port forward.
    pub async fn stop(mut self) -> Result<(), AdbError> {
        self.stopped = true;
        if let Some(mut child) = self.child.take() {
            let _ = child.kill().await;
            let _ = child.wait().await;
        }
        if let Some(t) = self.stdout_task.take() {
            t.abort();
        }
        if let Some(t) = self.stderr_task.take() {
            t.abort();
        }
        let client = AdbClient::with_path(&self.adb_path);
        if let Err(e) = client.remove_forward(&self.serial, self.local_port).await {
            warn!(
                serial = %self.serial,
                local_port = self.local_port,
                error = %e,
                "failed to remove ADB forward during stop"
            );
        }
        Ok(())
    }
}

impl Drop for AdbAgentHandle {
    fn drop(&mut self) {
        if self.stopped {
            return;
        }
        self.stopped = true;
        if let Some(mut child) = self.child.take() {
            let _ = child.start_kill();
        }
        if let Some(t) = self.stdout_task.take() {
            t.abort();
        }
        if let Some(t) = self.stderr_task.take() {
            t.abort();
        }
        // Best-effort non-blocking removal of the forwarded port.
        let local = format!("tcp:{}", self.local_port);
        let mut cmd = std::process::Command::new(&self.adb_path);
        cmd.args(["-s", &self.serial, "forward", "--remove", &local])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let _ = cmd.spawn();
    }
}
