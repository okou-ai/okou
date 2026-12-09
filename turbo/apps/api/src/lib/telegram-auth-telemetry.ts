import { safeSync } from "../signals/utils";

/** All callback versions carry identity/proof, even when context is invalid. */
export function isTelegramAuthTelemetryUrl(value: string): boolean {
  const parsed = safeSync(() => {
    const url = new URL(value, "https://telemetry.invalid");
    // Hono also accepts percent-encoded path characters. Decode once, without
    // turning encoded separators into a different route.
    return decodeURI(url.pathname);
  });
  return (
    "ok" in parsed &&
    /^\/api\/integrations\/telegram\/auth-callback\/?$/u.test(parsed.ok)
  );
}
