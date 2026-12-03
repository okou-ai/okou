import type { GoogleDrivePickerConfig } from "@okouai/api-contracts/contracts/google-drive-picker";
import type { SupportedLocale } from "../i18n/resources.ts";
import { createDeferredPromise } from "../signals/utils.ts";

export type { GoogleDrivePickerConfig };

const PICKER_LOCALES = Object.freeze<
  Record<SupportedLocale, google.picker.Locales>
>({
  "en-US": "en",
  "de-DE": "de",
  "es-ES": "es",
  "fr-FR": "fr",
  "hi-IN": "hi",
  "id-ID": "id",
  "it-IT": "it",
  "ja-JP": "ja",
  "ko-KR": "ko",
  "pt-BR": "pt-BR",
  "zh-Hans": "zh-CN",
  "zh-Hant": "zh-TW",
});

export function isGoogleDriveUrl(url: string): boolean {
  return /^https:\/\/(?:drive|docs)\.google\.com\//iu.test(url);
}

export interface DriveReference {
  readonly url: string;
  readonly name: string;
  readonly mimeType: string;
}

export const DRIVE_REFERENCE_NODE = "driveReference";

export function driveReferenceFromAttrs(
  attrs: Record<string, unknown>,
): DriveReference | null {
  const { url, name, mimeType } = attrs;
  return typeof url === "string" &&
    isGoogleDriveUrl(url) &&
    typeof name === "string" &&
    name.length > 0 &&
    typeof mimeType === "string"
    ? { url, name, mimeType }
    : null;
}

export function driveReferenceDraftText(reference: DriveReference): string {
  const name = reference.name
    .replace(/[\r\n]/gu, " ")
    .replace(/[\\[\]]/gu, String.raw`\$&`);
  const url = reference.url.replaceAll("<", "%3C").replaceAll(">", "%3E");
  const mimeType = /^[\w.+-]+\/[\w.+-]+$/u.test(reference.mimeType)
    ? reference.mimeType
    : "";
  return `[${name}](<${url}> "drive:${mimeType}")`;
}

export function splitDriveReferenceDraftText(text: string) {
  const content: { type: string; text?: string; attrs?: DriveReference }[] = [];
  let offset = 0;
  for (const match of text.matchAll(
    /\[((?:\\.|[^[\]\\])+)\]\(<(https:\/\/(?:drive|docs)\.google\.com\/[^<>\s]+)> "drive:([\w./+-]*)"\)/giu,
  )) {
    const [token, label, url, mimeType] = match;
    const start = match.index;
    if (start > offset) {
      content.push({ type: "text", text: text.slice(offset, start) });
    }
    content.push({
      type: DRIVE_REFERENCE_NODE,
      attrs: { url, name: label.replace(/\\(.)/gu, "$1"), mimeType },
    });
    offset = start + token.length;
  }
  if (offset < text.length) {
    content.push({ type: "text", text: text.slice(offset) });
  }
  return content;
}

function selectedDriveUrl(file: google.picker.DocumentObject): string {
  const url = new URL(
    file.url && isGoogleDriveUrl(file.url)
      ? file.url
      : `https://drive.google.com/file/d/${encodeURIComponent(file.id)}/view`,
  );
  if (file.resourceKey && !url.searchParams.has("resourcekey")) {
    url.searchParams.set("resourcekey", file.resourceKey);
  }
  return url.href;
}

/** Resolves false when the browser cannot load the script. */
async function loadScript(src: string, signal: AbortSignal): Promise<boolean> {
  signal.throwIfAborted();
  const loaded = createDeferredPromise<boolean>({ rejection: "owner" }, signal);
  const script = document.createElement("script");
  const cleanup = () => {
    script.remove();
    signal.removeEventListener("abort", cleanup);
  };
  signal.addEventListener("abort", cleanup, { once: true });
  script.src = src;
  script.async = true;
  script.addEventListener(
    "load",
    () => {
      cleanup();
      loaded.resolve(true);
    },
    { once: true, signal },
  );
  script.addEventListener(
    "error",
    () => {
      cleanup();
      loaded.resolve(false);
    },
    { once: true, signal },
  );
  document.head.append(script);
  return await loaded.promise;
}

/**
 * Resolves false when this browser cannot load Google's Picker SDK, so only a
 * selection waiting for it reports the failure.
 */
export async function loadGoogleDrivePicker(
  signal: AbortSignal,
): Promise<boolean> {
  if (
    typeof gapi === "undefined" &&
    !(await loadScript("https://apis.google.com/js/api.js", signal))
  ) {
    return false;
  }
  signal.throwIfAborted();
  if (typeof google !== "undefined" && google.picker) {
    return true;
  }
  const loaded = createDeferredPromise<boolean>({ rejection: "owner" }, signal);
  const settle = (available: boolean) => {
    if (!loaded.settled()) {
      loaded.resolve(available);
    }
  };
  gapi.load("picker", {
    callback: () => {
      settle(true);
    },
    onerror: () => {
      settle(false);
    },
    timeout: 10_000,
    ontimeout: () => {
      settle(false);
    },
  });
  return await loaded.promise;
}

/** Only selected links are returned; the token is never persisted. */
export async function pickGoogleDriveFiles(
  config: GoogleDrivePickerConfig,
  accessToken: string,
  locale: SupportedLocale,
  signal: AbortSignal,
  onOpened: () => void,
): Promise<readonly DriveReference[] | null> {
  signal.throwIfAborted();
  const selected = createDeferredPromise<readonly DriveReference[] | null>(
    { rejection: "owner" },
    signal,
  );
  let picker: google.picker.Picker | undefined;
  const cleanup = () => {
    picker?.dispose();
    picker = undefined;
    signal.removeEventListener("abort", cleanup);
  };
  const fail = () => {
    if (selected.settled()) {
      return;
    }
    selected.reject(
      new Error(
        "Google Drive authorization or file selection was not completed",
      ),
    );
    cleanup();
  };
  const finish = (files: readonly DriveReference[] | null) => {
    if (selected.settled()) {
      return;
    }
    selected.resolve(files);
    cleanup();
  };
  signal.addEventListener("abort", cleanup, { once: true });
  const files = new google.picker.DocsView(google.picker.ViewId.DOCS)
    .setIncludeFolders(true)
    .setSelectFolderEnabled(false)
    .setMode(google.picker.DocsViewMode.LIST);
  const sharedDrives = new google.picker.DocsView(google.picker.ViewId.DOCS)
    .setEnableDrives(true)
    .setIncludeFolders(true)
    .setSelectFolderEnabled(false)
    .setMode(google.picker.DocsViewMode.LIST);
  picker = new google.picker.PickerBuilder()
    .setAppId(config.appId)
    .setDeveloperKey(config.developerKey)
    .setOAuthToken(accessToken)
    .setOrigin(window.location.origin)
    .setLocale(PICKER_LOCALES[locale])
    .enableFeature(google.picker.Feature.MULTISELECT_ENABLED)
    .addView(files)
    .addView(sharedDrives)
    .setCallback((result) => {
      if (result.action === google.picker.Action.CANCEL) {
        finish(null);
      } else if (result.action === google.picker.Action.PICKED) {
        if (!result.docs) {
          fail();
          return;
        }
        finish(
          result.docs.map((file) => {
            return {
              url: selectedDriveUrl(file),
              name: file.name || file.id,
              mimeType: file.mimeType ?? "",
            };
          }),
        );
      }
    })
    .build();
  picker.setVisible(true);
  onOpened();
  return await selected.promise;
}
