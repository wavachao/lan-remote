import React, { useEffect, useState } from "react";
import {
  Bookmark,
  CheckSquare,
  ChevronDown,
  ChevronRight,
  Copy,
  ExternalLink,
  FolderOpen,
  KeyRound,
  Link2,
  Monitor,
  PackagePlus,
  Plug,
  Radio,
  RefreshCw,
  Rocket,
  ShieldCheck,
  ShieldOff,
  Smartphone,
  Square,
  Trash2,
  Usb,
  UserX,
  Wifi,
  Wrench,
  X,
  Zap,
} from "lucide-react";
import appIconUrl from "../assets/app-icon.png";
import { useI18n } from "../i18n/I18nContext";
import {
  ROLE_FLAGS,
  type AdbDevice,
  type DiscoveredDevice,
  type LocalHostStatus,
  type SavedDevice,
  type SessionSummary,
  type TrustedPeer,
} from "../types/ipc";

interface SidebarProps {
  discovered: DiscoveredDevice[];
  adbDevices: AdbDevice[];
  savedDevices: SavedDevice[];
  sessions: SessionSummary[];
  trustedPeers: TrustedPeer[];
  localHost: LocalHostStatus | null;
  hostFileRoot: string;
  primarySessionId: string | null;
  groupSessionIds: string[];
  connecting: boolean;
  hostBusy: boolean;
  onQuickConnect: (host: string, port: number, pin: string, useTls: boolean) => void;
  onConnectDiscovered: (device: DiscoveredDevice, pin: string) => void;
  onConnectSavedDevice: (device: SavedDevice) => void;
  onToggleSavedAutoConnect: (id: string, autoConnect: boolean) => void;
  onDeleteSavedDevice: (id: string) => void;
  onConnectAdb: (serial: string) => void;
  onDeployPersistentAgent: (serial: string, customPin: string) => void;
  onProvisionAndroidApp: (serial: string, customPin: string) => void;
  onEnableAdbTcpip: (serial: string) => void;
  onConnectAdbWireless: (hostPort: string) => void;
  onPickAndInstallApkAdb: (serial: string) => void;
  onRefreshAdb: () => void;
  onRefreshDiscovery: () => void;
  onSelectSession: (sessionId: string) => void;
  onToggleGroupMember: (sessionId: string) => void;
  onDisconnectSession: (sessionId: string) => void;
  onToggleLocalHost: (enable: boolean) => void;
  onPickHostFileRoot: () => void;
  onOpenHostFileRoot: () => void;
  onRotateHostPin: () => void;
  onKickHostClient: (sessionId: number) => void;
  onRevokeTrustedPeer: (deviceId: string) => void;
  onCopyText: (text: string, label: string) => void;
}

export const Sidebar: React.FC<SidebarProps> = ({
  discovered,
  adbDevices,
  savedDevices,
  sessions,
  trustedPeers,
  localHost,
  hostFileRoot,
  primarySessionId,
  groupSessionIds,
  connecting,
  hostBusy,
  onQuickConnect,
  onConnectDiscovered,
  onConnectSavedDevice,
  onToggleSavedAutoConnect,
  onDeleteSavedDevice,
  onConnectAdb,
  onDeployPersistentAgent,
  onProvisionAndroidApp,
  onEnableAdbTcpip,
  onConnectAdbWireless,
  onPickAndInstallApkAdb,
  onRefreshAdb,
  onRefreshDiscovery,
  onSelectSession,
  onToggleGroupMember,
  onDisconnectSession,
  onToggleLocalHost,
  onPickHostFileRoot,
  onOpenHostFileRoot,
  onRotateHostPin,
  onKickHostClient,
  onRevokeTrustedPeer,
  onCopyText,
}) => {
  const { t } = useI18n();

  const [hostIp, setHostIp] = useState<string>("127.0.0.1");
  const [portStr, setPortStr] = useState<string>("29877");
  const [pin, setPin] = useState<string>("");
  const [useTls, setUseTls] = useState<boolean>(true);
  const [wirelessEndpoint, setWirelessEndpoint] = useState<string>("");
  const [showTrusted, setShowTrusted] = useState<boolean>(false);
  const [confirmRemoveId, setConfirmRemoveId] = useState<string | null>(null);

  useEffect(() => {
    if (!confirmRemoveId) return;
    const timer = window.setTimeout(() => setConfirmRemoveId(null), 4000);
    return () => window.clearTimeout(timer);
  }, [confirmRemoveId]);

  const handleQuickSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    const parsedPort = Number(portStr);
    const port =
      Number.isInteger(parsedPort) && parsedPort > 0 && parsedPort <= 65535 ? parsedPort : 29877;
    onQuickConnect(hostIp.trim(), port, pin.trim(), useTls);
  };

  return (
    <aside className="sidebar">
      {/* Brand Header */}
      <div className="sidebar-brand">
        <div className="brand-logo-wrap">
          <img src={appIconUrl} alt={t("app.title")} className="brand-logo-img" draggable={false} />
        </div>
        <div className="brand-text">
          <div className="brand-title-row">
            <div className="brand-title">{t("app.title")}</div>
            <span
              className="version-pill"
              title={t("app.versionTitle", {
                version: __APP_VERSION__,
                build: __APP_BUILD__,
              })}
            >
              v{__APP_VERSION__}
            </span>
          </div>
          <div className="brand-sub">{t("app.subtitle")}</div>
        </div>
      </div>

      <div className="sidebar-scroll">
        {/* Quick Connect */}
        <section className="side-section">
          <div className="section-header">
            <span className="section-title">
              <span className="section-icon-pill pill-cyan">
                <Link2 size={15} strokeWidth={2} />
              </span>
              <span>{t("sidebar.quickConnect")}</span>
            </span>
          </div>
          <form className="quick-connect-form" onSubmit={handleQuickSubmit}>
            <div className="form-row">
              <input
                className="input-sm"
                value={hostIp}
                onChange={(e) => setHostIp(e.target.value)}
                placeholder={t("sidebar.hostPlaceholder")}
              />
              <input
                className="input-sm input-port mono"
                value={portStr}
                onChange={(e) => setPortStr(e.target.value)}
                placeholder="29877"
              />
            </div>
            <div className="form-row">
              <input
                className="input-sm mono"
                value={pin}
                onChange={(e) => setPin(e.target.value)}
                placeholder={t("sidebar.pinPlaceholder")}
              />
              <label className="tls-toggle" title={t("sidebar.tlsTitle")}>
                <input
                  type="checkbox"
                  checked={useTls}
                  onChange={(e) => setUseTls(e.target.checked)}
                />
                <span>TLS</span>
              </label>
            </div>
            <button type="submit" className="btn-primary btn-full btn-glow" disabled={connecting}>
              <Plug size={16} strokeWidth={2} />
              <span>{connecting ? t("sidebar.connecting") : t("sidebar.connectDevice")}</span>
            </button>
          </form>
        </section>

        {/* Active Sessions + Group Control */}
        <section className="side-section">
          <div className="section-header">
            <span className="section-title">
              <span className="section-icon-pill pill-indigo">
                <Monitor size={15} strokeWidth={2} />
              </span>
              <span>{t("sidebar.activeSessions", { count: sessions.length })}</span>
            </span>
            {groupSessionIds.length >= 2 && (
              <span className="badge badge-group">
                {t("group.badge", { count: groupSessionIds.length })}
              </span>
            )}
          </div>
          {sessions.length === 0 ? (
            <div className="empty-card">{t("sidebar.noSessions")}</div>
          ) : (
            <div className="device-list">
              {sessions.map((s) => {
                const selected = s.session_id === primarySessionId;
                const inGroup = groupSessionIds.includes(s.session_id);
                return (
                  <div
                    key={s.session_id}
                    className={`device-item ${selected ? "device-item-selected" : ""}`}
                    onClick={() => onSelectSession(s.session_id)}
                  >
                    <button
                      className={`group-check ${inGroup ? "checked" : ""}`}
                      onClick={(e) => {
                        e.stopPropagation();
                        onToggleGroupMember(s.session_id);
                      }}
                      title={t("sidebar.toggleGroupTitle")}
                    >
                      {inGroup ? (
                        <CheckSquare size={17} strokeWidth={2} />
                      ) : (
                        <Square size={17} strokeWidth={1.8} />
                      )}
                    </button>
                    <div className="device-item-body">
                      <div className="device-item-top">
                        <span className="device-name">{s.peer_name}</span>
                        <span className="badge badge-platform">{s.platform}</span>
                      </div>
                      <div className="device-meta mono">{s.remote_addr}</div>
                    </div>
                    <button
                      className="icon-btn text-rose"
                      onClick={(e) => {
                        e.stopPropagation();
                        onDisconnectSession(s.session_id);
                      }}
                      title={t("sidebar.disconnect")}
                    >
                      <X size={15} strokeWidth={2} />
                    </button>
                  </div>
                );
              })}
            </div>
          )}
        </section>

        {/* Saved Devices (1-click reconnect & startup auto-connect) */}
        {savedDevices.length > 0 && (
          <section className="side-section">
            <div className="section-header">
              <span className="section-title">
                <span className="section-icon-pill pill-amber">
                  <Bookmark size={15} strokeWidth={2} />
                </span>
                <span>{t("sidebar.savedDevices", { count: savedDevices.length })}</span>
              </span>
            </div>
            <div className="device-list">
              {savedDevices.map((dev) => {
                const livePeer = dev.peer_device_id
                  ? discovered.find((d) => d.beacon.device_id === dev.peer_device_id)
                  : undefined;
                const displayHost = livePeer ? livePeer.ip : dev.host;
                return (
                  <div key={dev.id} className="device-item">
                    <div className="device-item-body">
                      <div className="device-item-top">
                        <span className="device-name" title={dev.name}>
                          {dev.name}
                        </span>
                        {dev.is_privileged_agent ? (
                          <span className="badge badge-cyan">{t("sidebar.persistentNoAdb")}</span>
                        ) : (
                          <span className="badge badge-emerald">
                            {dev.use_tls ? "TLS" : "TCP"}
                          </span>
                        )}
                      </div>
                      <div className="device-meta mono">
                        {displayHost}:{dev.port}
                        {livePeer ? ` · ${t("sidebar.online")}` : ""}
                      </div>
                    </div>
                    <div className="row-actions">
                      <button
                        className={`icon-btn ${dev.auto_connect ? "icon-btn-active" : ""}`}
                        onClick={() => onToggleSavedAutoConnect(dev.id, !dev.auto_connect)}
                        title={
                          dev.auto_connect ? t("sidebar.autoConnectOn") : t("sidebar.autoConnectOff")
                        }
                      >
                        <Zap size={15} strokeWidth={2} />
                      </button>
                      <button
                        className="btn-primary btn-xs"
                        disabled={connecting}
                        onClick={() => onConnectSavedDevice(dev)}
                      >
                        {t("sidebar.connect")}
                      </button>
                      {confirmRemoveId === `saved:${dev.id}` ? (
                        <button
                          className="btn-danger btn-xs"
                          onClick={() => {
                            setConfirmRemoveId(null);
                            onDeleteSavedDevice(dev.id);
                          }}
                        >
                          {t("files.confirmDelete")}
                        </button>
                      ) : (
                        <button
                          className="icon-btn text-rose"
                          onClick={() => setConfirmRemoveId(`saved:${dev.id}`)}
                          title={t("sidebar.removeSaved")}
                        >
                          <Trash2 size={14} strokeWidth={1.9} />
                        </button>
                      )}
                    </div>
                  </div>
                );
              })}
            </div>
          </section>
        )}

        {/* ADB Devices */}
        <section className="side-section">
          <div className="section-header">
            <span className="section-title">
              <span className="section-icon-pill pill-violet">
                <Usb size={15} strokeWidth={2} />
              </span>
              <span>{t("sidebar.adbDevices", { count: adbDevices.length })}</span>
            </span>
            <button className="icon-btn" onClick={onRefreshAdb} title={t("sidebar.refreshAdb")}>
              <RefreshCw size={15} strokeWidth={1.9} />
            </button>
          </div>

          <div className="form-row mb-6">
            <input
              className="input-sm mono"
              value={wirelessEndpoint}
              onChange={(e) => setWirelessEndpoint(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && wirelessEndpoint.trim()) {
                  onConnectAdbWireless(wirelessEndpoint.trim());
                  setWirelessEndpoint("");
                }
              }}
              placeholder={t("sidebar.wirelessAdbPlaceholder")}
            />
            <button
              className="btn-secondary btn-sm"
              disabled={!wirelessEndpoint.trim()}
              onClick={() => {
                onConnectAdbWireless(wirelessEndpoint.trim());
                setWirelessEndpoint("");
              }}
              title={t("sidebar.connectWirelessAdb")}
            >
              <Wifi size={15} strokeWidth={1.9} />
            </button>
          </div>

          {adbDevices.length === 0 ? (
            <div className="empty-card">{t("sidebar.noAdb")}</div>
          ) : (
            <div className="device-list">
              {adbDevices.map((dev) => {
                const online = dev.state === "device";
                return (
                  <div key={dev.serial} className="device-item device-item-stacked">
                    <div className="device-item-header">
                      <div className="device-item-body">
                        <div className="device-item-top">
                          <span className="device-name">
                            {dev.model ?? dev.device_name ?? dev.serial}
                          </span>
                          <span
                            className={`badge ${dev.is_wireless ? "badge-cyan" : "badge-amber"}`}
                          >
                            {dev.is_wireless ? t("sidebar.wireless") : t("sidebar.usb")}
                          </span>
                        </div>
                        <div className="device-meta mono">
                          {dev.serial} · {dev.state}
                        </div>
                      </div>
                    </div>
                    <div className="adb-quick-actions">
                      <button
                        className="btn-accent btn-xs"
                        disabled={!online || connecting}
                        onClick={() => onDeployPersistentAgent(dev.serial, pin.trim())}
                        title={t("sidebar.deployAgentTitle")}
                      >
                        <Rocket size={13} strokeWidth={2} />
                        <span>{t("sidebar.deployAgent")}</span>
                      </button>
                      <button
                        className="btn-secondary btn-xs"
                        disabled={!online || connecting}
                        onClick={() => onProvisionAndroidApp(dev.serial, pin.trim())}
                        title={t("sidebar.provisionAppTitle")}
                      >
                        <Wrench size={13} strokeWidth={2} />
                        <span>{t("sidebar.provisionApp")}</span>
                      </button>
                      <button
                        className="btn-primary btn-xs"
                        disabled={!online || connecting}
                        onClick={() => onConnectAdb(dev.serial)}
                        title={t("sidebar.adbDirectTitle")}
                      >
                        {t("sidebar.adbDirect")}
                      </button>
                      <button
                        className="btn-secondary btn-xs"
                        disabled={!online || connecting}
                        onClick={() => onPickAndInstallApkAdb(dev.serial)}
                        title={t("sidebar.pickApkAdbTitle")}
                      >
                        <PackagePlus size={13} strokeWidth={2} />
                        <span>{t("files.installApk")}</span>
                      </button>
                      <button
                        className="btn-ghost btn-xs"
                        disabled={!online || connecting}
                        onClick={() => onEnableAdbTcpip(dev.serial)}
                        title={t("sidebar.fixed5555Title")}
                      >
                        {t("sidebar.fixed5555")}
                      </button>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </section>

        {/* LAN Discovered Devices */}
        <section className="side-section">
          <div className="section-header">
            <span className="section-title">
              <span className="section-icon-pill pill-emerald">
                <Radio size={15} strokeWidth={2} />
              </span>
              <span>{t("sidebar.lanDiscovery", { count: discovered.length })}</span>
            </span>
            <button
              className="icon-btn"
              onClick={onRefreshDiscovery}
              title={t("sidebar.refreshDiscovery")}
            >
              <RefreshCw size={15} strokeWidth={1.9} />
            </button>
          </div>
          {discovered.length === 0 ? (
            <div className="empty-card">{t("sidebar.listeningUdp")}</div>
          ) : (
            <div className="device-list">
              {discovered.map((d) => {
                const isWin = d.beacon.platform.toLowerCase().includes("win");
                const isPrivAgent =
                  (d.beacon.role_flags & ROLE_FLAGS.PRIVILEGED_AGENT) !== 0 &&
                  !d.beacon.cert_fingerprint;
                const shortFp = d.beacon.cert_fingerprint.slice(0, 17);
                return (
                  <div key={d.beacon.device_id} className="device-item">
                    <div className="device-item-body">
                      <div className="device-item-top">
                        <span className="device-name">{d.beacon.device_name}</span>
                        <span
                          className={`badge ${
                            isPrivAgent
                              ? "badge-cyan"
                              : isWin
                                ? "badge-blue"
                                : "badge-emerald"
                          }`}
                        >
                          {isWin ? <Monitor size={11} /> : <Smartphone size={11} />}
                          <span>
                            {isPrivAgent ? t("sidebar.privilegedResident") : d.beacon.platform}
                          </span>
                        </span>
                      </div>
                      <div className="device-meta mono">
                        {d.ip}:{d.beacon.tcp_port}
                      </div>
                      {shortFp && (
                        <div className="device-fp mono" title={d.beacon.cert_fingerprint}>
                          SHA256 {shortFp}…
                        </div>
                      )}
                    </div>
                    <button
                      className="btn-secondary btn-xs"
                      disabled={connecting}
                      onClick={() => onConnectDiscovered(d, pin.trim())}
                    >
                      {t("sidebar.connect")}
                    </button>
                  </div>
                );
              })}
            </div>
          )}
        </section>

        {/* Local Windows Host Card */}
        <section className="side-section host-card">
          <div className="section-header">
            <span className="section-title">
              <span className="section-icon-pill pill-emerald">
                <ShieldCheck size={15} strokeWidth={2} />
              </span>
              <span>{t("sidebar.localHost")}</span>
            </span>
            <label className="switch">
              <input
                type="checkbox"
                checked={localHost?.running ?? false}
                disabled={hostBusy}
                onChange={(e) => onToggleLocalHost(e.target.checked)}
              />
              <span className="slider" />
            </label>
          </div>
          <div className="host-subtitle">{t("sidebar.localHostSub")}</div>

          {/* Shared Folder Picker for Local Windows Host */}
          <div className="host-root-row">
            <div className="host-root-info">
              <span className="text-muted">{t("sidebar.sharedFolder")}</span>
              <span
                className="host-root-path mono truncate"
                title={localHost?.file_root || hostFileRoot}
              >
                {localHost?.file_root || hostFileRoot || t("files.notSet")}
              </span>
            </div>
            <div className="row-actions">
              <button
                className="icon-btn"
                onClick={onPickHostFileRoot}
                title={t("sidebar.pickSharedFolder")}
              >
                <FolderOpen size={14} strokeWidth={1.9} />
              </button>
              <button
                className="icon-btn"
                disabled={!(localHost?.file_root || hostFileRoot)}
                onClick={onOpenHostFileRoot}
                title={t("files.openLocalFolder")}
              >
                <ExternalLink size={14} strokeWidth={1.9} />
              </button>
            </div>
          </div>

          {localHost?.running && (
            <div className="host-details">
              <div className="host-kv">
                <span className="text-muted">{t("sidebar.lanAddr")}</span>
                <div className="host-pin-row">
                  <span
                    className="mono"
                    title={localHost.lan_ips.join(", ")}
                  >
                    {localHost.lan_ips[0] ?? "127.0.0.1"}:{localHost.port ?? 29877}
                  </span>
                  <button
                    className="icon-btn"
                    title={t("sidebar.copyAddr")}
                    onClick={() => {
                      const addr = `${localHost.lan_ips[0] ?? "127.0.0.1"}:${localHost.port ?? 29877}`;
                      onCopyText(addr, t("sidebar.lanAddr"));
                    }}
                  >
                    <Copy size={14} strokeWidth={1.9} />
                  </button>
                </div>
              </div>
              <div className="host-kv">
                <span className="text-muted">{t("sidebar.accessPin")}</span>
                <div className="host-pin-row">
                  <span className="pin-code mono">{localHost.pin ?? "------"}</span>
                  <button
                    className="icon-btn"
                    title={t("sidebar.copyPin")}
                    onClick={() => {
                      if (localHost.pin) onCopyText(localHost.pin, t("sidebar.localPinLabel"));
                    }}
                  >
                    <Copy size={14} strokeWidth={1.9} />
                  </button>
                  <button
                    className="icon-btn"
                    title={t("sidebar.rotatePin")}
                    onClick={onRotateHostPin}
                  >
                    <KeyRound size={14} strokeWidth={1.9} />
                  </button>
                </div>
              </div>
              <div className="host-clients">
                <div className="host-clients-title">
                  {t("sidebar.connectedClients", {
                    count: localHost.connected_clients.length,
                  })}
                </div>
                {localHost.connected_clients.map((c) => (
                  <div key={c.session_id} className="host-client-row">
                    <span className="truncate" title={`${c.device_name} (${c.peer_addr})`}>
                      {c.device_name} · {c.platform}
                    </span>
                    <button
                      className="icon-btn text-rose"
                      onClick={() => onKickHostClient(c.session_id)}
                      title={t("sidebar.kickClient")}
                    >
                      <UserX size={14} strokeWidth={1.9} />
                    </button>
                  </div>
                ))}
              </div>
            </div>
          )}
        </section>

        {/* Trusted Peers TOFU Store */}
        <section className="side-section">
          <button
            className="section-collapse-btn"
            onClick={() => setShowTrusted((v) => !v)}
          >
            <span className="section-title">
              <span className="section-icon-pill pill-slate">
                <ShieldOff size={15} strokeWidth={2} />
              </span>
              <span>{t("sidebar.trustedPeers", { count: trustedPeers.length })}</span>
            </span>
            <span className="collapse-indicator">
              {showTrusted ? (
                <>
                  <span>{t("sidebar.collapse")}</span>
                  <ChevronDown size={14} />
                </>
              ) : (
                <>
                  <span>{t("sidebar.expand")}</span>
                  <ChevronRight size={14} />
                </>
              )}
            </span>
          </button>
          {showTrusted && (
            <div className="device-list mt-6">
              {trustedPeers.length === 0 ? (
                <div className="empty-card">{t("sidebar.noTrusted")}</div>
              ) : (
                trustedPeers.map((peer) => (
                  <div key={peer.device_id} className="device-item">
                    <div className="device-item-body">
                      <div className="device-name">{peer.device_name}</div>
                      <div className="device-fp mono" title={peer.fingerprint}>
                        {peer.fingerprint.slice(0, 20)}…
                      </div>
                    </div>
                    {confirmRemoveId === `trust:${peer.device_id}` ? (
                      <button
                        className="btn-danger btn-xs"
                        onClick={() => {
                          setConfirmRemoveId(null);
                          onRevokeTrustedPeer(peer.device_id);
                        }}
                      >
                        {t("files.confirmDelete")}
                      </button>
                    ) : (
                      <button
                        className="icon-btn text-rose"
                        onClick={() => setConfirmRemoveId(`trust:${peer.device_id}`)}
                        title={t("sidebar.revokeTrust")}
                      >
                        <Trash2 size={14} strokeWidth={1.9} />
                      </button>
                    )}
                  </div>
                ))
              )}
            </div>
          )}
        </section>
      </div>
    </aside>
  );
};
