import { authenticatedWebFile, tryParseUrl } from "../../lib/message-url.ts";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { fetchResource } from "../../lib/resource-fetch.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { rewritePlatformHostname } from "@okouai/core/platform-service-origin";
import { timeout } from "signal-timers";
import {
  readDownloadBlob,
  type DownloadProgress,
} from "@okouai/core/download-progress";

import { resolvePlatformOriginForTarget } from "../../signals/api-base.ts";
import { isAllowedDevArtifactFetchUrl } from "../../lib/dev-artifact-fetch-url.ts";
import { resolvePublicArtifactsBaseUrl } from "../../lib/platform-host.ts";
import { i18n } from "../../i18n/index.ts";
import { logger } from "../../signals/log.ts";
import { createObjectUrlResource } from "../../signals/object-url-resource.ts";
import { throwIfAbort } from "../../signals/utils.ts";
import { writeToClipboard } from "../../signals/okou-page/clipboard.ts";

const log = logger("okou-attachment-url");

const LEGACY_FILE_PATH_PATTERN = /^\/f\/([^/]+)\/([^/]+)\/([^/]+)$/;
const ARTIFACT_FILE_PATH_PATTERN = /^\/artifacts\/([^/]+)\/([^/]+)\/([^/]+)$/;
const CLERK_USER_ID_PREFIX = "user_";
const DEV_ARTIFACT_FETCH_PROXY_PATH = "/__okou-dev-artifact-fetch";
const BLOB_DOWNLOAD_CLEANUP_DELAY_MS = 60_000;

export function attachmentFilenameFromUrl(url: string): string {
  const path = url.split("?")[0].split("#")[0];
  const last = path.split("/").pop();
  return last && last.length > 0 ? last : "image";
}

function publicArtifactsBaseUrl(): string | null {
  return resolvePublicArtifactsBaseUrl();
}

function hasExplicitUrlOrigin(url: string): boolean {
  return /^[a-z][a-z\d+\-.]*:\/\//i.test(url);
}

function browserOrigin(): string | null {
  if (typeof window === "undefined") {
    return null;
  }
  return window.location.origin;
}

function addOrigin(origins: Set<string>, baseUrl: string | null) {
  const parsed = baseUrl ? tryParseUrl(baseUrl) : null;
  if (parsed) {
    origins.add(parsed.origin);
  }
}

function addPlatformOriginVariants(
  origins: Set<string>,
  baseUrl: string | null,
) {
  const parsed = baseUrl ? tryParseUrl(baseUrl) : null;
  if (!parsed) {
    return;
  }
  origins.add(parsed.origin);

  for (const target of ["api", "www"] as const) {
    const variant = new URL(parsed);
    variant.hostname = rewritePlatformHostname(variant.hostname, target);
    origins.add(variant.origin);
  }
}

function platformFileOrigins(): Set<string> {
  const origins = new Set<string>();

  addPlatformOriginVariants(origins, browserOrigin());
  addPlatformOriginVariants(origins, resolvePlatformOriginForTarget("api"));
  addOrigin(origins, publicArtifactsBaseUrl());

  return origins;
}

function isPlatformFileUrlHost(parsed: URL, sourceUrl: string): boolean {
  return (
    !hasExplicitUrlOrigin(sourceUrl) || platformFileOrigins().has(parsed.origin)
  );
}

function storageUserIdSegmentFromFileUrlSegment(userIdSegment: string): string {
  if (
    userIdSegment === "user" ||
    userIdSegment.startsWith(CLERK_USER_ID_PREFIX) ||
    userIdSegment.startsWith("user-")
  ) {
    return userIdSegment;
  }
  return `${CLERK_USER_ID_PREFIX}${userIdSegment}`;
}

function artifactCdnUrl(args: {
  userIdSegment: string;
  idSegment: string;
  filenameSegment: string;
  hash: string;
}): string | null {
  const baseUrl = publicArtifactsBaseUrl();
  if (!baseUrl) {
    return null;
  }
  return `${baseUrl}/artifacts/${args.userIdSegment}/${args.idSegment}/${args.filenameSegment}${args.hash}`;
}

function parseFileUrl(url: string): URL | null {
  return tryParseUrl(url, browserOrigin() ?? undefined);
}

function normalizedLegacyFileUrl(url: string): string | null {
  const parsed = parseFileUrl(url);
  if (!parsed) {
    return null;
  }
  if (!isPlatformFileUrlHost(parsed, url)) {
    return null;
  }
  const match = parsed.pathname.match(LEGACY_FILE_PATH_PATTERN);
  if (!match) {
    return null;
  }
  const [, userIdSegment, idSegment, filenameSegment] = match;
  return artifactCdnUrl({
    userIdSegment: storageUserIdSegmentFromFileUrlSegment(userIdSegment),
    idSegment,
    filenameSegment,
    hash: parsed.hash,
  });
}

function normalizedArtifactFileUrl(url: string): string | null {
  const parsed = parseFileUrl(url);
  if (!parsed) {
    return null;
  }
  if (!isPlatformFileUrlHost(parsed, url)) {
    return null;
  }
  const match = parsed.pathname.match(ARTIFACT_FILE_PATH_PATTERN);
  if (!match) {
    return null;
  }
  const [, userIdSegment, idSegment, filenameSegment] = match;
  return artifactCdnUrl({
    userIdSegment,
    idSegment,
    filenameSegment,
    hash: parsed.hash,
  });
}

export function publicAttachmentUrl(url: string): string {
  return normalizedLegacyFileUrl(url) ?? normalizedArtifactFileUrl(url) ?? url;
}

/** The group contains stable artifact identities, independent of presentation fragments. */
export function messageArtifactKey(value: string): string {
  const origin = browserOrigin() ?? undefined;
  const ref = parseArtifactReference(value, origin);
  if (ref) {
    return "/artifacts/" + ref.hash;
  }
  const canonical = publicAttachmentUrl(value);
  const url = tryParseUrl(canonical, origin);
  if (!url) {
    return canonical;
  }
  url.hash = "";
  const file = authenticatedWebFile(value);
  if (file) {
    return "/api/web/file-url?file_id=" + encodeURIComponent(file.id);
  }
  return url.href;
}

function canUseDevArtifactFetchProxy(): boolean {
  if (!import.meta.env.DEV) {
    return false;
  }
  return ["app.vm7.ai", "localhost", "127.0.0.1"].includes(
    window.location.hostname,
  );
}

export function readableAttachmentResourceUrl(url: string): string {
  const parsed = canUseDevArtifactFetchProxy() ? tryParseUrl(url) : null;
  if (!parsed || !isAllowedDevArtifactFetchUrl(parsed)) {
    return url;
  }
  return `${DEV_ARTIFACT_FETCH_PROXY_PATH}?url=${encodeURIComponent(url)}`;
}

export function triggerBlobDownload(
  blob: Blob,
  filename: string,
  signal: AbortSignal,
): void {
  const resource = createObjectUrlResource(blob, signal);
  const anchor = createDownloadAnchor(resource.url, filename);
  const cleanup = () => {
    signal.removeEventListener("abort", cleanup);
    anchor.remove();
    resource.release();
  };
  // Safari can resolve the download after click() returns. Keep both the link
  // and its bytes alive for that handoff, then release them on expiry or abort.
  timeout(cleanup, BLOB_DOWNLOAD_CLEANUP_DELAY_MS, { signal });
  signal.addEventListener("abort", cleanup, { once: true });
  anchor.click();
}

function createDownloadAnchor(
  url: string,
  filename: string,
): HTMLAnchorElement {
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = filename;
  anchor.hidden = true;
  document.body.appendChild(anchor);
  return anchor;
}

// Fetch the asset as a blob so downloads are delivered from a same-origin
// object URL. Cross-origin `<a download>` is intentionally avoided because
// browsers ignore it for CDN image URLs and open the asset instead.
export async function fetchBlobForDownload(
  url: string,
  onProgress: DownloadProgress | undefined,
  signal: AbortSignal,
): Promise<Blob | null> {
  const fetchUrl = publicAttachmentUrl(url);
  // The catch branch reports network/CORS failures without falling back to
  // cross-origin anchor navigation, which would open images instead.
  // eslint-disable-next-line no-restricted-syntax -- fetch/CORS failures should surface as download failures
  try {
    // Preview elements can cache a response without CORS headers. A download
    // must reach the server with Origin instead of consuming that response.
    const res = await fetchResource(
      fetchUrl,
      { cache: "reload", mode: "cors" },
      signal,
    );
    if (!res.ok) {
      throw new Error(`fetch failed: ${String(res.status)}`);
    }
    return await readDownloadBlob(res, { onProgress }, signal);
  } catch (error) {
    throwIfAbort(error);
    log.warn("downloadUrl: fetch failed", error);
    return null;
  }
}

export async function downloadAttachmentUrl(
  url: string,
  filename: string,
  mode: "blob" | "native",
  options:
    | {
        readonly onProgress: DownloadProgress | undefined;
        readonly save: (blob: Blob, filename: string) => void;
      }
    | undefined,
  signal: AbortSignal,
): Promise<void> {
  if (mode === "native") {
    signal.throwIfAborted();
    // Signed download URLs serve Content-Disposition: attachment, including
    // previewable media for which cross-origin <a download> alone is ignored.
    const anchor = createDownloadAnchor(publicAttachmentUrl(url), filename);
    anchor.click();
    anchor.remove();
    return;
  }
  const blob = await fetchBlobForDownload(url, options?.onProgress, signal);
  if (blob !== null) {
    signal.throwIfAborted();
    if (options) {
      options.save(blob, filename);
    } else {
      triggerBlobDownload(blob, filename, signal);
    }
    return;
  }
  toast.error(
    i18n.t(($) => {
      return $.artifacts.toasts.downloadFailed;
    }),
  );
}

export async function copyAttachmentLinkToClipboard(
  url: string,
  signal?: AbortSignal,
): Promise<void> {
  signal?.throwIfAborted();
  const copied = await writeToClipboard(publicAttachmentUrl(url));
  signal?.throwIfAborted();
  if (copied) {
    toast.success(
      i18n.t(($) => {
        return $.artifacts.toasts.linkCopied;
      }),
    );
    return;
  }
  toast.error(
    i18n.t(($) => {
      return $.artifacts.toasts.copyLinkFailed;
    }),
  );
}
