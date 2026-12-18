import React, { useCallback, useEffect, useRef, useState } from "react";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import {
  ArrowLeft,
  Columns2,
  Home,
  Languages,
  Layers,
  Monitor,
  MonitorCog,
  MonitorOff,
  MonitorSmartphone,
  Moon,
  PackagePlus,
  PanelLeftClose,
  PanelLeftOpen,
  Send,
  Settings,
  ShieldCheck,
  Sun,
  Upload,
  X,
  Zap,
} from "lucide-react";
import appIconUrl from "./assets/app-icon.png";
import {
  broadcastGroupSystemAction,
  broadcastGroupText,
  connectAdbDevice,
  connectAdbWireless,
  connectLanDevice,
  deleteSavedDevice,
  deployPersistentAgent,
  disconnectDevice,
  enableAdbTcpip,
  getDefaultLocalPaths,
  getLocalHostStatus,
  getMediaWsPort,
  installApkAdb,
  installApkRemote,
  isTauriRuntime,
  kickLocalHostClient,
  listAdbDevices,
  listDiscoveredDevices,
  listSavedDevices,
  listSessions,
  listTrustedPeers,
  openInFileManager,
  pickLocalFiles,
  pickLocalFolder,
  provisionAndroidApp,
  revokeTrustedPeer,
  rotateLocalHostPin,
  setSavedDeviceAutoConnect,
  startLocalHost,
  stopLocalHost,
  uploadRemoteFile,
} from "./api/tauri";
import { DeviceViewport } from "./components/DeviceViewport";
import { PinPromptModal } from "./components/PinPromptModal";
import { SettingsModal } from "./components/SettingsModal";
import { Sidebar } from "./components/Sidebar";
import { useI18n } from "./i18n/I18nContext";
import { useTheme } from "./theme/ThemeContext";
import {
  ROLE_FLAGS,
  type AdbDevice,
  type DefaultLocalPaths,
  type DiscoveredDevice,
  type LocalHostStatus,
  type LocalPathPrefs,
  type NotifyFn,
  type SavedDevice,
  type SessionSummary,
  type SystemActionType,
  type ToastAction,
  type TrustedPeer,
} from "./types/ipc";
import {
  FALLBACK_LOCAL_PATHS,
  loadStoredPathPrefs,
  mergeWithDefaultPaths,
  savePathPrefs,
} from "./utils/prefs";

interface ToastItem {
  id: number;
  kind: "info" | "success" | "error";
  message: string;
  action?: ToastAction;
}

function joinRemoteTarget(base: string, fileName: string): string {
  const cleanName = fileName.replace(/^\/+/, "");
  if (!base || base === "." || base === "/") {
    return base === "/" ? `/${cleanName}` : cleanName;
  }
  return `${base.replace(/\/+$/, "")}/${cleanName}`;
}

export const App: React.FC = () => {
  const { locale, toggleLocale, t } = useI18n();
  const { mode: themeMode, cycleMode: cycleThemeMode } = useTheme();

  const [wsPort, setWsPort] = useState<number | null>(null);
  const [discovered, setDiscovered] = useState<DiscoveredDevice[]>([]);
  const [adbDevices, setAdbDevices] = useState<AdbDevice[]>([]);
  const [savedDevices, setSavedDevices] = useState<SavedDevice[]>([]);
  const [sessions, setSessions] = useState<SessionSummary[]>([]);
  const [trustedPeers, setTrustedPeers] = useState<TrustedPeer[]>([]);
  const [localHost, setLocalHost] = useState<LocalHostStatus | null>(null);
  const autoConnectAttemptedRef = useRef<Set<string>>(new Set());
  const autoConnectNextRetryRef = useRef<Map<string, number>>(new Map());

  const [primarySessionId, setPrimarySessionId] = useState<string | null>(null);
  const [groupSessionIds, setGroupSessionIds] = useState<string[]>([]);
  const [viewMode, setViewMode] = useState<"single" | "grid">("single");
  const [sidebarCollapsed, setSidebarCollapsed] = useState<boolean>(false);
  const [showSettings, setShowSettings] = useState<boolean>(false);
  const [pendingPinDevice, setPendingPinDevice] = useState<DiscoveredDevice | null>(null);
  const [connecting, setConnecting] = useState<boolean>(false);
  const [hostBusy, setHostBusy] = useState<boolean>(false);
  const [groupText, setGroupText] = useState<string>("");
  const [toasts, setToasts] = useState<ToastItem[]>([]);

  const [defaultPaths, setDefaultPaths] = useState<DefaultLocalPaths | null>(null);
  const [localPaths, setLocalPaths] = useState<LocalPathPrefs>(() => ({
    ...FALLBACK_LOCAL_PATHS,
    ...loadStoredPathPrefs(),
  }));

  const [dragPaths, setDragPaths] = useState<string[] | null>(null);
  const [fileRefreshToken, setFileRefreshToken] = useState<number>(0);
  const activeRemotePathsRef = useRef<Map<string, string>>(new Map());

  const dismissToast = useCallback((id: number) => {
    setToasts((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const notify: NotifyFn = useCallback((kind, message, action) => {
    const id = Date.now() + Math.floor(Math.random() * 1000);
    setToasts((prev) => [...prev.slice(-3), { id, kind, message, action }]);
    window.setTimeout(() => {
      setToasts((prev) => prev.filter((item) => item.id !== id));
    }, action ? 7500 : 4800);
  }, []);

  const updateLocalPaths = useCallback((next: LocalPathPrefs) => {
    setLocalPaths(next);
    savePathPrefs(next);
  }, []);

  const handleActiveRemotePathChange = useCallback((sessionId: string, path: string | null) => {
    if (path === null) {
      activeRemotePathsRef.current.delete(sessionId);
    } else {
      activeRemotePathsRef.current.set(sessionId, path);
    }
  }, []);

  const refreshSessions = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const list = await listSessions();
      setSessions(list);
      setGroupSessionIds((prev) => prev.filter((id) => list.some((s) => s.session_id === id)));
      setPrimarySessionId((prev) => {
        if (prev && list.some((s) => s.session_id === prev)) return prev;
        return list[0]?.session_id ?? null;
      });
    } catch {
      // Ignore transient poll errors
    }
  }, []);

  const refreshDiscovery = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const list = await listDiscoveredDevices();
      setDiscovered(list);
    } catch {
      // Ignore transient discovery errors
    }
  }, []);

  const refreshAdb = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const list = await listAdbDevices();
      setAdbDevices(list);
    } catch {
      setAdbDevices([]);
    }
  }, []);

  const refreshLocalHost = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const status = await getLocalHostStatus();
      setLocalHost(status);
    } catch {
      // Ignore transient poll errors
    }
  }, []);

  const refreshTrustedPeers = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const list = await listTrustedPeers();
      setTrustedPeers(list);
    } catch {
      // Ignore
    }
  }, []);

  const refreshSavedDevices = useCallback(async () => {
    if (!isTauriRuntime()) return;
    try {
      const list = await listSavedDevices();
      setSavedDevices(list);
    } catch {
      // Ignore
    }
  }, []);

  // Bootstrap media WebSocket port & periodic background refresh
  useEffect(() => {
    if (!isTauriRuntime()) return;

    void getMediaWsPort()
      .then((port) => setWsPort(port))
      .catch((err) => notify("error", t("toast.wsPortErr", { err: String(err) })));

    void getDefaultLocalPaths()
      .then((defs) => {
        setDefaultPaths(defs);
        const merged = mergeWithDefaultPaths(defs, loadStoredPathPrefs());
        setLocalPaths(merged);
      })
      .catch(() => undefined);

    void refreshSessions();
    void refreshDiscovery();
    void refreshAdb();
    void refreshLocalHost();
    void refreshTrustedPeers();
    void refreshSavedDevices();

    const timer = window.setInterval(() => {
      void refreshDiscovery();
      void refreshLocalHost();
      void refreshSessions();
    }, 3000);

    const adbTimer = window.setInterval(() => {
      void refreshAdb();
    }, 5000);

    return () => {
      window.clearInterval(timer);
      window.clearInterval(adbTimer);
    };
  }, [
    notify,
    refreshAdb,
    refreshDiscovery,
    refreshLocalHost,
    refreshSavedDevices,
    refreshSessions,
    refreshTrustedPeers,
    t,
  ]);

  // Automatic startup / LAN-discovery reconnect for saved devices with auto_connect enabled
  useEffect(() => {
    if (!isTauriRuntime() || savedDevices.length === 0) return;
    const now = Date.now();
    for (const dev of savedDevices) {
      if (!dev.auto_connect) continue;
      const alreadyConnected = sessions.some(
        (s) =>
          (dev.peer_device_id && s.peer_device_id === dev.peer_device_id) ||
          s.remote_addr === `${dev.host}:${dev.port}`,
      );
      if (alreadyConnected) {
        autoConnectAttemptedRef.current.add(dev.id);
        autoConnectNextRetryRef.current.delete(dev.id);
        continue;
      }

      const livePeer = dev.peer_device_id
        ? discovered.find((d) => d.beacon.device_id === dev.peer_device_id)
        : undefined;

      if (autoConnectAttemptedRef.current.has(dev.id)) {
        const nextRetryAt = autoConnectNextRetryRef.current.get(dev.id);
        // Only retry transient failures after cooldown (or when peer reappears on LAN discovery);
        // auth/PIN/fingerprint failures have no retry timestamp and stop retrying automatically.
        if (nextRetryAt === undefined || (!livePeer && now < nextRetryAt)) {
          continue;
        }
      }

      const targetHost = livePeer ? livePeer.ip : dev.host;
      const targetPort = livePeer ? livePeer.beacon.tcp_port : dev.port;

      autoConnectAttemptedRef.current.add(dev.id);
      autoConnectNextRetryRef.current.delete(dev.id);
      void connectLanDevice({
        host: targetHost,
        port: targetPort,
        pin: dev.pin || null,
        use_tls: dev.use_tls,
        expected_fingerprint: dev.expected_fingerprint || null,
        peer_device_id: dev.peer_device_id || null,
      })
        .then(async (summary) => {
          setPrimarySessionId(summary.session_id);
          await refreshSessions();
          await refreshSavedDevices();
          notify("success", t("toast.autoConnected", { name: summary.peer_name }));
        })
        .catch((err) => {
          const msg = String(err).toLowerCase();
          const isAuthOrSecurityFailure =
            msg.includes("auth") ||
            msg.includes("credential") ||
            msg.includes("pin") ||
            msg.includes("fingerprint") ||
            msg.includes("rejected");
          if (!isAuthOrSecurityFailure && !livePeer && dev.peer_device_id) {
            autoConnectNextRetryRef.current.set(dev.id, Date.now() + 30_000);
          }
        });
    }
  }, [discovered, notify, refreshSavedDevices, refreshSessions, savedDevices, sessions, t]);

  const handleQuickConnect = async (
    host: string,
    port: number,
    pin: string,
    useTls: boolean,
  ) => {
    if (!host) {
      notify("error", t("toast.enterHost"));
      return;
    }
    setConnecting(true);
    try {
      const summary = await connectLanDevice({
        host,
        port,
        pin: pin || null,
        use_tls: useTls,
      });
      setPrimarySessionId(summary.session_id);
      await refreshSessions();
      await refreshTrustedPeers();
      await refreshSavedDevices();
      notify(
        "success",
        t("toast.connected", { name: summary.peer_name, addr: summary.remote_addr }),
      );
    } catch (err) {
      notify("error", t("toast.connectFailed", { err: String(err) }));
    } finally {
      setConnecting(false);
    }
  };

  const handleConnectDiscovered = async (device: DiscoveredDevice, pin: string) => {
    const isPrivilegedPlainAgent =
      (device.beacon.role_flags & ROLE_FLAGS.PRIVILEGED_AGENT) !== 0 &&
      !device.beacon.cert_fingerprint;
    const savedMatch = savedDevices.find((s) => s.peer_device_id === device.beacon.device_id);
    const isTrusted = trustedPeers.some(
      (p) => p.device_id === device.beacon.device_id && Boolean(p.session_token_hex),
    );
    const effectivePin = pin || savedMatch?.pin || "";

    if (!effectivePin && !isTrusted) {
      setPendingPinDevice(device);
      return;
    }

    setConnecting(true);
    try {
      const summary = await connectLanDevice({
        host: device.ip,
        port: device.beacon.tcp_port,
        pin: effectivePin || null,
        use_tls: !isPrivilegedPlainAgent,
        expected_fingerprint: device.beacon.cert_fingerprint || null,
        peer_device_id: device.beacon.device_id,
      });
      setPendingPinDevice(null);
      setPrimarySessionId(summary.session_id);
      await refreshSessions();
      await refreshTrustedPeers();
      await refreshSavedDevices();
      notify("success", t("toast.connectedLan", { name: summary.peer_name }));
    } catch (err) {
      const errStr = String(err);
      if (errStr.toLowerCase().includes("pin")) {
        setPendingPinDevice(device);
      }
      notify(
        "error",
        t("toast.connectDeviceFailed", {
          name: device.beacon.device_name,
          err: errStr,
        }),
      );
    } finally {
      setConnecting(false);
    }
  };

  const handleConnectSavedDevice = async (dev: SavedDevice) => {
    setConnecting(true);
    try {
      const livePeer = dev.peer_device_id
        ? discovered.find((d) => d.beacon.device_id === dev.peer_device_id)
        : undefined;
      const summary = await connectLanDevice({
        host: livePeer ? livePeer.ip : dev.host,
        port: livePeer ? livePeer.beacon.tcp_port : dev.port,
        pin: dev.pin || null,
        use_tls: dev.use_tls,
        expected_fingerprint: dev.expected_fingerprint || null,
        peer_device_id: dev.peer_device_id || null,
      });
      setPrimarySessionId(summary.session_id);
      await refreshSessions();
      await refreshSavedDevices();
      notify("success", t("toast.connectedSaved", { name: summary.peer_name }));
    } catch (err) {
      notify("error", t("toast.connectDeviceFailed", { name: dev.name, err: String(err) }));
    } finally {
      setConnecting(false);
    }
  };

  const handleToggleSavedAutoConnect = async (id: string, autoConnect: boolean) => {
    try {
      const updated = await setSavedDeviceAutoConnect(id, autoConnect);
      autoConnectAttemptedRef.current.delete(id);
      autoConnectNextRetryRef.current.delete(id);
      setSavedDevices(updated);
      notify("info", autoConnect ? t("toast.autoConnectEnabled") : t("toast.autoConnectDisabled"));
    } catch (err) {
      notify("error", t("toast.autoConnectErr", { err: String(err) }));
    }
  };

  const handleDeleteSavedDevice = async (id: string) => {
    try {
      const updated = await deleteSavedDevice(id);
      setSavedDevices(updated);
      notify("info", t("toast.savedRemoved"));
    } catch (err) {
      notify("error", t("toast.removeFailed", { err: String(err) }));
    }
  };

  const handleDeployPersistentAgent = async (serial: string, customPin: string) => {
    setConnecting(true);
    try {
      const res = await deployPersistentAgent({
        serial,
        pin: customPin || null,
        auto_connect: true,
      });
      await refreshSavedDevices();
      if (res.session) {
        setPrimarySessionId(res.session.session_id);
        await refreshSessions();
        notify(
          "success",
          t("toast.agentDeployedConnected", {
            ip: res.deploy.device_ip,
            port: res.deploy.port,
            pin: res.pin,
          }),
        );
      } else {
        notify(
          "info",
          res.connect_warning ??
            t("toast.agentDeployed", {
              ip: res.deploy.device_ip,
              port: res.deploy.port,
              pin: res.pin,
            }),
        );
      }
    } catch (err) {
      notify("error", t("toast.agentDeployFailed", { err: String(err) }));
    } finally {
      setConnecting(false);
    }
  };

  const handleProvisionAndroidApp = async (serial: string, customPin: string) => {
    setConnecting(true);
    try {
      const res = await provisionAndroidApp({
        serial,
        host_pin: customPin || null,
        enable_boot_autostart: true,
      });
      await refreshSavedDevices();
      const summary = [
        res.result.installed_apk ? t("toast.provisionApk") : null,
        res.result.accessibility_enabled
          ? t("toast.provisionA11yOk")
          : t("toast.provisionA11yFail"),
        res.result.project_media_allowed
          ? t("toast.provisionProjOk")
          : t("toast.provisionProjFail"),
        res.result.battery_whitelisted ? t("toast.provisionBat") : null,
      ]
        .filter(Boolean)
        .join(" · ");
      notify(
        "success",
        t("toast.provisionReady", {
          ip: res.result.device_ip,
          port: res.result.port,
          pin: res.pin,
          summary,
        }),
      );
    } catch (err) {
      notify("error", t("toast.provisionFailed", { err: String(err) }));
    } finally {
      setConnecting(false);
    }
  };

  const handleEnableAdbTcpip = async (serial: string) => {
    setConnecting(true);
    try {
      const endpoint = await enableAdbTcpip(serial, 5555);
      notify("success", t("toast.tcpipSwitched", { endpoint }));
      window.setTimeout(() => {
        void connectAdbWireless(endpoint)
          .then(() => refreshAdb())
          .catch(() => {
            // User can reconnect manually if adbd takes longer to restart
          });
      }, 1500);
    } catch (err) {
      notify("error", t("toast.tcpipFailed", { err: String(err) }));
    } finally {
      setConnecting(false);
    }
  };

  const handleConnectAdb = async (serial: string) => {
    setConnecting(true);
    try {
      const summary = await connectAdbDevice({ serial });
      setPrimarySessionId(summary.session_id);
      await refreshSessions();
      notify("success", t("toast.adbConnected", { name: summary.peer_name }));
    } catch (err) {
      notify("error", t("toast.adbConnectFailed", { err: String(err) }));
    } finally {
      setConnecting(false);
    }
  };

  const handleConnectAdbWireless = async (hostPort: string) => {
    try {
      const out = await connectAdbWireless(hostPort);
      notify("success", t("toast.adbWirelessOk", { out }));
      await refreshAdb();
    } catch (err) {
      notify("error", t("toast.adbWirelessFailed", { err: String(err) }));
    }
  };

  const handlePickAndInstallApkAdb = async (serial: string) => {
    try {
      const selected = await pickLocalFiles({
        title: t("files.pickApkTitle"),
        initial_dir: localPaths.downloadsDir || null,
        filters: [
          { name: t("files.filterApk"), pattern: "*.apk" },
          { name: t("files.filterAll"), pattern: "*.*" },
        ],
        multiple: false,
      });
      if (selected.length === 0) return;
      const apkPath = selected[0];
      const baseName = apkPath.split(/[\\/]/).filter(Boolean).pop() ?? apkPath;
      notify("info", t("toast.adbInstalling", { name: baseName }));
      const out = await installApkAdb(serial, apkPath);
      notify("success", t("toast.adbInstallOk", { serial, out }));
    } catch (err) {
      notify("error", t("toast.adbInstallFailed", { err: String(err) }));
    }
  };

  const handleDisconnectSession = async (sessionId: string) => {
    try {
      await disconnectDevice(sessionId);
      await refreshSessions();
      notify("info", t("toast.disconnected", { id: sessionId }));
    } catch (err) {
      notify("error", t("toast.disconnectFailed", { err: String(err) }));
    }
  };

  const handleToggleGroupMember = (sessionId: string) => {
    setGroupSessionIds((prev) =>
      prev.includes(sessionId) ? prev.filter((id) => id !== sessionId) : [...prev, sessionId],
    );
  };

  const handleToggleLocalHost = async (enable: boolean) => {
    setHostBusy(true);
    try {
      const status = enable
        ? await startLocalHost({
            file_root: localPaths.hostFileRoot.trim() || null,
          })
        : await stopLocalHost();
      setLocalHost(status);
      notify(
        "success",
        enable
          ? t("toast.localHostStarted", {
              port: status.port ?? 29877,
              pin: status.pin ?? "",
            })
          : t("toast.localHostStopped"),
      );
    } catch (err) {
      notify("error", t("toast.localHostToggleFailed", { err: String(err) }));
    } finally {
      setHostBusy(false);
    }
  };

  const handlePickHostFileRoot = async () => {
    try {
      const chosen = await pickLocalFolder({
        title: t("settings.pickHostRootTitle"),
        initial_dir: localHost?.file_root || localPaths.hostFileRoot || null,
      });
      if (!chosen) return;
      updateLocalPaths({ ...localPaths, hostFileRoot: chosen });
      notify(
        "success",
        localHost?.running
          ? t("toast.hostRootSavedRestart", { path: chosen })
          : t("toast.hostRootSaved", { path: chosen }),
      );
    } catch (err) {
      notify("error", t("toast.pickerFailed", { err: String(err) }));
    }
  };

  const handleOpenHostFileRoot = async () => {
    const dir = localHost?.file_root || localPaths.hostFileRoot;
    if (!dir) return;
    try {
      await openInFileManager(dir);
    } catch (err) {
      notify("error", t("toast.openFolderFailed", { err: String(err) }));
    }
  };

  const handleRotateHostPin = async () => {
    try {
      const newPin = await rotateLocalHostPin();
      await refreshLocalHost();
      notify("success", t("toast.pinRotated", { pin: newPin }));
    } catch (err) {
      notify("error", t("toast.pinRotateFailed", { err: String(err) }));
    }
  };

  const handleKickHostClient = async (sessionId: number) => {
    try {
      await kickLocalHostClient(sessionId);
      await refreshLocalHost();
      notify("info", t("toast.clientKicked", { id: sessionId }));
    } catch (err) {
      notify("error", t("toast.clientKickFailed", { err: String(err) }));
    }
  };

  const handleRevokeTrustedPeer = async (deviceId: string) => {
    try {
      await revokeTrustedPeer(deviceId);
      await refreshTrustedPeers();
      notify("info", t("toast.trustRevoked", { id: deviceId }));
    } catch (err) {
      notify("error", t("toast.trustRevokeFailed", { err: String(err) }));
    }
  };

  const handleCopyText = (text: string, label: string) => {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
      void navigator.clipboard
        .writeText(text)
        .then(() => notify("success", t("toast.copied", { label })))
        .catch(() => notify("error", t("toast.clipboardDenied")));
    }
  };

  const handleGroupSystemAction = async (action: SystemActionType) => {
    if (groupSessionIds.length < 2) return;
    try {
      const res = await broadcastGroupSystemAction(groupSessionIds, action);
      const okCount = res.filter((r) => r.ok).length;
      notify(
        "success",
        t("toast.groupActionOk", { action, ok: okCount, total: res.length }),
      );
    } catch (err) {
      notify("error", t("toast.groupActionFailed", { err: String(err) }));
    }
  };

  const handleGroupTextBroadcast = async () => {
    if (groupSessionIds.length < 2 || !groupText) return;
    try {
      const res = await broadcastGroupText(groupSessionIds, groupText);
      const okCount = res.filter((r) => r.ok).length;
      setGroupText("");
      notify("success", t("toast.groupTextOk", { ok: okCount, total: res.length }));
    } catch (err) {
      notify("error", t("toast.groupTextFailed", { err: String(err) }));
    }
  };

  const primarySession =
    sessions.find((s) => s.session_id === primarySessionId) ?? sessions[0] ?? null;

  // Ctrl+B shortcut to toggle sidebar collapse
  useEffect(() => {
    const onGlobalKey = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && !e.shiftKey && !e.altKey && e.code === "KeyB") {
        const target = e.target as HTMLElement | null;
        if (
          target &&
          (target.tagName === "INPUT" || target.tagName === "TEXTAREA" || target.tagName === "SELECT")
        ) {
          return;
        }
        e.preventDefault();
        setSidebarCollapsed((v) => !v);
      }
    };
    window.addEventListener("keydown", onGlobalKey);
    return () => window.removeEventListener("keydown", onGlobalKey);
  }, []);

  // Native OS file drag-and-drop -> auto upload or install APK on active device
  const handleDroppedPaths = useCallback(
    async (paths: string[]) => {
      if (paths.length === 0) return;
      if (!primarySession) {
        notify("info", t("toast.dropConnectFirst"));
        return;
      }

      const isAndroid = primarySession.platform === "Android";
      const openDir = activeRemotePathsRef.current.get(primarySession.session_id);
      const fallbackDir = isAndroid
        ? primarySession.connection_kind === "LanTls"
          ? "."
          : "/sdcard/Download"
        : ".";
      const destDir = openDir ?? fallbackDir;

      let uploaded = 0;
      let installed = 0;

      for (const localPath of paths) {
        const baseName = localPath.split(/[\\/]/).filter(Boolean).pop() ?? "file";
        if (isAndroid && baseName.toLowerCase().endsWith(".apk") && !openDir) {
          notify("info", t("toast.dropInstallingApk", { name: baseName }));
          try {
            await installApkRemote(primarySession.session_id, "", localPath);
            installed += 1;
          } catch (err) {
            notify("error", t("toast.apkInstallFailed", { err: `${baseName}: ${String(err)}` }));
          }
        } else {
          const remoteTarget = joinRemoteTarget(destDir, baseName);
          try {
            await uploadRemoteFile(primarySession.session_id, localPath, remoteTarget);
            uploaded += 1;
          } catch (err) {
            notify("error", t("toast.uploadFailed", { err: `${baseName}: ${String(err)}` }));
          }
        }
      }

      if (installed > 0) {
        notify("success", t("toast.dropApkDone", { count: installed }));
      }
      if (uploaded > 0) {
        setFileRefreshToken((n) => n + 1);
        notify("success", t("toast.dropUploadDone", { count: uploaded, dir: destDir }));
      }
    },
    [notify, primarySession, t],
  );

  useEffect(() => {
    if (!isTauriRuntime()) return;
    let active = true;
    let unlisten: (() => void) | null = null;
    void getCurrentWebview()
      .onDragDropEvent((event) => {
        if (!active) return;
        const payload = event.payload;
        if (payload.type === "enter") {
          setDragPaths(payload.paths);
        } else if (payload.type === "leave") {
          setDragPaths(null);
        } else if (payload.type === "drop") {
          setDragPaths(null);
          void handleDroppedPaths(payload.paths);
        }
      })
      .then((fn) => {
        if (active) {
          unlisten = fn;
        } else {
          fn();
        }
      })
      .catch(() => undefined);

    return () => {
      active = false;
      if (unlisten) unlisten();
    };
  }, [handleDroppedPaths]);

  const themeLabel =
    themeMode === "system"
      ? t("theme.system")
      : themeMode === "dark"
        ? t("theme.dark")
        : t("theme.light");

  const themeIcon =
    themeMode === "system" ? (
      <MonitorCog size={16} strokeWidth={1.85} />
    ) : themeMode === "dark" ? (
      <Moon size={16} strokeWidth={1.85} />
    ) : (
      <Sun size={16} strokeWidth={1.85} />
    );

  return (
    <div className="app-shell">
      <div className="ambient-aurora" aria-hidden="true" />

      {!sidebarCollapsed && (
        <Sidebar
          discovered={discovered}
          adbDevices={adbDevices}
          savedDevices={savedDevices}
          sessions={sessions}
          trustedPeers={trustedPeers}
          localHost={localHost}
          hostFileRoot={localPaths.hostFileRoot}
          primarySessionId={primarySession?.session_id ?? null}
          groupSessionIds={groupSessionIds}
          connecting={connecting}
          hostBusy={hostBusy}
          onQuickConnect={(h, p, pinVal, tls) => void handleQuickConnect(h, p, pinVal, tls)}
          onConnectDiscovered={(d, pinVal) => void handleConnectDiscovered(d, pinVal)}
          onConnectSavedDevice={(dev) => void handleConnectSavedDevice(dev)}
          onToggleSavedAutoConnect={(id, en) => void handleToggleSavedAutoConnect(id, en)}
          onDeleteSavedDevice={(id) => void handleDeleteSavedDevice(id)}
          onConnectAdb={(serial) => void handleConnectAdb(serial)}
          onDeployPersistentAgent={(serial, p) => void handleDeployPersistentAgent(serial, p)}
          onProvisionAndroidApp={(serial, p) => void handleProvisionAndroidApp(serial, p)}
          onEnableAdbTcpip={(serial) => void handleEnableAdbTcpip(serial)}
          onConnectAdbWireless={(ep) => void handleConnectAdbWireless(ep)}
          onPickAndInstallApkAdb={(serial) => void handlePickAndInstallApkAdb(serial)}
          onRefreshAdb={() => void refreshAdb()}
          onRefreshDiscovery={() => void refreshDiscovery()}
          onSelectSession={(id) => {
            setPrimarySessionId(id);
            if (viewMode === "grid") setViewMode("single");
          }}
          onToggleGroupMember={handleToggleGroupMember}
          onDisconnectSession={(id) => void handleDisconnectSession(id)}
          onToggleLocalHost={(en) => void handleToggleLocalHost(en)}
          onPickHostFileRoot={() => void handlePickHostFileRoot()}
          onOpenHostFileRoot={() => void handleOpenHostFileRoot()}
          onRotateHostPin={() => void handleRotateHostPin()}
          onKickHostClient={(sid) => void handleKickHostClient(sid)}
          onRevokeTrustedPeer={(did) => void handleRevokeTrustedPeer(did)}
          onCopyText={handleCopyText}
        />
      )}

      <main className="main-stage">
        {/* Top Stage Bar */}
        <header className="stage-topbar">
          <div className="session-tabs">
            <button
              className="icon-btn"
              onClick={() => setSidebarCollapsed((v) => !v)}
              title={sidebarCollapsed ? t("app.expandSidebar") : t("app.collapseSidebar")}
            >
              {sidebarCollapsed ? (
                <PanelLeftOpen size={17} strokeWidth={1.9} />
              ) : (
                <PanelLeftClose size={17} strokeWidth={1.9} />
              )}
            </button>
            {sessions.map((s) => (
              <button
                key={s.session_id}
                className={`session-tab ${
                  viewMode === "single" && primarySession?.session_id === s.session_id
                    ? "active"
                    : ""
                }`}
                onClick={() => {
                  setPrimarySessionId(s.session_id);
                  setViewMode("single");
                }}
              >
                <span className="status-dot dot-green" />
                <span>{s.peer_name}</span>
              </button>
            ))}
            {sessions.length === 0 && (
              <span className="topbar-hint">{t("app.topbarHint")}</span>
            )}
          </div>

          <div className="topbar-controls">
            {/* Local Paths / Preferences Button */}
            <button
              className="pill-control-btn"
              onClick={() => setShowSettings(true)}
              title={t("settings.openTitle")}
            >
              <Settings size={15} strokeWidth={1.85} />
              <span>{t("settings.button")}</span>
            </button>

            {/* Theme Mode Switcher */}
            <button
              className="pill-control-btn"
              onClick={cycleThemeMode}
              title={t("theme.cycleTitle", { mode: themeLabel })}
            >
              {themeIcon}
              <span>{themeLabel}</span>
            </button>

            {/* Language Switcher */}
            <button
              className="pill-control-btn"
              onClick={toggleLocale}
              title={t("lang.switchTitle", {
                lang: locale === "zh-CN" ? t("lang.zh") : t("lang.en"),
              })}
            >
              <Languages size={16} strokeWidth={1.85} />
              <span>{locale === "zh-CN" ? t("lang.zh") : t("lang.en")}</span>
            </button>

            <div className="view-mode-switch">
              <button
                className={`mode-btn ${viewMode === "single" ? "active" : ""}`}
                onClick={() => setViewMode("single")}
                title={t("app.view.singleTitle")}
              >
                <Monitor size={15} strokeWidth={1.9} />
                <span>{t("app.view.single")}</span>
              </button>
              <button
                className={`mode-btn ${viewMode === "grid" ? "active" : ""}`}
                onClick={() => setViewMode("grid")}
                title={t("app.view.gridTitle")}
              >
                <Columns2 size={15} strokeWidth={1.9} />
                <span>{t("app.view.grid", { count: sessions.length })}</span>
              </button>
            </div>
          </div>
        </header>

        {/* Group Control Banner (>= 2 checked sessions) */}
        {groupSessionIds.length >= 2 && (
          <div className="group-banner">
            <div className="group-banner-left">
              <Layers size={17} strokeWidth={1.9} />
              <strong>{t("group.active")}</strong>
              <span className="group-count">
                {t("group.desc", { count: groupSessionIds.length })}
              </span>
            </div>
            <div className="group-banner-actions">
              <button
                className="btn-secondary btn-xs"
                onClick={() => void handleGroupSystemAction("Back")}
              >
                <ArrowLeft size={14} strokeWidth={1.9} /> {t("group.back")}
              </button>
              <button
                className="btn-secondary btn-xs"
                onClick={() => void handleGroupSystemAction("Home")}
              >
                <Home size={14} strokeWidth={1.9} /> {t("group.home")}
              </button>
              <button
                className="btn-secondary btn-xs"
                onClick={() => void handleGroupSystemAction("Wake")}
              >
                <Sun size={14} strokeWidth={1.9} /> {t("group.wake")}
              </button>
              <button
                className="btn-secondary btn-xs"
                onClick={() => void handleGroupSystemAction("ScreenOff")}
              >
                <MonitorOff size={14} strokeWidth={1.9} /> {t("group.screenOff")}
              </button>
              <div className="group-text-input">
                <input
                  className="input-xs"
                  value={groupText}
                  onChange={(e) => setGroupText(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === "Enter") void handleGroupTextBroadcast();
                  }}
                  placeholder={t("group.textPlaceholder")}
                />
                <button
                  className="btn-primary btn-xs"
                  onClick={() => void handleGroupTextBroadcast()}
                >
                  <Send size={13} strokeWidth={2} />
                </button>
              </div>
              <button
                className="btn-ghost btn-xs"
                onClick={() => setGroupSessionIds([])}
              >
                {t("group.exit")}
              </button>
            </div>
          </div>
        )}

        {/* Active Viewport(s) */}
        <div className="stage-content">
          {sessions.length === 0 ? (
            <div className="welcome-empty">
              <div className="welcome-hero-icon-wrap">
                <div className="welcome-hero-glow" aria-hidden="true" />
                <img
                  src={appIconUrl}
                  alt={t("app.title")}
                  className="welcome-hero-icon"
                  draggable={false}
                />
              </div>
              <div
                className="welcome-badge"
                title={t("app.versionTitle", {
                  version: __APP_VERSION__,
                  build: __APP_BUILD__,
                })}
              >
                {t("welcome.badge")} · v{__APP_VERSION__}
              </div>
              <h1 className="welcome-title">{t("welcome.heading")}</h1>
              <p className="welcome-desc">{t("welcome.desc")}</p>
              <div className="welcome-cards">
                <div className="welcome-card">
                  <div className="welcome-card-icon card-icon-cyan">
                    <ShieldCheck size={20} strokeWidth={1.9} />
                  </div>
                  <strong>{t("welcome.card1.title")}</strong>
                  <span>{t("welcome.card1.desc")}</span>
                </div>
                <div className="welcome-card">
                  <div className="welcome-card-icon card-icon-violet">
                    <Zap size={20} strokeWidth={1.9} />
                  </div>
                  <strong>{t("welcome.card2.title")}</strong>
                  <span>{t("welcome.card2.desc")}</span>
                </div>
                <div className="welcome-card">
                  <div className="welcome-card-icon card-icon-emerald">
                    <MonitorSmartphone size={20} strokeWidth={1.9} />
                  </div>
                  <strong>{t("welcome.card3.title")}</strong>
                  <span>{t("welcome.card3.desc")}</span>
                </div>
              </div>
            </div>
          ) : viewMode === "single" && primarySession ? (
            <div className="single-viewport-wrap">
              <DeviceViewport
                key={primarySession.session_id}
                session={primarySession}
                wsPort={wsPort}
                groupSessionIds={groupSessionIds}
                localPaths={localPaths}
                fileRefreshToken={fileRefreshToken}
                onChangeDownloadDir={(dir) => updateLocalPaths({ ...localPaths, downloadsDir: dir })}
                onActiveRemotePathChange={handleActiveRemotePathChange}
                onDisconnect={(id) => void handleDisconnectSession(id)}
                onNotify={notify}
              />
            </div>
          ) : (
            <div className="grid-viewport-wrap">
              {sessions.map((s) => (
                <DeviceViewport
                  key={s.session_id}
                  session={s}
                  wsPort={wsPort}
                  groupSessionIds={groupSessionIds}
                  localPaths={localPaths}
                  fileRefreshToken={fileRefreshToken}
                  compact
                  onChangeDownloadDir={(dir) =>
                    updateLocalPaths({ ...localPaths, downloadsDir: dir })
                  }
                  onActiveRemotePathChange={handleActiveRemotePathChange}
                  onDisconnect={(id) => void handleDisconnectSession(id)}
                  onNotify={notify}
                />
              ))}
            </div>
          )}
        </div>
      </main>

      {/* Native File Drag-and-Drop Overlay */}
      {dragPaths && (
        <div className="drop-overlay">
          <div className="drop-overlay-card">
            {primarySession?.platform === "Android" &&
            !activeRemotePathsRef.current.has(primarySession.session_id) &&
            dragPaths.every((p) => p.toLowerCase().endsWith(".apk")) ? (
              <>
                <PackagePlus size={36} className="text-emerald" />
                <div className="drop-overlay-title">
                  {t("drop.installApkTitle", {
                    count: dragPaths.length,
                    name: primarySession.peer_name,
                  })}
                </div>
                <div className="drop-overlay-sub">{t("drop.installApkSub")}</div>
              </>
            ) : (
              <>
                <Upload size={36} className="text-cyan" />
                <div className="drop-overlay-title">
                  {primarySession
                    ? t("drop.uploadTitle", {
                        count: dragPaths.length,
                        name: primarySession.peer_name,
                      })
                    : t("toast.dropConnectFirst")}
                </div>
                {primarySession && (
                  <div className="drop-overlay-sub mono">
                    {activeRemotePathsRef.current.get(primarySession.session_id) ??
                      (primarySession.platform === "Android"
                        ? primarySession.connection_kind === "LanTls"
                          ? "."
                          : "/sdcard/Download"
                        : ".")}
                  </div>
                )}
              </>
            )}
          </div>
        </div>
      )}

      {/* Local Paths Settings Modal */}
      {showSettings && (
        <SettingsModal
          paths={localPaths}
          defaults={defaultPaths}
          hostRunning={localHost?.running ?? false}
          onChangePaths={updateLocalPaths}
          onClose={() => setShowSettings(false)}
          onNotify={notify}
        />
      )}

      {/* First-Time LAN PIN Prompt Modal */}
      {pendingPinDevice && (
        <PinPromptModal
          deviceName={pendingPinDevice.beacon.device_name}
          endpoint={`${pendingPinDevice.ip}:${pendingPinDevice.beacon.tcp_port}`}
          connecting={connecting}
          onSubmit={(enteredPin) => void handleConnectDiscovered(pendingPinDevice, enteredPin)}
          onCancel={() => setPendingPinDevice(null)}
        />
      )}

      {/* Interactive Toast Stack */}
      <div className="toast-stack">
        {toasts.map((item) => (
          <div key={item.id} className={`toast toast-${item.kind}`}>
            <span className="toast-message">{item.message}</span>
            <div className="toast-actions">
              {item.action && (
                <button
                  className="toast-action-btn"
                  onClick={() => {
                    item.action?.onClick();
                    dismissToast(item.id);
                  }}
                >
                  {item.action.label}
                </button>
              )}
              <button
                className="toast-close-btn"
                onClick={() => dismissToast(item.id)}
                aria-label={t("files.close")}
              >
                <X size={13} strokeWidth={2.2} />
              </button>
            </div>
          </div>
        ))}
      </div>
    </div>
  );
};

export default App;
