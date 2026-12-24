import { artifactLandingParams } from "@okouai/core/artifact-referral";
import { command } from "ccstate";
import { ignoresPlausible } from "../signals/external/local-storage.ts";
import {
  pathname$,
  replaceSearchParams$,
  searchParams$,
} from "../signals/route.ts";
import { detach, Reason } from "../signals/utils.ts";
import { fetchResource } from "./resource-fetch.ts";

// Artifact links bypass www. Only this landing, never subsequent App routes,
// contributes a cookieless pageview to the same Plausible site.
async function sendLanding(url: string) {
  if (ignoresPlausible()) {
    return;
  }
  // The browser may immediately leave for sign-in. Let this request finish
  // without waiting for it or attaching App credentials.
  await fetchResource("https://plausible.io/api/event", {
    method: "POST",
    referrerPolicy: "no-referrer",
    keepalive: true,
    headers: { "Content-Type": "text/plain" },
    body: JSON.stringify({
      name: "pageview",
      domain: "okou.ai",
      url,
      referrer: null,
    }),
  });
}

export const captureArtifactReferral$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const params = get(searchParams$);
    const path = get(pathname$);
    const referral = artifactLandingParams(path, params);
    if (!referral) {
      return;
    }

    // Consume only our own markers before Clerk builds the return URL. A login
    // round trip must not count the same referral twice.
    const remaining = new URLSearchParams(params);
    for (const key of referral.keys()) {
      remaining.delete(key);
    }
    set(replaceSearchParams$, remaining);

    if (
      location.origin !== "https://app.okou.ai" ||
      window.top !== window ||
      navigator.webdriver
    ) {
      return;
    }
    const url = location.origin + path + "?" + referral;
    function report() {
      detach(sendLanding(url), Reason.Daemon, "artifact referral");
    }
    if (document.visibilityState === "hidden") {
      document.addEventListener("visibilitychange", report, {
        once: true,
        signal,
      });
    } else {
      report();
    }
  },
);
