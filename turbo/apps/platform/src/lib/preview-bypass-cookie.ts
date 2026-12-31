import {
  okouAppPreviewJobRef,
  okouApiPreviewJobRef,
} from "@okouai/core/platform-service-origin";

const VERCEL_PROTECTION_BYPASS_NAME = "x-vercel-protection-bypass";
const PREVIEW_BYPASS_COOKIE_MAX_AGE_SECONDS = 60 * 60;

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
  location: Location,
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

export function appendCapturedPreviewBypassToUrl(url: URL): void {
  if (typeof window === "undefined" || typeof document === "undefined") {
    return;
  }
  url.searchParams.delete(VERCEL_PROTECTION_BYPASS_NAME);
  const bypass = previewBypassForTarget(url, window.location, document.cookie);
  if (bypass) {
    url.searchParams.set(VERCEL_PROTECTION_BYPASS_NAME, bypass);
  }
}

export function getCapturedPreviewBypassForTarget(
  target: PreviewBypassTarget,
): string | null {
  if (typeof window === "undefined" || typeof document === "undefined") {
    return null;
  }
  return previewBypassForTarget(target, window.location, document.cookie);
}

function buildPreviewBypassCookie(location: Location): string | null {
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

export function capturePreviewBypassCookieFromLocation(): void {
  if (typeof window === "undefined" || typeof document === "undefined") {
    return;
  }
  const cookie = buildPreviewBypassCookie(window.location);
  if (cookie) {
    // oxlint-disable-next-line unicorn/no-document-cookie -- must synchronously set the shared preview cookie before the first API request.
    document.cookie = cookie;
  }
}
