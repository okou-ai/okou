import { orgContract } from "@okouai/api-contracts/client/org-routes";
import { apiClient$ } from "./api-client.ts";
import { accept } from "../lib/accept.ts";
import { reverify$ } from "./reverification.ts";
import { command, computed } from "ccstate";
import { createElement } from "react";
import { enableViewportZoom } from "../lib/viewport-pinch.ts";
import { OAuthConsentPage } from "../views/oauth-consent-page/oauth-consent-page.tsx";
import { AuthV1LoadError } from "../views/auth-v1/auth-v1-load-error.tsx";
import { clerk$, clerkUser$, ensureClerkUiLoaded$ } from "./auth.ts";
import { startMcpOnboarding$ } from "./onboarding/mcp-consent.ts";
import { logger } from "./log.ts";
import { updatePage$ } from "./react-router.ts";
import { createDeferredPromise, settle } from "./utils.ts";

const L = logger("OAuthConsent");

// Clerk owns the final consent exchange. Audit only the identity check.
const verifyConsent$ = command(
  async ({ get, set }, mounted: Promise<void>, signal: AbortSignal) => {
    await mounted;
    signal.throwIfAborted();
    const verified = await set(reverify$, signal);
    signal.throwIfAborted();
    if (!verified) {
      return false;
    }
    await accept(
      get(apiClient$)(orgContract).verifyConsent({
        body: {},
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    return true;
  },
);

export const setupOAuthConsentPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    enableViewportZoom(signal);
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const user = await get(clerkUser$);
    signal.throwIfAborted();

    if (!user) {
      window.location.assign(
        clerk.buildSignInUrl({ redirectUrl: window.location.href }),
      );
      return;
    }

    if (await set(startMcpOnboarding$, signal)) {
      return;
    }
    signal.throwIfAborted();

    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const uiLoad = await settle(set(ensureClerkUiLoaded$, signal), signal);
    if (!uiLoad.ok) {
      L.error("Clerk OAuth consent UI failed to load", uiLoad.error);
      set(updatePage$, createElement(AuthV1LoadError));
      return;
    }

    // On a direct visit the router can run before React commits the Clerk
    // provider. Mount the loading shell first, without exposing consent.
    const mounted = createDeferredPromise<void>(signal);
    const verification = set(verifyConsent$, mounted.promise, signal);
    set(
      updatePage$,
      createElement(OAuthConsentPage, {
        verification$: computed(() => {
          return verification;
        }),
        loadingRef: (node: HTMLDivElement | null) => {
          if (node && !mounted.settled()) {
            mounted.resolve();
          }
        },
      }),
    );
  },
);
