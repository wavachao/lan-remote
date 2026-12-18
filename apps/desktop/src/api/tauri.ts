import { invoke } from "@tauri-apps/api/core";
import type {
  AdbDevice,
  ConnectAdbRequest,
  ConnectLanRequest,
  DefaultLocalPaths,
  DeployPersistentAgentRequest,
  DeployPersistentAgentResponse,
  DiscoveredDevice,
  FileEntry,
  GroupActionResult,
  KeyEventMsg,
  LocalHostStatus,
  MouseEventMsg,
  PickFilesOptions,
  PickFolderOptions,
  ProvisionAndroidAppRequest,
  ProvisionAndroidAppResponse,
  RecordingResult,
  SavedDevice,
  SessionMetrics,
  SessionSummary,
  SnapshotResult,
  StartLocalHostRequest,
  StreamConfigMsg,
  SystemActionType,
  TouchEventMsg,
  TrustedPeer,
} from "../types/ipc";

export function isTauriRuntime(): boolean {
  return typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
}

// Discovery & ADB
export function listDiscoveredDevices(): Promise<DiscoveredDevice[]> {
  return invoke<DiscoveredDevice[]>("list_discovered_devices");
}

export function listAdbDevices(): Promise<AdbDevice[]> {
  return invoke<AdbDevice[]>("list_adb_devices");
}

export function connectAdbWireless(hostPort: string): Promise<string> {
  return invoke<string>("connect_adb_wireless", { hostPort });
}

export function getMediaWsPort(): Promise<number> {
  return invoke<number>("get_media_ws_port");
}

// Session lifecycle
export function connectLanDevice(request: ConnectLanRequest): Promise<SessionSummary> {
  return invoke<SessionSummary>("connect_lan_device", { request });
}

export function connectAdbDevice(request: ConnectAdbRequest): Promise<SessionSummary> {
  return invoke<SessionSummary>("connect_adb_device", { request });
}

export function disconnectDevice(sessionId: string): Promise<void> {
  return invoke<void>("disconnect_device", { sessionId });
}

export function listSessions(): Promise<SessionSummary[]> {
  return invoke<SessionSummary[]>("list_sessions");
}

export function getSessionMetrics(sessionId: string): Promise<SessionMetrics> {
  return invoke<SessionMetrics>("get_session_metrics", { sessionId });
}

export function updateStreamConfig(
  sessionId: string,
  config: StreamConfigMsg,
): Promise<void> {
  return invoke<void>("update_stream_config", { sessionId, config });
}

export function requestKeyframe(sessionId: string): Promise<void> {
  return invoke<void>("request_keyframe", { sessionId });
}

// Input & Group Control
export function sendTouch(sessionId: string, event: TouchEventMsg): Promise<void> {
  return invoke<void>("send_touch", { sessionId, event });
}

export function sendMouse(sessionId: string, event: MouseEventMsg): Promise<void> {
  return invoke<void>("send_mouse", { sessionId, event });
}

export function sendKey(sessionId: string, event: KeyEventMsg): Promise<void> {
  return invoke<void>("send_key", { sessionId, event });
}

export function sendText(sessionId: string, text: string): Promise<void> {
  return invoke<void>("send_text", { sessionId, text });
}

export function sendSystemAction(
  sessionId: string,
  action: SystemActionType,
): Promise<void> {
  return invoke<void>("send_system_action", { sessionId, action });
}

export function broadcastGroupTouch(
  sessionIds: string[],
  event: TouchEventMsg,
): Promise<GroupActionResult[]> {
  return invoke<GroupActionResult[]>("broadcast_group_touch", { sessionIds, event });
}

export function broadcastGroupKey(
  sessionIds: string[],
  event: KeyEventMsg,
): Promise<GroupActionResult[]> {
  return invoke<GroupActionResult[]>("broadcast_group_key", { sessionIds, event });
}

export function broadcastGroupText(
  sessionIds: string[],
  text: string,
): Promise<GroupActionResult[]> {
  return invoke<GroupActionResult[]>("broadcast_group_text", { sessionIds, text });
}

export function broadcastGroupSystemAction(
  sessionIds: string[],
  action: SystemActionType,
): Promise<GroupActionResult[]> {
  return invoke<GroupActionResult[]>("broadcast_group_system_action", {
    sessionIds,
    action,
  });
}

// Media & Recording
export function startRecording(
  sessionId: string,
  outputPath?: string,
): Promise<RecordingResult> {
  return invoke<RecordingResult>("start_recording", {
    sessionId,
    outputPath: outputPath ?? null,
  });
}

export function stopRecording(sessionId: string): Promise<RecordingResult> {
  return invoke<RecordingResult>("stop_recording", { sessionId });
}

export function takeSnapshot(
  sessionId: string,
  outputPath?: string,
): Promise<SnapshotResult> {
  return invoke<SnapshotResult>("take_snapshot", {
    sessionId,
    outputPath: outputPath ?? null,
  });
}

// Clipboard
export function sendClipboard(sessionId: string, text: string): Promise<void> {
  return invoke<void>("send_clipboard", { sessionId, text });
}

// Files & APK
export function listRemoteFiles(
  sessionId: string,
  path: string,
): Promise<FileEntry[]> {
  return invoke<FileEntry[]>("list_remote_files", { sessionId, path });
}

export function createRemoteDir(sessionId: string, path: string): Promise<void> {
  return invoke<void>("create_remote_dir", { sessionId, path });
}

export function deleteRemotePath(sessionId: string, path: string): Promise<void> {
  return invoke<void>("delete_remote_path", { sessionId, path });
}

export function uploadRemoteFile(
  sessionId: string,
  localPath: string,
  remotePath: string,
): Promise<void> {
  return invoke<void>("upload_remote_file", { sessionId, localPath, remotePath });
}

export function downloadRemoteFile(
  sessionId: string,
  remotePath: string,
  localPath: string,
): Promise<string> {
  return invoke<string>("download_remote_file", { sessionId, remotePath, localPath });
}

export function installApkAdb(serial: string, apkPath: string): Promise<string> {
  return invoke<string>("install_apk_adb", { serial, apkPath });
}

export function installApkRemote(
  sessionId: string,
  remotePath: string,
  localApkPath?: string,
): Promise<void> {
  return invoke<void>("install_apk_remote", {
    sessionId,
    remotePath,
    localApkPath: localApkPath ?? null,
  });
}

// Local Windows Host
export function startLocalHost(
  request?: StartLocalHostRequest,
): Promise<LocalHostStatus> {
  return invoke<LocalHostStatus>("start_local_host", { request: request ?? null });
}

export function stopLocalHost(): Promise<LocalHostStatus> {
  return invoke<LocalHostStatus>("stop_local_host");
}

export function getLocalHostStatus(): Promise<LocalHostStatus> {
  return invoke<LocalHostStatus>("get_local_host_status");
}

export function rotateLocalHostPin(): Promise<string> {
  return invoke<string>("rotate_local_host_pin");
}

export function kickLocalHostClient(sessionId: number): Promise<boolean> {
  return invoke<boolean>("kick_local_host_client", { sessionId });
}

// Trusted peers
export function listTrustedPeers(): Promise<TrustedPeer[]> {
  return invoke<TrustedPeer[]>("list_trusted_peers");
}

export function revokeTrustedPeer(deviceId: string): Promise<boolean> {
  return invoke<boolean>("revoke_trusted_peer", { deviceId });
}

// Saved devices, Persistent LAN Agent & One-Click App Provisioning
export function listSavedDevices(): Promise<SavedDevice[]> {
  return invoke<SavedDevice[]>("list_saved_devices");
}

export function upsertSavedDevice(device: SavedDevice): Promise<SavedDevice[]> {
  return invoke<SavedDevice[]>("upsert_saved_device", { device });
}

export function deleteSavedDevice(id: string): Promise<SavedDevice[]> {
  return invoke<SavedDevice[]>("delete_saved_device", { id });
}

export function setSavedDeviceAutoConnect(
  id: string,
  autoConnect: boolean,
): Promise<SavedDevice[]> {
  return invoke<SavedDevice[]>("set_saved_device_auto_connect", { id, autoConnect });
}

export function enableAdbTcpip(serial: string, port?: number): Promise<string> {
  return invoke<string>("enable_adb_tcpip", { serial, port: port ?? null });
}

export function deployPersistentAgent(
  request: DeployPersistentAgentRequest,
): Promise<DeployPersistentAgentResponse> {
  return invoke<DeployPersistentAgentResponse>("deploy_persistent_agent", { request });
}

export function stopPersistentAgent(serial: string): Promise<void> {
  return invoke<void>("stop_persistent_agent", { serial });
}

export function provisionAndroidApp(
  request: ProvisionAndroidAppRequest,
): Promise<ProvisionAndroidAppResponse> {
  return invoke<ProvisionAndroidAppResponse>("provision_android_app", { request });
}

// Native File / Folder Pickers & OS Explorer Integration
export function pickLocalFiles(options?: PickFilesOptions): Promise<string[]> {
  return invoke<string[]>("pick_local_files", { options: options ?? null });
}

export function pickLocalFolder(options?: PickFolderOptions): Promise<string | null> {
  return invoke<string | null>("pick_local_folder", { options: options ?? null });
}

export function openInFileManager(path: string): Promise<void> {
  return invoke<void>("open_in_file_manager", { path });
}

export function getDefaultLocalPaths(): Promise<DefaultLocalPaths> {
  return invoke<DefaultLocalPaths>("get_default_local_paths");
}
