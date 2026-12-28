import {
  okouAppPreviewJobRef,
  okouApiPreviewJobRef,
} from "@okouai/core/platform-service-origin";

const VERCEL_PROTECTION_BYPASS_NAME = "x-vercel-protection-bypass";
const PREVIEW_BYPASS_COOKIE_MAX_AGE_SECONDS = 60 * 60;
interface PreviewBypassCookieLocation {
  readonly hostname: string;
  readonly protocol: string;
  readonly port?: string;
  readonly search: string;
}

function cookieValue(cookieHeader: string, name: string): string | null {
  for (const segment of cookieHeader.split(";")) {
    const separatorIndex = segment.indexOf("=");
    if (separatorIndex === -1) {
      continue;
    }
    if (segment.slice(0, separatorIndex).trim() !== name) {
      continue;
    }
    return decodeURIComponent(segment.slice(separatorIndex + 1).trim());
  }
  return null;
}

type PreviewBypassTarget = string | URL | Request;

function targetUrl(target: PreviewBypassTarget): URL {
  const value = target instanceof Request ? target.url : target.toString();
  return new URL(value);
}

function previewBypassForTarget(
  target: PreviewBypassTarget,
  location: PreviewBypassCookieLocation,
  cookieHeader: string,
): string | null {
  const url = targetUrl(target);
  const sourceRef = okouAppPreviewJobRef(location.hostname);
  if (
    !sourceRef ||
    location.protocol !== "https:" ||
    location.port ||
    url.protocol !== "https:" ||
    url.port ||
    url.username ||
    url.password ||
    okouApiPreviewJobRef(url.hostname) !== sourceRef
  ) {
    return null;
  }
  return (
    new URLSearchParams(location.search).get(VERCEL_PROTECTION_BYPASS_NAME) ??
    cookieValue(cookieHeader, VERCEL_PROTECTION_BYPASS_NAME)
  );
}

export function appendPreviewBypassToUrl(
  url: URL,
  location: PreviewBypassCookieLocation,
  cookieHeader: string,
): void {
  url.searchParams.delete(VERCEL_PROTECTION_BYPASS_NAME);
  const bypass = previewBypassForTarget(url, location, cookieHeader);
  if (bypass) {
    url.searchParams.set(VERCEL_PROTECTION_BYPASS_NAME, bypass);
  }
}

export function appendCapturedPreviewBypassToUrl(url: URL): void {
  if (typeof window === "undefined" || typeof document === "undefined") {
    return;
  }
  appendPreviewBypassToUrl(url, window.location, document.cookie);
}

export function getCapturedPreviewBypassForTarget(
  target: PreviewBypassTarget,
): string | null {
  if (typeof window === "undefined" || typeof document === "undefined") {
    return null;
  }
  return previewBypassForTarget(target, window.location, document.cookie);
}

export function buildPreviewBypassCookie(
  location: PreviewBypassCookieLocation,
): string | null {
  const bypass = new URLSearchParams(location.search).get(
    VERCEL_PROTECTION_BYPASS_NAME,
  );
  if (!bypass) {
    return null;
  }

  const segments = [
    `${VERCEL_PROTECTION_BYPASS_NAME}=${encodeURIComponent(bypass)}`,
    "Path=/",
    `Max-Age=${PREVIEW_BYPASS_COOKIE_MAX_AGE_SECONDS}`,
    "SameSite=Lax",
  ];
  if (location.protocol === "https:") {
    segments.push("Secure");
  }
  return segments.join("; ");
}

export function writePreviewBypassCookie(
  location: PreviewBypassCookieLocation,
  setCookie: (cookie: string) => void,
): void {
  const cookie = buildPreviewBypassCookie(location);
  if (!cookie) {
    return;
  }
  setCookie(cookie);
}

export function capturePreviewBypassCookieFromLocation(): void {
  if (typeof window === "undefined" || typeof document === "undefined") {
    return;
  }
  writePreviewBypassCookie(window.location, (cookie) => {
    // oxlint-disable-next-line unicorn/no-document-cookie -- must synchronously set the shared preview cookie before the first API request.
    document.cookie = cookie;
  });
}
