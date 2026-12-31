import { orgContract } from "@okouai/api-contracts/client/org-routes";
import { apiClient$ } from "./api-client.ts";
import { accept } from "../lib/accept.ts";
import { reverify$ } from "./reverification.ts";
import { command, computed } from "ccstate";
import { createElement } from "react";
import { enableViewportZoom } from "../lib/viewport-pinch.ts";
import { OAuthConsentPage } from "../views/oauth-consent-page/oauth-consent-page.tsx";
import { AuthV1Pending } from "../views/auth-v1/auth-v1-load-error.tsx";
import { clerk$, clerkUser$, ensureClerkUiLoaded$ } from "./auth.ts";
import { MCP_SIGNUP_FRAGMENT, mcpConsentRequest } from "./mcp-request.ts";
import { hash$, searchParams$ } from "./route.ts";
import { updatePage$ } from "./react-router.ts";
import { createDeferredPromise } from "./utils.ts";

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
    const clientId =
      get(hash$) === MCP_SIGNUP_FRAGMENT
        ? mcpConsentRequest(get(searchParams$))?.oauthClientId
        : undefined;
    await accept(
      get(apiClient$)(orgContract).verifyConsent({
        body:
          clientId && clientId.length <= 2048
            ? { mcpSignupClientId: clientId }
            : {},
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

    const ui = set(ensureClerkUiLoaded$, signal);
    set(
      updatePage$,
      createElement(AuthV1Pending, {
        request$: computed(() => {
          return ui;
        }),
      }),
    );
    await ui;
    signal.throwIfAborted();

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
