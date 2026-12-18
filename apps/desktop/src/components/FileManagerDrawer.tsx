import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  AlertCircle,
  ArrowUp,
  Check,
  ChevronDown,
  ChevronRight,
  Clock,
  Download,
  Edit3,
  ExternalLink,
  File,
  FileArchive,
  FileAudio,
  FileImage,
  FileText,
  FileVideo,
  Folder,
  FolderOpen,
  FolderPlus,
  HardDrive,
  Loader2,
  Package,
  PackagePlus,
  RefreshCw,
  Search,
  Trash2,
  Upload,
  X,
} from "lucide-react";
import {
  createRemoteDir,
  deleteRemotePath,
  downloadRemoteFile,
  installApkRemote,
  listRemoteFiles,
  openInFileManager,
  pickLocalFiles,
  pickLocalFolder,
  uploadRemoteFile,
} from "../api/tauri";
import { useI18n } from "../i18n/I18nContext";
import type { ConnectionKind, FileEntry, NotifyFn, Platform } from "../types/ipc";
import { formatBytes } from "../types/ipc";

interface FileManagerDrawerProps {
  sessionId: string;
  platform: Platform;
  connectionKind: ConnectionKind;
  downloadDir: string;
  refreshToken?: number;
  onChangeDownloadDir: (dir: string) => void;
  onCurrentPathChange?: (path: string) => void;
  onClose: () => void;
  onNotify: NotifyFn;
}

function joinRemotePath(base: string, name: string): string {
  const cleanName = name.replace(/^\/+/, "");
  if (!base || base === "." || base === "/") {
    return base === "/" ? `/${cleanName}` : cleanName;
  }
  return `${base.replace(/\/+$/, "")}/${cleanName}`;
}

function parentRemotePath(current: string, defaultRoot: string): string {
  const trimmed = current.replace(/\/+$/, "");
  if (!trimmed || trimmed === "." || trimmed === "/" || trimmed === defaultRoot) {
    return defaultRoot;
  }
  const idx = trimmed.lastIndexOf("/");
  if (idx < 0) return defaultRoot;
  if (idx === 0) return "/";
  return trimmed.slice(0, idx);
}

interface BreadcrumbSegment {
  label: string;
  path: string;
}

function buildBreadcrumbs(currentPath: string, rootLabel: string): BreadcrumbSegment[] {
  const normalized = currentPath.replace(/\\/g, "/").replace(/\/+$/, "");
  if (!normalized || normalized === ".") {
    return [{ label: rootLabel, path: "." }];
  }
  if (normalized === "/") {
    return [{ label: "/", path: "/" }];
  }
  const isAbs = normalized.startsWith("/");
  const parts = normalized.split("/").filter(Boolean);
  const crumbs: BreadcrumbSegment[] = [];
  if (!isAbs) {
    crumbs.push({ label: rootLabel, path: "." });
  }
  let acc = "";
  for (const part of parts) {
    acc = isAbs ? `${acc}/${part}` : acc ? `${acc}/${part}` : part;
    crumbs.push({ label: part, path: acc });
  }
  return crumbs;
}

function renderFileIcon(name: string): React.ReactNode {
  const lower = name.toLowerCase();
  if (lower.endsWith(".apk")) {
    return <Package size={15} strokeWidth={1.9} className="text-emerald" />;
  }
  if (/\.(png|jpe?g|gif|webp|bmp|svg|heic)$/.test(lower)) {
    return <FileImage size={15} strokeWidth={1.9} className="text-cyan" />;
  }
  if (/\.(mp4|mkv|mov|avi|webm|flv)$/.test(lower)) {
    return <FileVideo size={15} strokeWidth={1.9} className="text-violet" />;
  }
  if (/\.(mp3|wav|flac|aac|ogg|m4a)$/.test(lower)) {
    return <FileAudio size={15} strokeWidth={1.9} className="text-cyan" />;
  }
  if (/\.(zip|rar|7z|tar|gz|xz)$/.test(lower)) {
    return <FileArchive size={15} strokeWidth={1.9} className="text-amber" />;
  }
  if (/\.(txt|md|json|xml|csv|log|pdf|doc|docx)$/.test(lower)) {
    return <FileText size={15} strokeWidth={1.9} className="text-muted" />;
  }
  return <File size={15} strokeWidth={1.8} className="text-muted" />;
}

interface QuickShortcut {
  label: string;
  path: string;
}

export const FileManagerDrawer: React.FC<FileManagerDrawerProps> = ({
  sessionId,
  platform,
  connectionKind,
  downloadDir,
  refreshToken = 0,
  onChangeDownloadDir,
  onCurrentPathChange,
  onClose,
  onNotify,
}) => {
  const { t } = useI18n();
  const isAndroid = platform === "Android";
  const isPrivilegedAndroid = isAndroid && connectionKind !== "LanTls";
  const defaultRoot = isPrivilegedAndroid ? "/sdcard" : ".";

  const [currentPath, setCurrentPath] = useState<string>(defaultRoot);
  const [editingPath, setEditingPath] = useState<boolean>(false);
  const [showFolderMenu, setShowFolderMenu] = useState<boolean>(false);
  const [pathInput, setPathInput] = useState<string>(defaultRoot);
  const [entries, setEntries] = useState<FileEntry[]>([]);
  const [recentPaths, setRecentPaths] = useState<string[]>([]);
  const [loading, setLoading] = useState<boolean>(false);
  const [listError, setListError] = useState<string | null>(null);
  const [busyLabel, setBusyLabel] = useState<string | null>(null);

  const [showNewFolder, setShowNewFolder] = useState<boolean>(false);
  const [newFolderName, setNewFolderName] = useState<string>("");
  const [searchQuery, setSearchQuery] = useState<string>("");
  const [confirmDeleteName, setConfirmDeleteName] = useState<string | null>(null);

  const newFolderInputRef = useRef<HTMLInputElement | null>(null);
  const pathInputRef = useRef<HTMLInputElement | null>(null);
  const fallbackAttemptedRef = useRef<boolean>(false);
  const currentPathRef = useRef<string>(defaultRoot);

  // Keep latest callbacks in refs so `refresh` never changes identity on parent telemetry ticks
  const onCurrentPathChangeRef = useRef(onCurrentPathChange);
  onCurrentPathChangeRef.current = onCurrentPathChange;
  const onNotifyRef = useRef(onNotify);
  onNotifyRef.current = onNotify;
  const tRef = useRef(t);
  tRef.current = t;

  const recordPathVisit = useCallback((visited: string) => {
    setRecentPaths((prev) => {
      const next = [visited, ...prev.filter((p) => p !== visited)];
      return next.slice(0, 8);
    });
  }, []);

  const refresh = useCallback(
    async (targetPath: string, allowRootFallback = false) => {
      setLoading(true);
      setListError(null);
      setConfirmDeleteName(null);
      setShowFolderMenu(false);
      try {
        const list = await listRemoteFiles(sessionId, targetPath);
        setEntries(list);
        setCurrentPath(targetPath);
        currentPathRef.current = targetPath;
        setPathInput(targetPath);
        recordPathVisit(targetPath);
        onCurrentPathChangeRef.current?.(targetPath);
      } catch (err) {
        if (allowRootFallback && targetPath !== "." && !fallbackAttemptedRef.current) {
          fallbackAttemptedRef.current = true;
          try {
            const fallbackList = await listRemoteFiles(sessionId, ".");
            setEntries(fallbackList);
            setCurrentPath(".");
            currentPathRef.current = ".";
            setPathInput(".");
            recordPathVisit(".");
            onCurrentPathChangeRef.current?.(".");
            return;
          } catch {
            // Fall through to display original error
          }
        }
        const errMsg = String(err);
        setListError(errMsg);
        onNotifyRef.current("error", tRef.current("toast.dirReadFailed", { err: errMsg }));
      } finally {
        setLoading(false);
      }
    },
    [recordPathVisit, sessionId],
  );

  // Initial load ONLY when switching session or platform root — never on telemetry re-renders!
  useEffect(() => {
    fallbackAttemptedRef.current = false;
    void refresh(defaultRoot, isAndroid);
  }, [defaultRoot, isAndroid, refresh]);

  // Refresh current folder when drag-and-drop upload finishes
  useEffect(() => {
    if (refreshToken > 0) {
      void refresh(currentPathRef.current);
    }
  }, [refresh, refreshToken]);

  useEffect(() => {
    if (showNewFolder) {
      window.setTimeout(() => newFolderInputRef.current?.focus(), 20);
    }
  }, [showNewFolder]);

  useEffect(() => {
    if (editingPath) {
      window.setTimeout(() => {
        pathInputRef.current?.focus();
        pathInputRef.current?.select();
      }, 20);
    }
  }, [editingPath]);

  useEffect(() => {
    if (!confirmDeleteName) return;
    const timer = window.setTimeout(() => setConfirmDeleteName(null), 4500);
    return () => window.clearTimeout(timer);
  }, [confirmDeleteName]);

  const quickShortcuts: QuickShortcut[] = useMemo(() => {
    if (isAndroid) {
      const list: QuickShortcut[] = [
        { label: t("files.rootDir"), path: "." },
        { label: t("files.internalStorage"), path: "/sdcard" },
        { label: "Download", path: "/sdcard/Download" },
        { label: "DCIM", path: "/sdcard/DCIM" },
        { label: "Pictures", path: "/sdcard/Pictures" },
        { label: "Documents", path: "/sdcard/Documents" },
      ];
      if (isPrivilegedAndroid) {
        list.push({ label: "tmp", path: "/data/local/tmp" });
      }
      return list;
    }
    return [{ label: t("files.rootDir"), path: "." }];
  }, [isAndroid, isPrivilegedAndroid, t]);

  const childFolders = useMemo(() => entries.filter((e) => e.is_dir), [entries]);

  const filteredEntries = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return entries;
    return entries.filter((e) => e.name.toLowerCase().includes(q));
  }, [entries, searchQuery]);

  const breadcrumbs = useMemo(
    () => buildBreadcrumbs(currentPath, t("files.rootDir")),
    [currentPath, t],
  );

  const handleCreateDir = async () => {
    const name = newFolderName.trim();
    if (!name) return;
    setBusyLabel(t("files.busyCreating"));
    try {
      const target = joinRemotePath(currentPath, name);
      await createRemoteDir(sessionId, target);
      setNewFolderName("");
      setShowNewFolder(false);
      onNotify("success", t("toast.dirCreated", { target }));
      await refresh(currentPath);
    } catch (err) {
      onNotify("error", t("toast.dirCreateFailed", { err: String(err) }));
    } finally {
      setBusyLabel(null);
    }
  };

  const handleDelete = async (entry: FileEntry) => {
    const target = joinRemotePath(currentPath, entry.name);
    setConfirmDeleteName(null);
    setBusyLabel(t("files.busyDeleting", { name: entry.name }));
    try {
      await deleteRemotePath(sessionId, target);
      onNotify("success", t("toast.deleted", { target }));
      await refresh(currentPath);
    } catch (err) {
      onNotify("error", t("toast.deleteFailed", { err: String(err) }));
    } finally {
      setBusyLabel(null);
    }
  };

  const handlePickAndUploadFiles = async () => {
    try {
      const selected = await pickLocalFiles({
        title: t("files.pickUploadTitle"),
        initial_dir: downloadDir || null,
        multiple: true,
      });
      if (selected.length === 0) return;

      let successCount = 0;
      for (let i = 0; i < selected.length; i += 1) {
        const local = selected[i];
        const baseName = local.split(/[\\/]/).filter(Boolean).pop() ?? "upload.bin";
        const remoteTarget = joinRemotePath(currentPath, baseName);
        setBusyLabel(
          selected.length > 1
            ? t("files.busyUploadingBatch", {
                index: i + 1,
                total: selected.length,
                name: baseName,
              })
            : t("files.busyUploading", { name: baseName }),
        );
        try {
          await uploadRemoteFile(sessionId, local, remoteTarget);
          successCount += 1;
        } catch (err) {
          onNotify("error", t("toast.uploadFailed", { err: `${baseName}: ${String(err)}` }));
        }
      }

      if (successCount === 1 && selected.length === 1) {
        const baseName = selected[0].split(/[\\/]/).filter(Boolean).pop() ?? "file";
        onNotify("success", t("toast.uploadOk", { target: joinRemotePath(currentPath, baseName) }));
      } else if (successCount > 0) {
        onNotify(
          "success",
          t("toast.uploadBatchOk", { ok: successCount, total: selected.length }),
        );
      }
      if (successCount > 0) {
        await refresh(currentPath);
      }
    } catch (err) {
      onNotify("error", t("toast.pickerFailed", { err: String(err) }));
    } finally {
      setBusyLabel(null);
    }
  };

  const handlePickDownloadDir = async () => {
    try {
      const chosen = await pickLocalFolder({
        title: t("files.pickDownloadDirTitle"),
        initial_dir: downloadDir || null,
      });
      if (chosen) {
        onChangeDownloadDir(chosen);
        onNotify("success", t("toast.downloadDirUpdated", { path: chosen }));
      }
    } catch (err) {
      onNotify("error", t("toast.pickerFailed", { err: String(err) }));
    }
  };

  const handleOpenDownloadDir = async () => {
    if (!downloadDir.trim()) return;
    try {
      await openInFileManager(downloadDir);
    } catch (err) {
      onNotify("error", t("toast.openFolderFailed", { err: String(err) }));
    }
  };

  const handleDownload = async (entry: FileEntry) => {
    const remoteTarget = joinRemotePath(currentPath, entry.name);
    const cleanDir = downloadDir.trim().replace(/[\\/]+$/, "") || ".";
    const localTarget = `${cleanDir}\\${entry.name}`;
    setBusyLabel(t("files.busyDownloading", { name: entry.name }));
    try {
      const saved = await downloadRemoteFile(sessionId, remoteTarget, localTarget);
      onNotify("success", t("toast.downloadOk", { path: saved }), {
        label: t("toast.openLocation"),
        onClick: () => {
          void openInFileManager(saved).catch((e) =>
            onNotify("error", t("toast.openFolderFailed", { err: String(e) })),
          );
        },
      });
    } catch (err) {
      onNotify("error", t("toast.downloadFailed", { err: String(err) }));
    } finally {
      setBusyLabel(null);
    }
  };

  const handlePickAndInstallApk = async () => {
    try {
      const selected = await pickLocalFiles({
        title: t("files.pickApkTitle"),
        initial_dir: downloadDir || null,
        filters: [
          { name: t("files.filterApk"), pattern: "*.apk" },
          { name: t("files.filterAll"), pattern: "*.*" },
        ],
        multiple: false,
      });
      if (selected.length === 0) return;
      const local = selected[0];
      const baseName = local.split(/[\\/]/).filter(Boolean).pop() ?? "app.apk";
      setBusyLabel(t("files.busyInstallingApk", { name: baseName }));
      await installApkRemote(sessionId, "", local);
      onNotify("success", t("toast.apkPushOk", { path: baseName }));
    } catch (err) {
      onNotify("error", t("toast.apkInstallFailed", { err: String(err) }));
    } finally {
      setBusyLabel(null);
    }
  };

  const handleInstallRemoteApk = async (entry: FileEntry) => {
    const remoteTarget = joinRemotePath(currentPath, entry.name);
    setBusyLabel(t("files.busyInstallingApk", { name: entry.name }));
    try {
      await installApkRemote(sessionId, remoteTarget);
      onNotify("success", t("toast.remoteInstallTriggered", { target: remoteTarget }));
    } catch (err) {
      onNotify("error", t("toast.installFailed", { err: String(err) }));
    } finally {
      setBusyLabel(null);
    }
  };

  const handleDrawerKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
    e.stopPropagation();
    if (e.key === "Escape") {
      if (showFolderMenu) {
        setShowFolderMenu(false);
      } else if (editingPath) {
        setEditingPath(false);
        setPathInput(currentPath);
      } else if (showNewFolder) {
        setShowNewFolder(false);
      } else if (confirmDeleteName) {
        setConfirmDeleteName(null);
      } else {
        onClose();
      }
    }
  };

  const isBusy = busyLabel !== null;

  return (
    <div
      className="file-drawer"
      onClick={(e) => {
        e.stopPropagation();
        if (showFolderMenu) setShowFolderMenu(false);
      }}
      onKeyDown={handleDrawerKeyDown}
      onKeyUp={(e) => e.stopPropagation()}
    >
      {/* Header */}
      <div className="file-drawer-header">
        <div className="file-drawer-title">
          <Folder size={17} strokeWidth={2} className="text-cyan" />
          <span>{t("files.title", { platform })}</span>
          <span className="badge badge-platform">{entries.length}</span>
        </div>
        <button className="icon-btn" onClick={onClose} title={t("files.close")}>
          <X size={17} strokeWidth={2} />
        </button>
      </div>

      {/* Navigation + Breadcrumb + Mouse Folder Picker */}
      <div className="file-path-bar-wrap">
        <div className="file-path-bar">
          <button
            className="btn-secondary btn-sm"
            onClick={() => void refresh(parentRemotePath(currentPath, defaultRoot))}
            disabled={isBusy}
            title={t("files.parentDir")}
          >
            <ArrowUp size={15} strokeWidth={2} />
          </button>

          {editingPath ? (
            <input
              ref={pathInputRef}
              className="input-sm mono"
              value={pathInput}
              onChange={(e) => setPathInput(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter") {
                  setEditingPath(false);
                  void refresh(pathInput.trim() || defaultRoot);
                } else if (e.key === "Escape") {
                  setEditingPath(false);
                  setPathInput(currentPath);
                }
              }}
              onBlur={() => {
                setEditingPath(false);
                setPathInput(currentPath);
              }}
              placeholder={defaultRoot}
            />
          ) : (
            <div
              className="file-breadcrumbs mono"
              title={t("files.clickToEditPath")}
              onDoubleClick={() => setEditingPath(true)}
            >
              {breadcrumbs.map((crumb, idx) => (
                <React.Fragment key={`${crumb.path}-${idx}`}>
                  {idx > 0 && <ChevronRight size={13} className="crumb-sep" />}
                  <button
                    className={`crumb-btn ${idx === breadcrumbs.length - 1 ? "active" : ""}`}
                    onClick={() => void refresh(crumb.path)}
                  >
                    {crumb.label}
                  </button>
                </React.Fragment>
              ))}
            </div>
          )}

          <button
            className={`btn-secondary btn-sm ${showFolderMenu ? "active" : ""}`}
            onClick={(e) => {
              e.stopPropagation();
              setEditingPath(false);
              setShowFolderMenu((v) => !v);
            }}
            title={t("files.chooseRemoteDir")}
          >
            <ChevronDown size={15} strokeWidth={2} />
          </button>
          <button
            className={`btn-secondary btn-sm ${editingPath ? "active" : ""}`}
            onClick={() => {
              setShowFolderMenu(false);
              setEditingPath((v) => !v);
            }}
            title={t("files.editPath")}
          >
            <Edit3 size={14} strokeWidth={1.9} />
          </button>
          <button
            className="btn-secondary btn-sm"
            onClick={() => void refresh(currentPath)}
            disabled={loading}
            title={t("files.refreshDir")}
          >
            <RefreshCw size={15} strokeWidth={2} className={loading ? "spin" : ""} />
          </button>
        </div>

        {/* Mouse-Clickable Remote Directory Picker Dropdown */}
        {showFolderMenu && (
          <div className="folder-picker-menu" onClick={(e) => e.stopPropagation()}>
            <div className="folder-picker-section">
              <div className="folder-picker-heading">{t("files.quickLocations")}</div>
              <div className="folder-picker-list">
                {quickShortcuts.map((sc) => (
                  <button
                    key={sc.path}
                    className={`folder-picker-item ${currentPath === sc.path ? "active" : ""}`}
                    onClick={() => void refresh(sc.path)}
                  >
                    <Folder size={14} strokeWidth={2} className="text-cyan" />
                    <span className="truncate">{sc.label}</span>
                    <span className="folder-picker-path mono">{sc.path}</span>
                  </button>
                ))}
              </div>
            </div>

            {childFolders.length > 0 && (
              <div className="folder-picker-section">
                <div className="folder-picker-heading">
                  {t("files.subfoldersHere", { count: childFolders.length })}
                </div>
                <div className="folder-picker-list">
                  {childFolders.map((dir) => {
                    const nextPath = joinRemotePath(currentPath, dir.name);
                    return (
                      <button
                        key={dir.name}
                        className="folder-picker-item"
                        onClick={() => void refresh(nextPath)}
                      >
                        <Folder size={14} strokeWidth={2} className="text-amber" />
                        <span className="truncate">{dir.name}</span>
                      </button>
                    );
                  })}
                </div>
              </div>
            )}

            {recentPaths.length > 1 && (
              <div className="folder-picker-section">
                <div className="folder-picker-heading">{t("files.recentFolders")}</div>
                <div className="folder-picker-list">
                  {recentPaths.map((rp) => (
                    <button
                      key={rp}
                      className={`folder-picker-item ${currentPath === rp ? "active" : ""}`}
                      onClick={() => void refresh(rp)}
                    >
                      <Clock size={13} strokeWidth={2} className="text-muted" />
                      <span className="mono truncate">
                        {rp === "." ? t("files.rootDir") : rp}
                      </span>
                    </button>
                  ))}
                </div>
              </div>
            )}
          </div>
        )}
      </div>

      {/* Always-Clickable Android Quick Folder Pills */}
      {isAndroid && (
        <div className="file-shortcuts-bar">
          {quickShortcuts.map((sc) => {
            const active = currentPath === sc.path;
            return (
              <button
                key={sc.path}
                className={`shortcut-pill ${active ? "active" : ""}`}
                onClick={() => void refresh(sc.path)}
                disabled={isBusy}
                title={sc.path}
              >
                {sc.label}
              </button>
            );
          })}
        </div>
      )}

      {/* Mouse-First Primary Actions */}
      <div className="file-actions-panel">
        <div className="file-primary-actions">
          <button
            className="btn-primary btn-sm"
            disabled={isBusy}
            onClick={() => void handlePickAndUploadFiles()}
          >
            <Upload size={15} strokeWidth={2} />
            <span>{t("files.pickUploadBtn")}</span>
          </button>

          {isAndroid && (
            <button
              className="btn-accent btn-sm"
              disabled={isBusy}
              onClick={() => void handlePickAndInstallApk()}
            >
              <PackagePlus size={15} strokeWidth={2} />
              <span>{t("files.pickApkBtn")}</span>
            </button>
          )}

          <button
            className={`btn-secondary btn-sm ${showNewFolder ? "active" : ""}`}
            disabled={isBusy}
            onClick={() => setShowNewFolder((v) => !v)}
          >
            <FolderPlus size={15} strokeWidth={1.9} />
            <span>{t("files.newFolderBtn")}</span>
          </button>
        </div>

        {/* Collapsible New Folder Inline Form */}
        {showNewFolder && (
          <div className="file-action-row">
            <input
              ref={newFolderInputRef}
              className="input-sm"
              value={newFolderName}
              onChange={(e) => setNewFolderName(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && !e.nativeEvent.isComposing) {
                  void handleCreateDir();
                } else if (e.key === "Escape") {
                  setShowNewFolder(false);
                }
              }}
              placeholder={t("files.newFolderPlaceholder")}
            />
            <button
              className="btn-primary btn-sm"
              disabled={isBusy || !newFolderName.trim()}
              onClick={() => void handleCreateDir()}
            >
              <Check size={14} strokeWidth={2.2} />
              <span>{t("files.create")}</span>
            </button>
          </div>
        )}

        {/* Download Save Directory Picker Card */}
        <div className="download-dir-card">
          <div className="download-dir-meta">
            <span className="download-dir-label">
              <HardDrive size={13} strokeWidth={2} />
              <span>{t("files.downloadDirLabel")}</span>
            </span>
            <span className="download-dir-path mono" title={downloadDir}>
              {downloadDir || t("files.notSet")}
            </span>
          </div>
          <div className="row-actions">
            <button
              className="btn-secondary btn-xs"
              disabled={isBusy}
              onClick={() => void handlePickDownloadDir()}
              title={t("files.browseFolderTitle")}
            >
              <FolderOpen size={13} strokeWidth={2} />
              <span>{t("files.browse")}</span>
            </button>
            <button
              className="icon-btn"
              disabled={!downloadDir.trim()}
              onClick={() => void handleOpenDownloadDir()}
              title={t("files.openLocalFolder")}
            >
              <ExternalLink size={14} strokeWidth={1.9} />
            </button>
          </div>
        </div>

        {/* Search / Filter Row */}
        <div className="file-search-row">
          <Search size={14} className="file-search-icon" />
          <input
            className="file-search-input"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder={t("files.searchPlaceholder")}
          />
          {searchQuery && (
            <button
              className="icon-btn"
              onClick={() => setSearchQuery("")}
              title={t("files.clearSearch")}
            >
              <X size={13} />
            </button>
          )}
        </div>
      </div>

      {/* Active Transfer / Action Progress Strip */}
      {busyLabel && (
        <div className="file-busy-banner">
          <Loader2 size={14} className="spin" />
          <span className="truncate">{busyLabel}</span>
        </div>
      )}

      {/* Directory Listing */}
      <div className="file-table-wrap">
        {listError ? (
          <div className="file-error-box">
            <AlertCircle size={22} className="text-rose" />
            <div className="file-error-title">{t("files.loadErrorTitle")}</div>
            <div className="file-error-msg mono">{listError}</div>
            {isAndroid && connectionKind === "LanTls" && (
              <div className="file-error-tip">{t("files.androidStorageTip")}</div>
            )}
            <div className="row-actions">
              <button className="btn-secondary btn-sm" onClick={() => void refresh(currentPath)}>
                <RefreshCw size={13} />
                <span>{t("files.retry")}</span>
              </button>
              <button className="btn-primary btn-sm" onClick={() => void refresh(".")}>
                <span>{t("files.goToRoot")}</span>
              </button>
            </div>
          </div>
        ) : filteredEntries.length === 0 ? (
          <div className="empty-hint">
            {loading
              ? t("files.loading")
              : searchQuery.trim()
                ? t("files.noSearchMatches")
                : t("files.empty")}
          </div>
        ) : (
          <table className="file-table">
            <thead>
              <tr>
                <th>{t("files.colName")}</th>
                <th>{t("files.colSize")}</th>
                <th className="col-actions-th">{t("files.colActions")}</th>
              </tr>
            </thead>
            <tbody>
              {filteredEntries.map((entry) => {
                const isConfirming = confirmDeleteName === entry.name;
                return (
                  <tr key={entry.name}>
                    <td>
                      {entry.is_dir ? (
                        <button
                          className="file-dir-link"
                          onClick={() => void refresh(joinRemotePath(currentPath, entry.name))}
                        >
                          <Folder size={15} strokeWidth={1.9} className="text-amber" />
                          <span className="truncate" title={entry.name}>
                            {entry.name}
                          </span>
                        </button>
                      ) : (
                        <div className="file-item-name" title={entry.name}>
                          {renderFileIcon(entry.name)}
                          <span className="truncate">{entry.name}</span>
                        </div>
                      )}
                    </td>
                    <td className="mono text-muted file-size-cell">
                      {entry.is_dir ? "—" : formatBytes(entry.size)}
                    </td>
                    <td>
                      {isConfirming ? (
                        <div className="row-actions row-actions-end">
                          <button
                            className="btn-danger btn-xs"
                            disabled={isBusy}
                            onClick={() => void handleDelete(entry)}
                          >
                            {t("files.confirmDelete")}
                          </button>
                          <button
                            className="btn-ghost btn-xs"
                            onClick={() => setConfirmDeleteName(null)}
                          >
                            {t("quality.cancel")}
                          </button>
                        </div>
                      ) : (
                        <div className="row-actions row-actions-end">
                          {!entry.is_dir && (
                            <button
                              className="icon-btn"
                              title={t("files.downloadToLocal")}
                              disabled={isBusy}
                              onClick={() => void handleDownload(entry)}
                            >
                              <Download size={15} strokeWidth={1.9} />
                            </button>
                          )}
                          {isAndroid &&
                            !entry.is_dir &&
                            entry.name.toLowerCase().endsWith(".apk") && (
                              <button
                                className="icon-btn text-emerald"
                                title={t("files.installThisApk")}
                                disabled={isBusy}
                                onClick={() => void handleInstallRemoteApk(entry)}
                              >
                                <PackagePlus size={15} strokeWidth={1.9} />
                              </button>
                            )}
                          <button
                            className="icon-btn text-rose"
                            title={t("files.delete")}
                            disabled={isBusy}
                            onClick={() => setConfirmDeleteName(entry.name)}
                          >
                            <Trash2 size={15} strokeWidth={1.9} />
                          </button>
                        </div>
                      )}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </div>

      {/* Subtle Drag-Drop Footer Hint */}
      <div className="file-drawer-footer">
        <Upload size={13} strokeWidth={1.9} className="text-cyan" />
        <span>{isAndroid ? t("files.dropHintAndroid") : t("files.dropHintGeneric")}</span>
      </div>
    </div>
  );
};
