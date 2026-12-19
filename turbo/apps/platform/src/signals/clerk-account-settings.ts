import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed } from "ccstate";

import { clerkAccountAppearance } from "../views/auth-v1/clerk-auth-appearance.ts";
import { clerk$, ensureClerkUiLoaded$ } from "./auth.ts";
import { featureSwitches$ } from "./external/feature-switch.ts";

export const accountSettingsDialogEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.AccountSettingsDialog];
});

export const openClerkAccountSettings$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const enabled = await get(accountSettingsDialogEnabled$);
    signal.throwIfAborted();
    if (!enabled) {
      return;
    }
    const clerk = await get(clerk$);
    signal.throwIfAborted();
    await set(ensureClerkUiLoaded$, signal);
    signal.throwIfAborted();
    clerk.openUserProfile({
      appearance: clerkAccountAppearance,
      apiKeysProps: { hide: true },
    });
  },
);
