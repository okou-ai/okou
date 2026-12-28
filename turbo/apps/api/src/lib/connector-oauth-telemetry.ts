import { safeSync } from "../signals/utils";

/** Sentry may capture incoming bodies before the route can sanitize them. */
export function isConnectorOAuthTelemetryUrl(value: string): boolean {
  const path = safeSync(() => {
    return decodeURI(new URL(value, "https://telemetry.invalid").pathname);
  });
  return (
    "ok" in path &&
    (/^\/api\/connector-oauth\/(?:returns|complete)\/?$/u.test(path.ok) ||
      /^\/api\/(?:connectors\/[^/]+|custom-connectors\/oauth2)\/callback\/?$/u.test(
        path.ok,
      ) ||
      /^\/connectors\/oauth\/return\/?$/u.test(path.ok))
  );
}
