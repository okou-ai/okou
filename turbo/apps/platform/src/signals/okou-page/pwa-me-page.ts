import { command } from "ccstate";
import {
  refreshAccountMenuOnOpen$,
  sidebarSubscriptionUsage$,
} from "./account-menu-subscriptions.ts";

/** Opening Me refreshes balances and subscription usage just like the account menu. */
export const initializePwaMePage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    await Promise.all([
      set(refreshAccountMenuOnOpen$, signal),
      get(sidebarSubscriptionUsage$),
    ]);
  },
);
