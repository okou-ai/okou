import { isClerkAPIResponseError } from "@clerk/shared/error";
import { managedByDesktop } from "../lib/desktop-chat.ts";
import { command } from "ccstate";
import {
  buildSignInRedirectUrl,
  clerk$,
  resolveAppAuthUrl,
  resolveAppUrl,
} from "./auth.ts";
import { searchParams$, detachedNavigateTo$ } from "./route.ts";
import { ROUTES } from "./route-paths.ts";
import { logger } from "./log.ts";

const L = logger("SignInToken");

function canRecoverTicket(error: unknown): boolean {
  return (
    isClerkAPIResponseError(error) &&
    error.status === 400 &&
    error.errors.some(({ code }) => {
      return (
        code === "ticket_expired_code" ||
        code === "ticket_invalid_code" ||
        code === "session_exists" ||
        code === "identifier_already_signed_in"
      );
    })
  );
}

function ticketDestination(): string {
  const target = buildSignInRedirectUrl(location.search, location.hash);
  const path = new URL(target).pathname.toLowerCase().replace(/\/+$/, "");
  // A second handoff would replay a one-time credential on return from sign-in.
  return path === ROUTES.signInToken ? resolveAppUrl() : target;
}

/**
 * Setup command for /sign-in-token route.
 *
 * Accepts a Clerk sign-in token via `?token=...` query parameter,
 * authenticates the user through Clerk, and redirects to the validated
 * completion URL.
 *
 * This route has no auth guard — the user is not yet authenticated.
 */
export const setupSignInTokenPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    if (managedByDesktop()) {
      return;
    }
    const completionRedirectUrl = ticketDestination();
    const params = get(searchParams$);
    const token = params.get("token");

    if (!token) {
      L.error("Missing token parameter");
      set(detachedNavigateTo$, "/", { replace: true });
      return;
    }

    const clerk = await get(clerk$);
    signal.throwIfAborted();

    if (!clerk.client) {
      L.error("Clerk client not available");
      set(detachedNavigateTo$, "/", { replace: true });
      return;
    }

    // Use the pinned Clerk SDK's ticket operation (also used by useSignIn).
    // It returns the provider error separately from the sign-in resource.
    const signIn = clerk.client.signIn.__internal_future;
    const { error } = await signIn.ticket({ ticket: token });
    signal.throwIfAborted();
    if (error) {
      if (!canRecoverTicket(error)) {
        throw error;
      }
      const active =
        clerk.user &&
        clerk.session?.status === "active" &&
        !clerk.session.currentTask;
      window.location.replace(
        active
          ? completionRedirectUrl
          : resolveAppAuthUrl(ROUTES.signIn, {
              redirectUrl: completionRedirectUrl,
            }),
      );
      return;
    }

    if (signIn.status !== "complete" || !signIn.createdSessionId) {
      L.error("Unexpected sign-in status:", signIn.status);
      set(detachedNavigateTo$, "/", { replace: true });
      return;
    }

    await clerk.setActive({
      session: signIn.createdSessionId,
      navigate: ({ session, decorateUrl }) => {
        const destination = session.currentTask
          ? resolveAppAuthUrl(`/sign-in/tasks/${session.currentTask.key}`, {
              redirectUrl: completionRedirectUrl,
            })
          : completionRedirectUrl;
        signal.throwIfAborted();
        window.location.replace(decorateUrl(destination));
      },
    });
    signal.throwIfAborted();

    L.debug("Token sign-in complete");
  },
);
