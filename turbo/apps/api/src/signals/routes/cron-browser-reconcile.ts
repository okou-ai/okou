import { cronBrowserReconcileContract } from "@okouai/api-contracts/contracts/cron";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { joinAll } from "../utils";
import { reconcileBrowserUserActions$ } from "../services/browser-user-actions.service";
import { reconcileBrowsers$ } from "../services/browser-reconcile.service";
import { cleanupBrowserScreenshots$ } from "../services/browser-screenshot-cleanup.service";
import { cronRoute } from "./cron-auth";

const reconcileBrowsersRoute$ = cronRoute(
  command(async ({ set }, signal: AbortSignal) => {
    const [userActions, browsers] = await joinAll([
      set(reconcileBrowserUserActions$, 20, signal),
      set(reconcileBrowsers$, null, signal),
    ]);
    signal.throwIfAborted();
    const screenshots = await set(
      cleanupBrowserScreenshots$,
      { limit: 20, chatThreadId: null },
      signal,
    );
    return {
      checked: userActions + browsers.checked + screenshots.checked,
      stopped: browsers.stopped + screenshots.cleaned,
      errors: browsers.errors + screenshots.errors,
    };
  }),
);

export const cronBrowserReconcileRoutes: readonly RouteEntry[] = [
  {
    route: cronBrowserReconcileContract.reconcile,
    handler: reconcileBrowsersRoute$,
  },
];
