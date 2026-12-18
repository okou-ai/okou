import { command, computed, state } from "ccstate";
import { pageVersion$ } from "../page-signal.ts";
import { reloadThirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import {
  openSettingsDialogAt$,
  settingsDialogOpen$,
} from "./settings/settings-dialog.ts";
import {
  accountMenuCodexResetDialog$,
  setAccountMenuCodexResetDialog$,
} from "./settings/personal-model-providers.ts";

const openPage$ = state<number | null>(null);

export const sidebarSubscriptionOpen$ = computed((get) => {
  return (
    get(openPage$) === get(pageVersion$) &&
    !get(settingsDialogOpen$) &&
    !get(accountMenuCodexResetDialog$).open
  );
});

export const previewSidebarSubscriptionUsage$ = command(
  ({ get, set }, open: boolean) => {
    if (get(settingsDialogOpen$) || get(accountMenuCodexResetDialog$).open) {
      return;
    }
    set(openPage$, open ? get(pageVersion$) : null);
    if (open) {
      set(reloadThirdPartySubscriptions$);
    }
  },
);

export const openSidebarSubscriptionUsageDialog$ = command(
  async ({ set }, signal: AbortSignal) => {
    set(openPage$, null);
    await set(openSettingsDialogAt$, "model", signal);
  },
);

export const openSidebarSubscriptionResetDialog$ = command(
  ({ set }, resetCredits: number | null) => {
    set(openPage$, null);
    set(setAccountMenuCodexResetDialog$, { open: true, resetCredits });
  },
);
