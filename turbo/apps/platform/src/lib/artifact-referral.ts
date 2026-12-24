import { artifactLandingParams } from "@okouai/core/artifact-referral";
import { command, state } from "ccstate";
import { ignoresPlausible } from "../signals/external/local-storage.ts";
import { detach, Reason } from "../signals/utils.ts";
import { resolvePlatformPlausibleConfig } from "./platform-host.ts";
import { fetchResource } from "./resource-fetch.ts";

interface Landing {
  readonly path: string;
  readonly tags: URLSearchParams;
}

export function artifactLanding(
  path: string,
  params: URLSearchParams,
): Landing | null {
  const tags = artifactLandingParams(path, params);
  if (tags) {
    return { path, tags };
  }
  // A signed-out background tab can reach sign-in before home was visible.
  // Only accept a transferred home campaign for an actual local home return.
  if (path !== "/sign-in") {
    return null;
  }
  const home = artifactLandingParams("/", params);
  const returns = params.getAll("redirect_url");
  if (!home || returns.length !== 1 || !URL.canParse(returns[0])) {
    return null;
  }
  const target = new URL(returns[0]);
  return target.origin === location.origin && target.pathname === "/"
    ? { path: "/", tags: home }
    : null;
}

// The first visible document owns the pageview. A redirect can transfer
// the unsent tags, but the old document must then relinquish them.
const pendingLanding$ = state<Landing | null>(null);

export const transferHomeReferral$ = command(({ get, set }, signIn: URL) => {
  const landing = get(pendingLanding$);
  if (landing?.path !== "/") {
    return;
  }
  set(pendingLanding$, null);
  for (const [key, value] of landing.tags) {
    signIn.searchParams.set(key, value);
  }
});

// Plausible's Events API requires this exact event name in every locale.
const PLAUSIBLE_PAGEVIEW = "pageview";

async function sendLanding(landing: Landing) {
  const config = resolvePlatformPlausibleConfig(location.origin);
  if (!config || ignoresPlausible()) {
    return;
  }
  // A visible page can leave immediately for sign-in. Keep this sanitized
  // request alive across document unload without attaching App credentials.
  await fetchResource(config.endpoint, {
    method: "POST",
    referrerPolicy: "no-referrer",
    keepalive: true,
    headers: { "Content-Type": "text/plain" },
    body: JSON.stringify({
      name: PLAUSIBLE_PAGEVIEW,
      domain: config.domain,
      url: location.origin + landing.path + "?" + landing.tags,
      referrer: null,
    }),
  });
}

const reportVisibleLanding$ = command(({ get, set }) => {
  const pending = get(pendingLanding$);
  if (pending && document.visibilityState === "visible") {
    set(pendingLanding$, null);
    detach(sendLanding(pending), Reason.DomCallback, "artifact referral");
  }
});

export const scheduleArtifactLanding$ = command(
  ({ set }, landing: Landing, signal: AbortSignal) => {
    if (window.top !== window || navigator.webdriver) {
      return;
    }
    if (document.visibilityState === "visible") {
      detach(sendLanding(landing), Reason.Daemon, "artifact referral");
      return;
    }
    set(pendingLanding$, landing);
    document.addEventListener(
      "visibilitychange",
      () => {
        set(reportVisibleLanding$);
      },
      { once: true, signal },
    );
  },
);
