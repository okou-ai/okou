import {
  createInstance,
  type i18n as I18nInstance,
  type Resource,
} from "i18next";
import { initReactI18next } from "react-i18next";
import { ASSISTANT_NAME, BRAND_NAME } from "../signals/branding.ts";
import {
  DEFAULT_LOCALE,
  DEFAULT_NAMESPACE,
  loadLocaleResources,
  SUPPORTED_LOCALES,
  type LocaleResourceNamespace,
  type LocaleResources,
  type SupportedLocale,
} from "./resources.ts";

export const i18n: I18nInstance = createInstance().use(initReactI18next);

// bootstrap$ awaits initializeI18n before rendering production callers.
export function currentLocale(): string {
  return i18n.resolvedLanguage ?? i18n.language;
}

interface InitialLocaleResources {
  readonly locale: SupportedLocale;
  readonly resources: Resource;
}

export async function loadInitialLocaleResources(
  locale: SupportedLocale,
  signal?: AbortSignal,
): Promise<InitialLocaleResources> {
  const fallbackResources = await loadLocaleResources(DEFAULT_LOCALE, signal);
  if (locale === DEFAULT_LOCALE) {
    return {
      locale,
      resources: { [DEFAULT_LOCALE]: fallbackResources },
    };
  }

  const localizedResources = await loadLocaleResources(locale, signal);
  return {
    locale,
    resources: {
      [DEFAULT_LOCALE]: fallbackResources,
      [locale]: localizedResources,
    },
  };
}

export async function initializeI18nWithResources(
  initial: InitialLocaleResources,
  signal?: AbortSignal,
): Promise<SupportedLocale> {
  signal?.throwIfAborted();
  const targetLocales = Object.keys(initial.resources);
  const loadedLocales = Object.keys(i18n.store?.data ?? {});
  if (
    i18n.isInitialized &&
    i18n.language === initial.locale &&
    loadedLocales.length === targetLocales.length &&
    targetLocales.every((locale) => {
      return i18n.hasResourceBundle(locale, DEFAULT_NAMESPACE);
    })
  ) {
    return initial.locale;
  }
  await i18n.init({
    react: { bindI18nStore: "added" },
    defaultNS: DEFAULT_NAMESPACE,
    enableSelector: true,
    fallbackLng: DEFAULT_LOCALE,
    interpolation: {
      defaultVariables: {
        assistantName: ASSISTANT_NAME,
        brandName: BRAND_NAME,
      },
      escapeValue: false,
    },
    lng: initial.locale,
    resources: initial.resources,
    returnNull: false,
    supportedLngs: SUPPORTED_LOCALES,
  });
  signal?.throwIfAborted();
  return initial.locale;
}

// Keep the original bundle in the same i18next store as its active copy.
// A fresh initialization therefore also resets the opt-in. i18next merges
// whole translated entries before interpolation and returnObjects lookups.
const ORIGINAL_NAMESPACE = "originalWorkflowLabels";

function enableSkillLabels(locale: string, common: LocaleResourceNamespace) {
  i18n.addResourceBundle(locale, ORIGINAL_NAMESPACE, common);
  // A deep merge mutates its destination. Give it a private copy so it
  // cannot modify the statically imported English fallback.
  i18n.addResourceBundle(locale, DEFAULT_NAMESPACE, common);
  const labels = common.workflowAsSkills;
  if (typeof labels === "object") {
    i18n.addResourceBundle(locale, DEFAULT_NAMESPACE, labels, true, true);
  }
}

export function setWorkflowAsSkills(enabled: boolean) {
  if (enabled === i18n.hasResourceBundle(DEFAULT_LOCALE, ORIGINAL_NAMESPACE)) {
    return;
  }
  for (const locale of Object.keys(i18n.store.data)) {
    if (enabled) {
      enableSkillLabels(
        locale,
        i18n.getResourceBundle(locale, DEFAULT_NAMESPACE),
      );
    } else {
      i18n.addResourceBundle(
        locale,
        DEFAULT_NAMESPACE,
        i18n.getResourceBundle(locale, ORIGINAL_NAMESPACE),
      );
      i18n.removeResourceBundle(locale, ORIGINAL_NAMESPACE);
    }
  }
}

function addLocaleResources(
  locale: SupportedLocale,
  resources: LocaleResources,
): void {
  if (i18n.hasResourceBundle(DEFAULT_LOCALE, ORIGINAL_NAMESPACE)) {
    enableSkillLabels(locale, resources.common);
  } else {
    i18n.addResourceBundle(locale, DEFAULT_NAMESPACE, resources.common);
  }
}

export function loadI18nLanguageResources(
  locale: SupportedLocale,
  signal?: AbortSignal,
): Promise<LocaleResources | undefined> {
  return !i18n.hasResourceBundle(locale, "common")
    ? loadLocaleResources(locale, signal)
    : Promise.resolve(undefined);
}

export async function changeI18nLanguageWithResources(
  locale: SupportedLocale,
  resources: LocaleResources | undefined,
  signal?: AbortSignal,
): Promise<void> {
  signal?.throwIfAborted();
  if (resources) {
    addLocaleResources(locale, resources);
  }
  await i18n.changeLanguage(locale);
  signal?.throwIfAborted();
}
