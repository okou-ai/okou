import { okouApiPreviewJobRef } from "@okouai/core/platform-service-origin";

export interface SiteApiEnv {
  readonly OKOU_PREVIEW_JOB_REF?: string;
  readonly VERCEL_AUTOMATION_BYPASS_SECRET?: string;
}

/** Only the paired preview API may receive the deployment credential. */
export function fetchSiteApi(
  env: SiteApiEnv,
  endpoint: URL,
  init: RequestInit,
) {
  const ref = env.OKOU_PREVIEW_JOB_REF;
  if (!ref) return fetch(endpoint, init);
  const secret = env.VERCEL_AUTOMATION_BYPASS_SECRET;
  if (
    !secret ||
    endpoint.protocol !== "https:" ||
    endpoint.port ||
    endpoint.username ||
    endpoint.password ||
    okouApiPreviewJobRef(endpoint.hostname) !== ref
  ) {
    throw new Error("Invalid hosted site preview authority");
  }
  const headers = new Headers(init.headers);
  headers.set("x-vercel-protection-bypass", secret);
  // Let each caller reject non-success responses without following a Location.
  return fetch(endpoint, { ...init, headers, redirect: "manual" });
}
