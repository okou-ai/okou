import {
  INTEGRATION_SETTINGS_PATHS,
  INTEGRATION_OAUTH_CALLBACK_PATHS,
} from "@okouai/core/integration-routes";
import { url as zUrl } from "zod";

const diagnosticUrlSchema = zUrl();
const oauthCallbackPaths = [
  ...Object.values(INTEGRATION_OAUTH_CALLBACK_PATHS),
  "/api/integrations/slack/oauth/callback",
  "/api/integrations/teams/oauth/callback",
  "/api/github/app/setup/callback",
] as const;

function parseUrl(value: string): URL | null {
  // Diagnostic values include ordinary text; supported Safari lacks URL.parse.
  // Navigation breadcrumbs use relative URLs. This parsing base is never emitted.
  const parsed = diagnosticUrlSchema.safeParse(
    value.startsWith("/") && !value.startsWith("//")
      ? `https://redaction.invalid${value}`
      : value,
  );
  return parsed.success ? new URL(parsed.data) : null;
}

function diagnosticUrl(url: URL, original: string): string {
  return original.startsWith("/")
    ? `${url.pathname}${url.search}${url.hash}`
    : url.href;
}

function redactParams(params: URLSearchParams, depth: number): URLSearchParams {
  const clean = new URLSearchParams();
  for (const [key, value] of params) {
    if (key.toLowerCase() === "prompt") {
      continue;
    }
    if (key === "redirect_url" || key.endsWith("_redirect_url")) {
      // Bound untrusted redirect chains and never pass a deeper URL through raw.
      if (depth < 2) {
        clean.append(key, redactUrl(value, depth + 1));
      }
    } else {
      clean.append(key, value);
    }
  }
  return clean;
}

function redactUrl(value: string, depth: number): string {
  const url = parseUrl(value);
  if (!url) {
    return value;
  }
  if (
    [...url.searchParams.keys()].some((key) => {
      return key.toLowerCase() === "x-amz-signature";
    })
  ) {
    // Presigned object paths can contain filenames; every query value is private.
    return `${url.origin}/[presigned-object]`;
  }
  if (url.pathname.startsWith("/.okou/download/")) {
    return `${url.origin}/[hosted-download]`;
  }
  const pathname = url.pathname.toLowerCase().replace(/\/$/u, "");
  const keys = oauthCallbackPaths.some((path) => {
    return path === pathname;
  })
    ? ["code", "state"]
    : pathname === INTEGRATION_SETTINGS_PATHS.email
      ? ["message", "expires", "signature"]
      : pathname === INTEGRATION_SETTINGS_PATHS.agentphone
        ? ["sig", "ts", "handle", "agent"]
        : pathname === INTEGRATION_SETTINGS_PATHS.telegram ||
            pathname === "/telegram/connect"
          ? ["sig", "ts", "tgUser", "tgUserName", "tgDisplayName"]
          : [];
  let changed = false;
  for (const key of [...keys, "prefill", "redeemCode", "gitFile"]) {
    if (url.searchParams.has(key)) {
      url.searchParams.set(key, "[redacted]");
      changed = true;
    }
  }
  const search = redactParams(url.searchParams, depth);
  if (search.toString() !== url.searchParams.toString()) {
    url.search = search.toString();
    changed = true;
  }
  // Clerk can move redirect_url into #/?redirect_url=... on the auth page.
  const queryIndex = url.hash.indexOf("?");
  if (queryIndex !== -1) {
    const original = new URLSearchParams(url.hash.slice(queryIndex + 1));
    const params = redactParams(original, depth);
    if (params.toString() !== original.toString()) {
      url.hash = `${url.hash.slice(0, queryIndex + 1)}${params}`;
      changed = true;
    }
  }
  return changed ? diagnosticUrl(url, value) : value;
}

/** Diagnostic copies only. Never use this to construct browser navigation. */
export function redactProofUrl(value: string): string {
  return redactUrl(value, 0);
}
