import React, { useEffect } from "react";
import {
  Camera,
  Download,
  ExternalLink,
  FolderOpen,
  RotateCcw,
  Settings,
  ShieldCheck,
  Video,
  X,
} from "lucide-react";
import { openInFileManager, pickLocalFolder } from "../api/tauri";
import { useI18n } from "../i18n/I18nContext";
import type { DefaultLocalPaths, LocalPathPrefs, NotifyFn } from "../types/ipc";

interface SettingsModalProps {
  paths: LocalPathPrefs;
  defaults: DefaultLocalPaths | null;
  hostRunning: boolean;
  onChangePaths: (next: LocalPathPrefs) => void;
  onClose: () => void;
  onNotify: NotifyFn;
}

export const SettingsModal: React.FC<SettingsModalProps> = ({
  paths,
  defaults,
  hostRunning,
  onChangePaths,
  onClose,
  onNotify,
}) => {
  const { t } = useI18n();

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onClose]);

  const pickFor = async (key: keyof LocalPathPrefs, title: string) => {
    try {
      const chosen = await pickLocalFolder({
        title,
        initial_dir: paths[key] || null,
      });
      if (chosen) {
        onChangePaths({ ...paths, [key]: chosen });
      }
    } catch (err) {
      onNotify("error", t("toast.pickerFailed", { err: String(err) }));
    }
  };

  const openDir = async (dir: string) => {
    if (!dir.trim()) return;
    try {
      await openInFileManager(dir);
    } catch (err) {
      onNotify("error", t("toast.openFolderFailed", { err: String(err) }));
    }
  };

  const handleReset = () => {
    if (!defaults) return;
    onChangePaths({
      downloadsDir: defaults.downloads_dir,
      snapshotsDir: defaults.snapshots_dir,
      recordingsDir: defaults.recordings_dir,
      hostFileRoot: defaults.host_file_root,
    });
    onNotify("info", t("settings.resetDone"));
  };

  const rows: Array<{
    key: keyof LocalPathPrefs;
    label: string;
    desc: string;
    icon: React.ReactNode;
    pickerTitle: string;
  }> = [
    {
      key: "downloadsDir",
      label: t("settings.downloadsLabel"),
      desc: t("settings.downloadsDesc"),
      icon: <Download size={16} strokeWidth={2} className="text-cyan" />,
      pickerTitle: t("files.pickDownloadDirTitle"),
    },
    {
      key: "snapshotsDir",
      label: t("settings.snapshotsLabel"),
      desc: t("settings.snapshotsDesc"),
      icon: <Camera size={16} strokeWidth={2} className="text-emerald" />,
      pickerTitle: t("settings.pickSnapshotsTitle"),
    },
    {
      key: "recordingsDir",
      label: t("settings.recordingsLabel"),
      desc: t("settings.recordingsDesc"),
      icon: <Video size={16} strokeWidth={2} className="text-violet" />,
      pickerTitle: t("settings.pickRecordingsTitle"),
    },
    {
      key: "hostFileRoot",
      label: t("settings.hostRootLabel"),
      desc: hostRunning ? t("settings.hostRootRestartHint") : t("settings.hostRootDesc"),
      icon: <ShieldCheck size={16} strokeWidth={2} className="text-amber" />,
      pickerTitle: t("settings.pickHostRootTitle"),
    },
  ];

  return (
    <div
      className="modal-backdrop"
      onClick={onClose}
      onKeyDown={(e) => e.stopPropagation()}
      onKeyUp={(e) => e.stopPropagation()}
    >
      <div className="modal-card modal-card-wide" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <div className="modal-title">
            <Settings size={17} strokeWidth={2} className="text-cyan" />
            <span>{t("settings.title")}</span>
          </div>
          <button className="icon-btn" onClick={onClose} title={t("files.close")}>
            <X size={17} strokeWidth={2} />
          </button>
        </div>

        <div className="modal-body settings-list">
          {rows.map((row) => (
            <div key={row.key} className="settings-path-item">
              <div className="settings-path-head">
                <div className="settings-path-label">
                  {row.icon}
                  <div>
                    <div className="settings-item-title">{row.label}</div>
                    <div className="settings-item-desc">{row.desc}</div>
                  </div>
                </div>
                <div className="row-actions">
                  <button
                    className="btn-secondary btn-xs"
                    onClick={() => void pickFor(row.key, row.pickerTitle)}
                  >
                    <FolderOpen size={13} strokeWidth={2} />
                    <span>{t("files.browse")}</span>
                  </button>
                  <button
                    className="icon-btn"
                    disabled={!paths[row.key]?.trim()}
                    onClick={() => void openDir(paths[row.key])}
                    title={t("files.openLocalFolder")}
                  >
                    <ExternalLink size={14} strokeWidth={1.9} />
                  </button>
                </div>
              </div>
              <div className="settings-path-value mono" title={paths[row.key]}>
                {paths[row.key] || t("files.notSet")}
              </div>
            </div>
          ))}
        </div>

        <div className="modal-footer">
          {defaults && (
            <button className="btn-ghost btn-sm" onClick={handleReset}>
              <RotateCcw size={14} strokeWidth={2} />
              <span>{t("settings.resetDefaults")}</span>
            </button>
          )}
          <button className="btn-primary btn-sm" onClick={onClose}>
            {t("settings.done")}
          </button>
        </div>
      </div>
    </div>
  );
};
