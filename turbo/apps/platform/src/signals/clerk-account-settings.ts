import { command } from "ccstate";

import { clerkAccountAppearance } from "../views/auth-v1/clerk-auth-appearance.ts";
import { clerk$, ensureClerkUiLoaded$ } from "./auth.ts";

export const openClerkAccountSettings$ = command(
  async ({ get, set }, signal: AbortSignal) => {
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
