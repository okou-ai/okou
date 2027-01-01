import type { GrokAccount } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { command, computed, state } from "ccstate";
import { delay } from "signal-timers";
import { iso, object } from "zod";
import { fetchResource } from "../../../lib/resource-fetch.ts";
import { resetSignal, setLoop } from "../../utils.ts";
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
import { monotonicNow, now } from "../../../lib/time.ts";
import { thirdPartySubscriptions$ } from "../../external/third-party-subscriptions.ts";
import { changeGrokAccount$ } from "./grok-device-auth.ts";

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

type PersonalAccount =
  ModelProviderResponse | (GrokAccount & { readonly type: "grok" });

interface PersonalAccountDisconnectDialogState {
  readonly account: PersonalAccount;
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

export type SettingsAccount = ModelProviderResponse & {
  readonly globalResetAt?: string | null;
};

function codexObservationTime(account: ModelProviderResponse) {
  if (
    account.type !== "codex-oauth-token" ||
    account.needsReconnect ||
    account.lastRefreshErrorCode
  ) {
    return null;
  }
  return (
    account.subscriptionUsageBeforeReset?.observedAt ??
    account.subscriptionUsageCachedAt
  );
}

const codexResetAt$ = state<string | null>(null);
const codexForecastExpiresAt$ = state(0);
const codexResetSchema = object({
  last_reset_at: iso.datetime({ offset: true }),
});
const CODEX_RESET_INTERVAL_MS = 60_000;

// Only last_reset_at records a confirmed reset. Announcements and banked
// credits do not replenish the windows (https://codex-reset.com/developers).
const codexForecast$ = computed(async (get) => {
  get(codexForecastExpiresAt$);
  const response = await fetchResource("https://codex-reset.com/api/forecast", {
    referrerPolicy: "no-referrer",
  });
  const forecast = response.ok
    ? codexResetSchema.safeParse(await response.json()).data
    : undefined;
  return {
    resetAt: forecast?.last_reset_at,
    rateLimited: response.status === 429,
  };
});

export const watchCodexResets$ = command(
  ({ get, set }, signal: AbortSignal) => {
    setLoop(
      async () => {
        const accounts = await get(personalConfiguredProviders$);
        signal.throwIfAborted();
        if (!accounts.some(codexObservationTime)) {
          return false;
        }
        const time = monotonicNow();
        if (time >= get(codexForecastExpiresAt$)) {
          set(codexForecastExpiresAt$, time + CODEX_RESET_INTERVAL_MS);
        }
        const { resetAt, rateLimited } = await get(codexForecast$);
        signal.throwIfAborted();
        const previous = get(codexResetAt$);
        if (
          resetAt &&
          Date.parse(resetAt) <= now() &&
          (!previous || Date.parse(resetAt) > Date.parse(previous))
        ) {
          set(codexResetAt$, resetAt);
        }
        return rateLimited;
      },
      CODEX_RESET_INTERVAL_MS,
      signal,
      { testIntervalMs: 0 },
    );
  },
);

const resetClock$ = state(0);
const settingsUsage$ = computed(async (get) => {
  get(resetClock$);
  const accounts = await get(personalConfiguredProviders$);
  const time = now();
  const globalReset = get(codexResetAt$);
  let nextReset = Infinity;
  function project<T extends Usage["fiveHour"]>(
    window: T,
    resetAt: string | null,
  ): T {
    if (
      !window ||
      (window.remainingPercent === null && window.usedPercent === null)
    ) {
      return window;
    }
    const deadline = resetAt ?? window.resetAt;
    if (!deadline) {
      return window;
    }
    const reset = Date.parse(deadline);
    if (reset <= time) {
      return {
        ...window,
        usedPercent: 0,
        remainingPercent: 100,
        resetAt: deadline,
      };
    }
    if (reset < nextReset) {
      nextReset = reset;
    }
    return window;
  }

  const providers = accounts.map((account): SettingsAccount => {
    const previous = account.subscriptionUsageBeforeReset;
    const usage = previous ?? account.subscriptionUsage;
    if (!usage || account.needsReconnect) {
      return account;
    }
    const codexObservedAt = codexObservationTime(account);
    const resetAt =
      globalReset &&
      codexObservedAt &&
      Date.parse(codexObservedAt) < Date.parse(globalReset)
        ? globalReset
        : null;
    return {
      ...account,
      globalResetAt: resetAt,
      subscriptionUsageCachedAt:
        previous?.observedAt ?? account.subscriptionUsageCachedAt,
      subscriptionUsage: {
        fiveHour: project(usage.fiveHour, resetAt),
        weekly: project(usage.weekly, resetAt),
        modelWindows: usage.modelWindows?.map((window) => {
          return project(window, resetAt);
        }),
      },
    };
  });
  return { providers, nextReset };
});

export const settingsProviders$ = computed(async (get) => {
  const { revision, grokAccounts } = await get(thirdPartySubscriptions$);
  const { providers } = await get(settingsUsage$);
  return { revision, subscriptions: providers, grokAccounts };
});

// Sleep until the earliest visible reset. A new report replaces the wait,
// and leaving Models cancels it. Ticks never invalidate the API response.
const replaceDeadline$ = resetSignal();
const MAX_TIMEOUT_MS = 2_147_483_647;
export const scheduleUsageResets$ = command(
  ({ get, set }, owner: AbortSignal) => {
    const signal = set(replaceDeadline$, owner);
    set(resetClock$, (tick) => {
      return tick + 1;
    });
    let previous: Promise<unknown> | undefined;
    setLoop(
      async () => {
        const snapshot = get(settingsUsage$);
        // A failed read belongs to the table's loadable. Wait for invalidation.
        if (snapshot === previous) {
          return true;
        }
        previous = snapshot;
        const { nextReset } = await snapshot;
        signal.throwIfAborted();
        if (!Number.isFinite(nextReset)) {
          return true;
        }
        await delay(Math.min(MAX_TIMEOUT_MS, Math.max(0, nextReset - now())), {
          signal,
        });
        signal.throwIfAborted();
        previous = undefined;
        if (now() >= nextReset) {
          set(resetClock$, (tick) => {
            return tick + 1;
          });
        }
        return false;
      },
      0,
      signal,
    );
  },
);

export const activatePersonalOAuthCredentialAccount$ = command(
  async (
    { set },
    account: Pick<PersonalAccount, "type" | "id">,
    signal: AbortSignal,
  ) => {
    if (account.type === "grok") {
      await set(changeGrokAccount$, "activate", account.id, signal);
    } else {
      await set(activatePersonalModelProviderAccount$, account.id, signal);
    }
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
    if (dialog.account.type === "grok") {
      await set(changeGrokAccount$, "disconnect", dialog.account.id, signal);
    } else {
      await set(deletePersonalModelProviderAccount$, dialog.account.id, signal);
    }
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
