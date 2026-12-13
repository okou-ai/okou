/**
 * Restrict owned loopback test fixtures to loopback addresses so Chromium
 * startup services cannot open live outbound TCP connections during tests.
 */
export const LOOPBACK_HOST_RESOLVER_RULE =
  "--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1, EXCLUDE localhost, EXCLUDE ::1";

const OWNED_CHROMIUM_ISOLATION_ARGS = [
  "--headless=new",
  "--no-sandbox",
  "--disable-dev-shm-usage",
  "--disable-popup-blocking",
  "--enable-unsafe-extension-debugging",
  "--remote-debugging-port=0",
  // Match Playwright's Chromium isolation switches for directly spawned test
  // browsers so startup does not trigger updaters, sync, or background traffic.
  "--disable-field-trial-config",
  "--disable-background-networking",
  "--disable-background-timer-throttling",
  "--disable-backgrounding-occluded-windows",
  "--disable-breakpad",
  "--disable-client-side-phishing-detection",
  "--disable-component-extensions-with-background-pages",
  "--disable-component-update",
  "--no-default-browser-check",
  "--disable-default-apps",
  "--disable-hang-monitor",
  "--disable-ipc-flooding-protection",
  "--disable-prompt-on-repost",
  "--disable-renderer-backgrounding",
  "--metrics-recording-only",
  "--no-first-run",
  "--password-store=basic",
  "--use-mock-keychain",
  "--no-service-autorun",
  "--disable-search-engine-choice-screen",
  "--disable-sync",
  "--disable-features=OptimizationHints,NetworkTimeServiceQuerying,AimEnabled,MediaRouter",
  LOOPBACK_HOST_RESOLVER_RULE,
];

/** Build isolated launch arguments for a directly spawned test Chromium process. */
export function ownedChromiumArgs(profile, extraArgs = []) {
  return [
    ...OWNED_CHROMIUM_ISOLATION_ARGS,
    `--user-data-dir=${profile}`,
    ...extraArgs,
    "about:blank",
  ];
}
