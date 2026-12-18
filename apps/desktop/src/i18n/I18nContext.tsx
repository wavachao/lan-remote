import React, { createContext, useCallback, useContext, useEffect, useMemo, useState } from "react";
import {
  translations,
  type Locale,
  type LocalePreference,
  type TranslationKey,
} from "./translations";

const STORAGE_KEY = "rc.locale";

function detectSystemLocale(): Locale {
  if (typeof navigator === "undefined") return "zh-CN";
  const lang = (navigator.language || "zh-CN").toLowerCase();
  return lang.startsWith("zh") ? "zh-CN" : "en";
}

function readStoredPreference(): LocalePreference {
  try {
    const raw = window.localStorage.getItem(STORAGE_KEY);
    if (raw === "zh-CN" || raw === "en" || raw === "system") {
      return raw;
    }
  } catch {
    // Ignore storage access errors
  }
  return "system";
}

export type TranslateParams = Record<string, string | number>;

interface I18nContextValue {
  preference: LocalePreference;
  locale: Locale;
  setPreference: (pref: LocalePreference) => void;
  toggleLocale: () => void;
  t: (key: TranslationKey, params?: TranslateParams) => string;
}

const I18nContext = createContext<I18nContextValue | null>(null);

export const I18nProvider: React.FC<{ children: React.ReactNode }> = ({ children }) => {
  const [preference, setPreferenceState] = useState<LocalePreference>(readStoredPreference);
  const [systemLocale, setSystemLocale] = useState<Locale>(detectSystemLocale);

  useEffect(() => {
    const onLangChange = () => setSystemLocale(detectSystemLocale());
    window.addEventListener("languagechange", onLangChange);
    return () => window.removeEventListener("languagechange", onLangChange);
  }, []);

  const locale: Locale = preference === "system" ? systemLocale : preference;

  useEffect(() => {
    document.documentElement.lang = locale;
    document.title = translations[locale]["app.title"];
  }, [locale]);

  const setPreference = useCallback((pref: LocalePreference) => {
    setPreferenceState(pref);
    try {
      window.localStorage.setItem(STORAGE_KEY, pref);
    } catch {
      // Ignore storage errors
    }
  }, []);

  const toggleLocale = useCallback(() => {
    setPreference(locale === "zh-CN" ? "en" : "zh-CN");
  }, [locale, setPreference]);

  const t = useCallback(
    (key: TranslationKey, params?: TranslateParams): string => {
      const table = translations[locale];
      let text: string = table[key] ?? translations["en"][key] ?? key;
      if (params) {
        for (const [k, v] of Object.entries(params)) {
          text = text.replaceAll(`{${k}}`, String(v));
        }
      }
      return text;
    },
    [locale],
  );

  const value = useMemo<I18nContextValue>(
    () => ({ preference, locale, setPreference, toggleLocale, t }),
    [preference, locale, setPreference, toggleLocale, t],
  );

  return <I18nContext.Provider value={value}>{children}</I18nContext.Provider>;
};

export function useI18n(): I18nContextValue {
  const ctx = useContext(I18nContext);
  if (!ctx) {
    throw new Error("useI18n must be used within an I18nProvider");
  }
  return ctx;
}
