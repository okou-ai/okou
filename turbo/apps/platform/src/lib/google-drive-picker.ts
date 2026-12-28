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

export interface PickedGoogleDriveFile {
  readonly id: string;
  readonly name: string;
  readonly mimeType: string | undefined;
  readonly resourceKey: string | undefined;
  readonly sizeBytes: number | undefined;
}

export function googleWorkspaceExport(mimeType: string | undefined) {
  switch (mimeType) {
    case "application/vnd.google-apps.document": {
      return {
        extension: "docx",
        mimeType:
          "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
      } as const;
    }
    case "application/vnd.google-apps.spreadsheet": {
      return {
        extension: "xlsx",
        mimeType:
          "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
      } as const;
    }
    case "application/vnd.google-apps.presentation": {
      return {
        extension: "pptx",
        mimeType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      } as const;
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

/**
 * The Google SDKs `index.html` starts on the first read of each promise. They
 * are classic scripts served only from Google's origins.
 */
export function readGoogleSdkBootstrap() {
  const sdk = window.__okouGoogleSdk;
  if (!sdk) {
    throw new Error("Google SDK bootstrap is unavailable");
  }
  return sdk;
}

export interface GoogleDriveAuthorization {
  readonly accessToken: string;
  readonly expiresAt: number;
}

const DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file";

export async function authorizeGoogleDrive(
  clientId: string,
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
  client.requestAccessToken({ prompt: "select_account" });
  return await authorization.promise;
}

export async function readGoogleDriveAccountEmail(
  accessToken: string,
  signal: AbortSignal,
): Promise<string> {
  const response = await fetchResource(
    "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)",
    {
      headers: { Authorization: `Bearer ${accessToken}` },
      cache: "no-store",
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
  const email = account.user?.emailAddress;
  if (!email) {
    throw new Error("Google Drive did not identify the authorized account");
  }
  return email;
}

export async function openGoogleDriveFilePicker(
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
