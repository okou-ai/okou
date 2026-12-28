import { command } from "ccstate";
import { clerk$, resolveAppAuthUrl } from "./auth.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { openClerkAddAccount$ } from "./clerk-add-account.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { ROUTES } from "./route-paths.ts";

export const switchHostedSiteAccount$ = command(
  async (
    { get, set },
    sessionId: string | null,
    signal: AbortSignal,
  ): Promise<"idle" | "redirecting"> => {
    // The same card can also be embedded in a chat. Keep its original return.
    const destination = new URL(location.href);
    if (destination.pathname === ROUTES.hostedSiteAccess) {
      destination.searchParams.set("resume", "1");
    }
    if (!sessionId) {
      await set(openClerkAddAccount$, destination.href, signal);
      return "idle";
    }
    const [switches, clerk] = await Promise.all([
      get(featureSwitches$),
      get(clerk$),
    ]);
    signal.throwIfAborted();
    const active = clerk.client?.sessions.some((session) => {
      return session.id === sessionId && session.status === "active";
    });
    if (
      !switches[FeatureSwitchKey.HostedSiteAccountSwitch] ||
      !active ||
      clerk.session?.id === sessionId
    ) {
      throw new Error("Account unavailable");
    }
    // setActive can resolve before the browser replaces this document.
    // Keep the picker locked only when Clerk handed off to a navigation.
    let redirecting = false;
    await clerk.setActive({
      session: sessionId,
      navigate: ({ session, decorateUrl }) => {
        signal.throwIfAborted();
        const redirect = session.currentTask
          ? resolveAppAuthUrl(`/sign-in/tasks/${session.currentTask.key}`, {
              redirectUrl: destination.href,
            })
          : destination.href;
        location.replace(decorateUrl(redirect));
        redirecting = true;
      },
    });
    signal.throwIfAborted();
    return redirecting ? "redirecting" : "idle";
  },
);
