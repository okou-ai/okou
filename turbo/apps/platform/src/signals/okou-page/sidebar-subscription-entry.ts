import { command, computed, state } from "ccstate";
import { reloadThirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import {
  openSettingsDialogAt$,
  settingsDialogOpen$,
} from "./settings/settings-dialog.ts";
import {
  accountMenuCodexResetDialog$,
  setAccountMenuCodexResetDialog$,
} from "./settings/personal-model-providers.ts";

const open$ = state(false);

export const closeSidebarSubscriptionUsage$ = command(({ set }) => {
  set(open$, false);
});

export const sidebarSubscriptionOpen$ = computed((get) => {
  return (
    get(open$) &&
    !get(settingsDialogOpen$) &&
    !get(accountMenuCodexResetDialog$).open
  );
});

export const previewSidebarSubscriptionUsage$ = command(
  ({ get, set }, open: boolean) => {
    if (get(settingsDialogOpen$) || get(accountMenuCodexResetDialog$).open) {
      return;
    }
    set(open$, open);
    if (open) {
      set(reloadThirdPartySubscriptions$);
    }
  },
);

export const openSidebarSubscriptionUsageDialog$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(closeSidebarSubscriptionUsage$);
    await set(openSettingsDialogAt$, "model", signal);
  },
);

export const openSidebarSubscriptionResetDialog$ = command(
  ({ set }, resetCredits: number | null) => {
    set(closeSidebarSubscriptionUsage$);
    set(setAccountMenuCodexResetDialog$, { open: true, resetCredits });
  },
);
