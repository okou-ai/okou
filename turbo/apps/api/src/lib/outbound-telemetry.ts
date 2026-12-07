import type { SpanProcessor } from "@opentelemetry/sdk-trace-base";
import type { ErrorEvent } from "@sentry/node";
import { safeSync } from "../signals/utils";

// These providers require credentials in the path, even with query capture off.
const credentialPathPattern = [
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

export const CREDENTIAL_PATH_URL = Object.freeze(
  new RegExp(`^(?:${credentialPathPattern})`, "iu"),
);
const EMBEDDED_CREDENTIAL_PATH_URL = Object.freeze(
  new RegExp(credentialPathPattern, "iu"),
);
// Serialized HTTP URLs can retain backslashes in the query and quotes in the fragment.
const HTTP_URL = /\bhttps?:\/\/[^\s"<>]+/giu;
const URL_USERINFO = /^(https?:\/\/)[^/?#]*@/iu;
const VERCEL_FETCH_SCOPE = "@vercel/otel/fetch";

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

export const outboundSpanRedaction = {
  onStart() {
    // The SDK can add exception details after the request starts.
  },
  onEnding(span) {
    if (span.instrumentationScope.name === VERCEL_FETCH_SCOPE) {
      // The same Vercel instrumentation owns fetch and Node HTTP spans.
      const url = span.attributes["http.url"];
      if (typeof url === "string" && /[?#@]/u.test(url)) {
        span.updateName(redactHttpUrls(span.name));
        span.setAttribute("http.url", redactHttpUrls(url));
        const resourceName = span.attributes["resource.name"];
        if (typeof resourceName === "string") {
          span.setAttribute("resource.name", redactHttpUrls(resourceName));
        }
      }
    }

    const { code, message } = span.status;
    if (message?.includes("://")) {
      span.setStatus({ code, message: redactHttpUrls(message) });
    }
    for (const event of span.events) {
      if (event.name !== "exception" || !event.attributes) {
        continue;
      }
      for (const key of ["exception.message", "exception.stacktrace"]) {
        const value = event.attributes[key];
        if (typeof value === "string" && value.includes("://")) {
          event.attributes[key] = redactHttpUrls(value);
        }
      }
    }
  },
  onEnd() {
    // Every exporter sees the result of onEnding.
  },
  forceFlush() {
    return Promise.resolve();
  },
  shutdown() {
    return Promise.resolve();
  },
} satisfies SpanProcessor;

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
