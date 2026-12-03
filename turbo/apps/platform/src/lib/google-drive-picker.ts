import type { GoogleDrivePickerConfig } from "@okouai/api-contracts/contracts/google-drive-picker";
import { MAX_ATTACHMENT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import type { SupportedLocale } from "../i18n/resources.ts";
import { createDeferredPromise } from "../signals/utils.ts";
import { fetchResource } from "./resource-fetch.ts";
import { now } from "./time.ts";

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

export interface PickedGoogleDriveFile {
  readonly id: string;
  readonly name: string;
  readonly mimeType: string | undefined;
  readonly resourceKey: string | undefined;
  readonly sizeBytes: number | undefined;
}

function googleWorkspaceExport(mimeType: string | undefined) {
  switch (mimeType) {
    case "application/vnd.google-apps.document": {
      return {
        extension: "docx",
        mimeType:
          "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
      };
    }
    case "application/vnd.google-apps.spreadsheet": {
      return {
        extension: "xlsx",
        mimeType:
          "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      };
    }
    case "application/vnd.google-apps.presentation": {
      return {
        extension: "pptx",
        mimeType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      };
    }
    default: {
      return undefined;
    }
  }
}

export function googleDriveAttachmentMetadata(file: PickedGoogleDriveFile) {
  const format = googleWorkspaceExport(file.mimeType);
  const name =
    format && !file.name.toLowerCase().endsWith(`.${format.extension}`)
      ? `${file.name}.${format.extension}`
      : file.name;
  return { name, type: format?.mimeType ?? file.mimeType ?? "" };
}

export async function downloadGoogleDriveAttachment(
  file: PickedGoogleDriveFile,
  accessToken: string,
  signal: AbortSignal,
): Promise<File | "too-large"> {
  if (!/^[a-zA-Z0-9_-]+$/u.test(file.id)) {
    throw new Error("Invalid Google Drive file ID");
  }
  const { name, type } = googleDriveAttachmentMetadata(file);
  const format = googleWorkspaceExport(file.mimeType);
  if (
    !format &&
    file.sizeBytes !== undefined &&
    file.sizeBytes > MAX_ATTACHMENT_UPLOAD_BYTES
  ) {
    return "too-large";
  }
  const url = new URL(`https://www.googleapis.com/drive/v3/files/${file.id}`);
  if (format) {
    url.pathname += "/export";
    url.searchParams.set("mimeType", format.mimeType);
  } else {
    url.searchParams.set("alt", "media");
    url.searchParams.set("supportsAllDrives", "true");
  }

  const headers = new Headers({ Authorization: `Bearer ${accessToken}` });
  if (file.resourceKey) {
    headers.set("X-Goog-Drive-Resource-Keys", `${file.id}/${file.resourceKey}`);
  }
  const response = await fetchResource(
    url,
    { headers, cache: "no-store" },
    signal,
  );
  if (!response.ok) {
    throw new Error(
      `Google Drive could not provide the selected file (${response.status})`,
    );
  }
  if (
    Number(response.headers.get("content-length")) > MAX_ATTACHMENT_UPLOAD_BYTES
  ) {
    await response.body?.cancel();
    return "too-large";
  }
  const blob = await response.blob();
  signal.throwIfAborted();
  return blob.size > MAX_ATTACHMENT_UPLOAD_BYTES
    ? "too-large"
    : new File([blob], name, { type: type || blob.type });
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
  if (
    (typeof google === "undefined" || !google.accounts?.oauth2) &&
    !(await loadScript("https://accounts.google.com/gsi/client", signal))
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

export interface GoogleDriveAuthorization {
  readonly accessToken: string;
  readonly expiresAt: number;
}

const DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file";

async function authorizeGoogleDrive(
  clientId: string,
  accountEmail: string | undefined,
  signal: AbortSignal,
): Promise<GoogleDriveAuthorization | null> {
  const authorization = createDeferredPromise<GoogleDriveAuthorization | null>(
    { rejection: "owner" },
    signal,
  );
  const fail = () => {
    authorization.reject(
      new Error("Google Drive authorization was not completed"),
    );
  };
  const client = google.accounts.oauth2.initTokenClient({
    client_id: clientId,
    scope: DRIVE_FILE_SCOPE,
    include_granted_scopes: false,
    ...(accountEmail ? { login_hint: accountEmail } : {}),
    callback: (response) => {
      if (authorization.settled()) {
        return;
      }
      if (
        response.error ||
        !response.access_token ||
        !google.accounts.oauth2.hasGrantedAllScopes(response, DRIVE_FILE_SCOPE)
      ) {
        fail();
        return;
      }
      authorization.resolve({
        accessToken: response.access_token,
        expiresAt: now() + Number(response.expires_in) * 1000,
      });
    },
    error_callback: (error) => {
      if (authorization.settled()) {
        return;
      }
      if (error.type === "popup_closed") {
        authorization.resolve(null);
      } else {
        fail();
      }
    },
  });
  client.requestAccessToken({ prompt: accountEmail ? "" : "select_account" });
  return await authorization.promise;
}

async function verifyGoogleDriveAccount(
  accountEmail: string,
  accessToken: string,
  signal: AbortSignal,
): Promise<void> {
  // The Google login hint can be ignored. Verify the granted account before
  // displaying its files or remembering it as the chosen connection.
  const response = await fetchResource(
    "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)",
    {
      headers: { Authorization: `Bearer ${accessToken}` },
      cache: "no-store",
      redirect: "error",
    },
    signal,
  );
  if (!response.ok) {
    throw new Error(
      `Google Drive could not confirm the selected account (${response.status})`,
    );
  }
  const account: { readonly user?: { readonly emailAddress?: string } } =
    await response.json();
  if (
    account.user?.emailAddress?.toLowerCase() !== accountEmail.toLowerCase()
  ) {
    throw new Error("Google Drive authorized a different account");
  }
}

async function openGoogleDriveFilePicker(
  config: GoogleDrivePickerConfig,
  locale: SupportedLocale,
  accessToken: string,
  onOpen: (() => void) | undefined,
  signal: AbortSignal,
): Promise<readonly PickedGoogleDriveFile[] | null> {
  const selected = createDeferredPromise<
    readonly PickedGoogleDriveFile[] | null
  >({ rejection: "owner" }, signal);
  const files = new google.picker.DocsView(google.picker.ViewId.DOCS)
    .setIncludeFolders(true)
    .setSelectFolderEnabled(false)
    .setMode(google.picker.DocsViewMode.LIST);
  const sharedDrives = new google.picker.DocsView(google.picker.ViewId.DOCS)
    .setEnableDrives(true)
    .setIncludeFolders(true)
    .setSelectFolderEnabled(false)
    .setMode(google.picker.DocsViewMode.LIST);
  const dispose = () => {
    picker.dispose();
    signal.removeEventListener("abort", dispose);
  };
  const picker = new google.picker.PickerBuilder()
    .setAppId(config.appId)
    .setDeveloperKey(config.developerKey)
    .setOAuthToken(accessToken)
    .setOrigin(window.location.origin)
    .setLocale(PICKER_LOCALES[locale])
    .enableFeature(google.picker.Feature.MULTISELECT_ENABLED)
    .addView(files)
    .addView(sharedDrives)
    .setCallback((result) => {
      if (selected.settled()) {
        return;
      }
      if (result.action === google.picker.Action.CANCEL) {
        selected.resolve(null);
        dispose();
      } else if (result.action === google.picker.Action.PICKED) {
        if (!result.docs) {
          selected.reject(
            new Error("Google Drive did not return the selected files"),
          );
          dispose();
          return;
        }
        selected.resolve(
          result.docs.map((file) => {
            return {
              id: file.id,
              name: file.name ?? file.id,
              mimeType: file.mimeType,
              resourceKey: file.resourceKey,
              sizeBytes: file.sizeBytes,
            };
          }),
        );
        dispose();
      }
    })
    .build();
  signal.addEventListener("abort", dispose, { once: true });
  picker.setVisible(true);
  onOpen?.();
  return await selected.promise;
}

export async function pickGoogleDriveFiles(
  config: GoogleDrivePickerConfig,
  locale: SupportedLocale,
  account:
    | {
        readonly email: string;
        readonly authorization?: GoogleDriveAuthorization;
        readonly onOpen: (authorization: GoogleDriveAuthorization) => void;
      }
    | undefined,
  signal: AbortSignal,
) {
  signal.throwIfAborted();
  const authorization =
    account?.authorization ??
    (await authorizeGoogleDrive(config.clientId, account?.email, signal));
  if (!authorization) {
    return null;
  }
  const { accessToken } = authorization;
  if (account) {
    await verifyGoogleDriveAccount(account.email, accessToken, signal);
  }
  signal.throwIfAborted();
  const files = await openGoogleDriveFilePicker(
    config,
    locale,
    accessToken,
    account &&
      (() => {
        account.onOpen(authorization);
      }),
    signal,
  );
  return files ? { files, accessToken } : null;
}
