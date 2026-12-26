import { command, computed, state } from "ccstate";
import { timeout } from "signal-timers";
import { toast } from "@okouai/ui/components/ui/sonner";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import type { ResetPersonalModelProviderSubscriptionUsageResponse } from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  activatePersonalModelProviderAccount$,
  deletePersonalModelProviderAccount$,
  resetPersonalCodexAccountSubscriptionUsage$ as resetPersonalCodexAccountSubscriptionUsageRequest$,
  resetPersonalCodexSubscriptionUsage$ as resetPersonalCodexSubscriptionUsageRequest$,
} from "../../external/personal-model-providers.ts";
import { i18n } from "../../../i18n/index.ts";
import { now } from "../../../lib/time.ts";
import { authenticatedSessionKey$ } from "../../auth.ts";
import { resetSignal, createDeferredPromise } from "../../utils.ts";
import { observeProviderAccounts$ } from "../../external/user-models.ts";
import { thirdPartySubscriptions$ } from "../../external/third-party-subscriptions.ts";

// ---------------------------------------------------------------------------
// Account dialogs
// ---------------------------------------------------------------------------

const internalSettingsCodexResetDialog$ = state({
  open: false,
  resetCredits: null as number | null,
  accountId: null as string | null,
});
const internalAccountMenuCodexResetDialog$ = state({
  open: false,
  resetCredits: null as number | null,
});
interface PersonalAccountDisconnectDialogState {
  readonly account: ModelProviderResponse;
  readonly fallbackIndex: number;
}

const internalPersonalAccountDisconnectDialog$ =
  state<PersonalAccountDisconnectDialogState | null>(null);

export const settingsCodexResetDialog$ = computed((get) => {
  return get(internalSettingsCodexResetDialog$);
});

export const accountMenuCodexResetDialog$ = computed((get) => {
  return get(internalAccountMenuCodexResetDialog$);
});

export const personalAccountDisconnectDialog$ = computed((get) => {
  return get(internalPersonalAccountDisconnectDialog$);
});

export const setSettingsCodexResetDialog$ = command(
  (
    { set },
    dialog: {
      open: boolean;
      resetCredits: number | null;
      accountId: string | null;
    },
  ) => {
    set(internalSettingsCodexResetDialog$, dialog);
  },
);

export const setAccountMenuCodexResetDialog$ = command(
  ({ set }, dialog: { open: boolean; resetCredits: number | null }) => {
    set(internalAccountMenuCodexResetDialog$, dialog);
  },
);

export const setPersonalAccountDisconnectDialog$ = command(
  ({ set }, dialog: PersonalAccountDisconnectDialogState | null) => {
    set(internalPersonalAccountDisconnectDialog$, dialog);
  },
);

// ---------------------------------------------------------------------------
// Derived state
// ---------------------------------------------------------------------------

export const personalConfiguredProviders$ = computed(async (get) => {
  const { subscriptions } = await get(thirdPartySubscriptions$);
  // Consumers read one provider at a time, so ranking every active account
  // first keeps each provider's default account ahead of its other accounts.
  // Comparing activity only within a provider is not a consistent ordering:
  // the result would depend on the response order across providers.
  return [...subscriptions].sort((a, b) => {
    const aActive = a.isActive === true;
    const bActive = b.isActive === true;
    if (aActive !== bActive) {
      return aActive ? -1 : 1;
    }
    return new Date(a.createdAt).getTime() - new Date(b.createdAt).getTime();
  });
});

// Only the Models table estimates remaining quota. Keep cached observations
// intact for account selection, rate-limit recovery and reset controls.
type Usage = NonNullable<ModelProviderResponse["subscriptionUsage"]>;

function remainingAt(accounts: readonly ModelProviderResponse[], time: number) {
  let nextReset = Infinity;
  function project<T extends Usage["fiveHour"]>(window: T): T {
    if (
      !window?.resetAt ||
      (window.remainingPercent === null && window.usedPercent === null)
    ) {
      return window;
    }
    const reset = Date.parse(window.resetAt);
    if (reset <= time) {
      return { ...window, usedPercent: 0, remainingPercent: 100 };
    }
    if (reset < nextReset) {
      nextReset = reset;
    }
    return window;
  }

  const providers = accounts.map((account) => {
    const previous = account.subscriptionUsageBeforeReset;
    const usage = previous ?? account.subscriptionUsage;
    if (!usage || account.needsReconnect) {
      return account;
    }
    return {
      ...account,
      subscriptionUsageCachedAt:
        previous?.observedAt ?? account.subscriptionUsageCachedAt,
      subscriptionUsage: {
        fiveHour: project(usage.fiveHour),
        weekly: project(usage.weekly),
        modelWindows: usage.modelWindows?.map(project),
      },
    };
  });
  return { providers, nextReset };
}

const MAX_TIMEOUT_MS = 2_147_483_647;
const resetSection$ = resetSignal();
const resetDeadline$ = resetSignal();
const table$ = state<Promise<ModelProviderResponse[]> | null>(null);
export const settingsProviders$ = computed((get) => {
  return get(table$) ?? Promise.resolve([]);
});

// The shared read can outlive Settings. Only the active section may project
// its result or schedule another wakeup. No API call is needed at reset.
const projectUsage$ = command(
  (
    { set },
    accounts: readonly ModelProviderResponse[],
    signal: AbortSignal,
  ) => {
    const time = now();
    const { providers, nextReset } = remainingAt(accounts, time);
    if (Number.isFinite(nextReset)) {
      timeout(
        () => {
          const next = set(projectUsage$, accounts, signal);
          set(table$, Promise.resolve(next));
        },
        Math.min(MAX_TIMEOUT_MS, nextReset - time),
        { signal },
      );
    }
    return providers;
  },
);

const readUsage$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(authenticatedSessionKey$)) {
    return [];
  }
  const accounts = await get(personalConfiguredProviders$);
  signal.throwIfAborted();
  return set(projectUsage$, accounts, signal);
});

const refreshUsage$ = command(({ set }, section: AbortSignal) => {
  const signal = set(resetDeadline$, section);
  // A navigation can supersede the read before the loadable subscribes.
  const request = createDeferredPromise<ModelProviderResponse[]>(
    { rejection: "owner" },
    signal,
  );
  request.resolve(set(readUsage$, signal));
  set(table$, request.promise);
});

export const syncModelsSection$ = command(
  ({ get, set }, parent: AbortSignal | null) => {
    if (!parent) {
      if (get(table$)) {
        set(resetSection$);
      }
      return;
    }
    if (get(table$)) {
      return;
    }
    const section = set(resetSection$, parent);
    section.addEventListener(
      "abort",
      () => {
        set(table$, null);
      },
      { once: true },
    );
    set(observeProviderAccounts$, refreshUsage$, section);
    set(refreshUsage$, section);
  },
);

export const activatePersonalOAuthCredentialAccount$ = command(
  async ({ set }, id: string, signal: AbortSignal) => {
    await set(activatePersonalModelProviderAccount$, id, signal);
    signal.throwIfAborted();
    toast.success(
      i18n.t(($) => {
        return $.settings.models.toasts.accountSwitched;
      }),
    );
    signal.throwIfAborted();
  },
);

export const confirmPersonalAccountDisconnect$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const dialog = get(internalPersonalAccountDisconnectDialog$);
    if (!dialog) {
      return;
    }
    await set(deletePersonalModelProviderAccount$, dialog.account.id, signal);
    signal.throwIfAborted();
    if (get(internalPersonalAccountDisconnectDialog$) === dialog) {
      set(setPersonalAccountDisconnectDialog$, null);
    }
    toast.success(
      i18n.t(($) => {
        return $.settings.models.toasts.accountDisconnected;
      }),
    );
  },
);

const runPersonalCodexSubscriptionUsageReset$ = command(
  async (
    _context,
    request: () => Promise<ResetPersonalModelProviderSubscriptionUsageResponse>,
    signal: AbortSignal,
  ) => {
    const result = await request();
    signal.throwIfAborted();

    switch (result.outcome) {
      case "reset":
      case "alreadyRedeemed": {
        toast.success(
          i18n.t(($) => {
            return $.settings.models.toasts.reset;
          }),
        );
        break;
      }
      case "nothingToReset": {
        toast.info(
          i18n.t(($) => {
            return $.settings.models.toasts.resetUnneeded;
          }),
        );
        break;
      }
      case "noCredit": {
        toast.error(
          i18n.t(($) => {
            return $.settings.models.toasts.resetUnavailable;
          }),
        );
        break;
      }
    }
    return result;
  },
);

export const resetPersonalCodexSubscriptionUsage$ = command(
  ({ set }, signal: AbortSignal) => {
    return set(
      runPersonalCodexSubscriptionUsageReset$,
      () => {
        return set(
          resetPersonalCodexSubscriptionUsageRequest$,
          { idempotencyKey: crypto.randomUUID() },
          signal,
        );
      },
      signal,
    );
  },
);

export const confirmSettingsCodexUsageReset$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const dialog = get(settingsCodexResetDialog$);
    const accountId = dialog.accountId;
    if (!accountId) {
      return;
    }
    await set(resetPersonalCodexAccountSubscriptionUsage$, accountId, signal);
    await get(personalConfiguredProviders$);
    signal.throwIfAborted();
    if (get(settingsCodexResetDialog$) === dialog) {
      set(setSettingsCodexResetDialog$, { ...dialog, open: false });
    }
  },
);

export const resetPersonalCodexAccountSubscriptionUsage$ = command(
  ({ set }, id: string, signal: AbortSignal) => {
    return set(
      runPersonalCodexSubscriptionUsageReset$,
      () => {
        return set(
          resetPersonalCodexAccountSubscriptionUsageRequest$,
          { id, idempotencyKey: crypto.randomUUID() },
          signal,
        );
      },
      signal,
    );
  },
);
