import React, { useEffect, useRef, useState } from "react";
import { KeyRound, Plug, X } from "lucide-react";
import { useI18n } from "../i18n/I18nContext";

interface PinPromptModalProps {
  deviceName: string;
  endpoint: string;
  connecting: boolean;
  onSubmit: (pin: string) => void;
  onCancel: () => void;
}

export const PinPromptModal: React.FC<PinPromptModalProps> = ({
  deviceName,
  endpoint,
  connecting,
  onSubmit,
  onCancel,
}) => {
  const { t } = useI18n();
  const [pin, setPin] = useState<string>("");
  const inputRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    window.setTimeout(() => inputRef.current?.focus(), 30);
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") onCancel();
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onCancel]);

  const handleSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    const cleaned = pin.trim();
    if (!cleaned) return;
    onSubmit(cleaned);
  };

  return (
    <div
      className="modal-backdrop"
      onClick={onCancel}
      onKeyDown={(e) => e.stopPropagation()}
      onKeyUp={(e) => e.stopPropagation()}
    >
      <div className="modal-card" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <div className="modal-title">
            <KeyRound size={17} strokeWidth={2} className="text-cyan" />
            <span>{t("pinModal.title")}</span>
          </div>
          <button className="icon-btn" onClick={onCancel} title={t("files.close")}>
            <X size={17} strokeWidth={2} />
          </button>
        </div>

        <form onSubmit={handleSubmit}>
          <div className="modal-body">
            <div className="pin-modal-desc">
              {t("pinModal.desc", { name: deviceName, endpoint })}
            </div>
            <input
              ref={inputRef}
              className="input-sm mono pin-modal-input"
              value={pin}
              onChange={(e) => setPin(e.target.value)}
              placeholder={t("pinModal.placeholder")}
              maxLength={12}
              autoComplete="off"
            />
          </div>
          <div className="modal-footer">
            <button type="button" className="btn-secondary btn-sm" onClick={onCancel}>
              {t("quality.cancel")}
            </button>
            <button
              type="submit"
              className="btn-primary btn-sm"
              disabled={connecting || !pin.trim()}
            >
              <Plug size={14} strokeWidth={2} />
              <span>{connecting ? t("sidebar.connecting") : t("sidebar.connect")}</span>
            </button>
          </div>
        </form>
      </div>
    </div>
  );
};
