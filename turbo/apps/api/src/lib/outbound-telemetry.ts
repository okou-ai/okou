import type { ErrorEvent } from "@sentry/node";
import { safeSync } from "../signals/utils";

// These providers require credentials in the path, even with query capture off.
const credentialPathPattern = [
  /https:\/\/api\.(?:sandbox\.)?push\.apple\.com(?::443)?\/3\/device\//u,
  /https?:\/\/api\.telegram\.org(?::\d+)?\/(?:file\/)?bot/u,
  /https:\/\/api\.hubapi\.com\/oauth\/v1\/access-tokens\//u,
  /https:\/\/dashboard\.stripe\.com\/stripecli\/(?:auth|confirm_auth)\//u,
  /https:\/\/discord\.com\/api\/v\d+\/(?:interactions|webhooks)\/\d+\/[^/?#]+/u,
  /https:\/\/hooks\.slack(?:-gov)?\.com\/actions\//u,
]
  .map((pattern) => {
    return pattern.source;
  })
  .join("|");

const CREDENTIAL_PATH_URL = Object.freeze(
  new RegExp(`^(?:${credentialPathPattern})`, "iu"),
);
const EMBEDDED_CREDENTIAL_PATH_URL = Object.freeze(
  new RegExp(credentialPathPattern, "iu"),
);
// Serialized HTTP URLs can retain backslashes in the query and quotes in the fragment.
const HTTP_URL = /\bhttps?:\/\/[^\s"<>]+/giu;
const URL_USERINFO = /^(https?:\/\/)[^/?#]*@/iu;

export function isCredentialPathUrl(url: string): boolean {
  return CREDENTIAL_PATH_URL.test(url);
}

/** A parent exception or extra field can carry a URL excluded from capture. */
export function containsCredentialPathUrl(payload: unknown): boolean {
  const serialized = safeSync(() => {
    return JSON.stringify(payload);
  });
  return (
    !("ok" in serialized) ||
    typeof serialized.ok !== "string" ||
    EMBEDDED_CREDENTIAL_PATH_URL.test(serialized.ok)
  );
}

export function redactHttpUrls(text: string): string {
  return text.replace(HTTP_URL, (url) => {
    if (isCredentialPathUrl(url)) {
      return "[redacted URL]";
    }
    const suffix = url.search(/[?#]/u);
    const base = suffix === -1 ? url : url.slice(0, suffix);
    return base.replace(URL_USERINFO, "$1");
  });
}

export function redactSentryErrorUrls(event: ErrorEvent): ErrorEvent {
  if (event.message) {
    event.message = redactHttpUrls(event.message);
  }
  for (const exception of event.exception?.values ?? []) {
    if (exception.value) {
      exception.value = redactHttpUrls(exception.value);
    }
  }
  return event;
}
