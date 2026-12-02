import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../i18n/index.ts";
import { enableViewportZoom } from "../lib/viewport-pinch.ts";
import {
  AuthV1Page,
  type AuthV1PageMode,
} from "../views/auth-v1/auth-v1-page.tsx";
import {
  clerk$,
  ensureClerkUiLoaded$,
  readActiveSessionContinuation,
  redeemSignUpParams,
  resolveAuthBrandContext,
} from "./auth.ts";
import { updateDocumentTitle$ } from "./document-title.ts";
import { updatePage$ } from "./react-router.ts";
import { AuthV1LoadError } from "../views/auth-v1/auth-v1-load-error.tsx";
import { logger } from "./log.ts";
import { settle } from "./utils.ts";
import { createAuthV1ClerkSignals } from "./auth-v1-clerk.ts";
import { historyState$, replaceSearchParams$ } from "./route.ts";
import { ROUTES } from "./route-paths.ts";

const L = logger("AuthV1");

function setupAuthV1Page(mode: AuthV1PageMode) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    enableViewportZoom(signal);
    const params = redeemSignUpParams(new URL(location.href));
    if (params) {
      set(replaceSearchParams$, params, get(historyState$), location.hash);
    }
    const authBrand = resolveAuthBrandContext();
    set(
      updateDocumentTitle$,
      mode === "sign-in"
        ? i18n.t(($) => {
            return $.auth.documentTitles.signIn;
          })
        : i18n.t(($) => {
            return $.auth.documentTitles.signUp;
          }),
      authBrand.brandName,
    );
    // The app runtime owns initialization. Mounting the external React UI only
    // after readiness lets its provider reuse the loaded instance directly.
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    const continuation = readActiveSessionContinuation(new URL(location.href));
    if (
      location.pathname === `/${mode}` &&
      clerk.user &&
      clerk.session?.status === "active" &&
      !clerk.session.currentTask &&
      continuation
    ) {
      if (continuation.pathname !== ROUTES.oauthConsent) {
        window.location.replace(continuation.href);
        return;
      }
      // The SDK decorates cross-origin development returns with the current
      // browser token. Never send that credential to an unvalidated URL.
      // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
      const redirect = await settle(
        clerk.redirectWithAuth(continuation.href),
        signal,
      );
      if (!redirect.ok) {
        L.error("Clerk OAuth continuation failed", redirect.error);
        set(updatePage$, createElement(AuthV1LoadError));
      }
      return;
    }
    // The optional hosted UI can fail before a form exists, so `settle` keeps
    // cancellation propagating while this route offers a visible reload.
    // eslint-disable-next-line ccstate/no-settle -- Legacy 20261029: existing settle only; do not add new usages.
    const uiLoad = await settle(set(ensureClerkUiLoaded$, signal), signal);
    if (!uiLoad.ok) {
      set(updatePage$, createElement(AuthV1LoadError));
      return;
    }
    const signals = createAuthV1ClerkSignals(clerk);
    set(updatePage$, createElement(AuthV1Page, { mode, signals }));
  });
}

export const setupSignInV1Page$ = setupAuthV1Page("sign-in");
export const setupSignUpV1Page$ = setupAuthV1Page("sign-up");
