import { okouApiWorkerPreviewJobRef } from "@okouai/core/platform-service-origin";
import { apiBackendUrl } from "./api-backend-url";
import { env } from "./env";

function isTrustedApiHost(hostname: string): boolean {
  return (
    hostname === "api.okou.ai" ||
    okouApiWorkerPreviewJobRef(hostname) !== null ||
    hostname === "api.vm6.ai" ||
    hostname.endsWith("-api.vm6.ai") ||
    hostname === "api.vm7.ai" ||
    hostname.endsWith("-api.vm7.ai")
  );
}

function isTrustedHostedApiOrigin(origin: string): boolean {
  const url = new URL(origin);
  return url.protocol === "https:" && isTrustedApiHost(url.hostname);
}

/**
 * Maps an App host (`app.<domain>` or `<prefix>-app.<domain>`) to its API
 * sibling, keeping the port so local development resolves to the API behind
 * the same proxy.
 */
function apiSiblingOriginForAppUrl(appUrl: URL): string | null {
  let hostname: string | null = null;
  if (appUrl.hostname.startsWith("app.")) {
    hostname = `api.${appUrl.hostname.slice("app.".length)}`;
  } else {
    const roleIndex = appUrl.hostname.indexOf("-app.");
    if (roleIndex !== -1) {
      const prefix = appUrl.hostname.slice(0, roleIndex);
      const suffix = appUrl.hostname.slice(roleIndex + "-app.".length);
      hostname = `${prefix}-api.${suffix}`;
    }
  }
  if (!hostname || !isTrustedApiHost(hostname)) {
    return null;
  }

  const siblingUrl = new URL(appUrl.origin);
  siblingUrl.hostname = hostname;
  siblingUrl.protocol = "https:";
  return siblingUrl.origin;
}

/**
 * Origin of the API callbacks registered with OAuth providers. A configured
 * backend that is not a first-party API host (a localhost server or a
 * development tunnel) still registers callbacks on the App's API sibling.
 */
export function getApiCallbackOrigin(): string {
  const backendOrigin = new URL(apiBackendUrl()).origin;
  if (isTrustedHostedApiOrigin(backendOrigin)) {
    return backendOrigin;
  }
  return apiSiblingOriginForAppUrl(new URL(env("APP_URL"))) ?? backendOrigin;
}

export function getOAuthApiOrigin(_request: Request): string {
  return getApiCallbackOrigin();
}
