import type { DefaultLocalPaths, LocalPathPrefs } from "../types/ipc";

const STORAGE_KEY = "rc.desktop.localPaths.v1";

export const FALLBACK_LOCAL_PATHS: LocalPathPrefs = {
  downloadsDir: "C:\\Users\\Public\\Downloads",
  snapshotsDir: "",
  recordingsDir: "",
  hostFileRoot: "",
};

export function loadStoredPathPrefs(): Partial<LocalPathPrefs> {
  if (typeof window === "undefined") return {};
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as Partial<LocalPathPrefs>;
    return {
      downloadsDir: typeof parsed.downloadsDir === "string" ? parsed.downloadsDir : undefined,
      snapshotsDir: typeof parsed.snapshotsDir === "string" ? parsed.snapshotsDir : undefined,
      recordingsDir: typeof parsed.recordingsDir === "string" ? parsed.recordingsDir : undefined,
      hostFileRoot: typeof parsed.hostFileRoot === "string" ? parsed.hostFileRoot : undefined,
    };
  } catch {
    return {};
  }
}

export function savePathPrefs(prefs: LocalPathPrefs): void {
  if (typeof window === "undefined") return;
  try {
    window.localStorage.setItem(STORAGE_KEY, JSON.stringify(prefs));
  } catch {
    // Ignore storage quota errors
  }
}

export function mergeWithDefaultPaths(
  defaults: DefaultLocalPaths,
  stored: Partial<LocalPathPrefs>,
): LocalPathPrefs {
  return {
    downloadsDir: stored.downloadsDir?.trim() || defaults.downloads_dir,
    snapshotsDir: stored.snapshotsDir?.trim() || defaults.snapshots_dir,
    recordingsDir: stored.recordingsDir?.trim() || defaults.recordings_dir,
    hostFileRoot: stored.hostFileRoot?.trim() || defaults.host_file_root,
  };
}
