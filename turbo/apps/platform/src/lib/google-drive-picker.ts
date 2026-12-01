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

export interface PickedGoogleDriveFile {
  readonly id: string;
  readonly name: string;
  readonly mimeType: string | undefined;
}

async function loadScript(src: string, signal: AbortSignal): Promise<void> {
  signal.throwIfAborted();
  const loaded = createDeferredPromise<void>({ rejection: "owner" }, signal);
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
      loaded.resolve();
    },
    { once: true, signal },
  );
  script.addEventListener(
    "error",
    () => {
      cleanup();
      loaded.reject(new Error("Google Picker could not be loaded"));
    },
    { once: true, signal },
  );
  document.head.append(script);
  await loaded.promise;
}

export async function loadGoogleDrivePicker(
  signal: AbortSignal,
): Promise<void> {
  if (typeof gapi === "undefined") {
    await loadScript("https://apis.google.com/js/api.js", signal);
  }
  if (typeof google === "undefined" || !google.accounts?.oauth2) {
    await loadScript("https://accounts.google.com/gsi/client", signal);
  }
  signal.throwIfAborted();
  if (google.picker) {
    return;
  }
  const loaded = createDeferredPromise<void>({ rejection: "owner" }, signal);
  const fail = () => {
    if (!loaded.settled()) {
      loaded.reject(new Error("Google Picker could not be loaded"));
    }
  };
  gapi.load("picker", {
    callback: () => {
      if (!loaded.settled()) {
        loaded.resolve();
      }
    },
    onerror: fail,
    timeout: 10_000,
    ontimeout: fail,
  });
  await loaded.promise;
}

/** The token stays in this browser callback; only selected metadata leaves it. */
export async function pickGoogleDriveFiles(
  config: GoogleDrivePickerConfig,
  locale: SupportedLocale,
  signal: AbortSignal,
): Promise<readonly PickedGoogleDriveFile[] | null> {
  signal.throwIfAborted();
  const selected = createDeferredPromise<
    readonly PickedGoogleDriveFile[] | null
  >({ rejection: "owner" }, signal);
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
  const finish = (files: readonly PickedGoogleDriveFile[] | null) => {
    if (selected.settled()) {
      return;
    }
    selected.resolve(files);
    cleanup();
  };
  signal.addEventListener("abort", cleanup, { once: true });
  const client = google.accounts.oauth2.initTokenClient({
    client_id: config.clientId,
    scope: "https://www.googleapis.com/auth/drive.file",
    include_granted_scopes: false,
    callback: (response) => {
      if (selected.settled()) {
        return;
      }
      if (
        response.error ||
        !google.accounts.oauth2.hasGrantedAllScopes(
          response,
          "https://www.googleapis.com/auth/drive.file",
        )
      ) {
        fail();
        return;
      }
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
        .setOAuthToken(response.access_token)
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
                  id: file.id,
                  name: file.name ?? file.id,
                  mimeType: file.mimeType,
                };
              }),
            );
          }
        })
        .build();
      picker.setVisible(true);
    },
    error_callback: fail,
  });
  // Run before the first await, while the Open picker click owns user activation.
  client.requestAccessToken({ prompt: "select_account" });
  return await selected.promise;
}
