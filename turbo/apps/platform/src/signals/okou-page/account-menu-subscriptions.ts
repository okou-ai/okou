import { command, computed, state } from "ccstate";
import type {
  ModelProviderResponse,
  ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  formatSubscriptionPlan,
  subscriptionUsageWindowRemainingPercent,
  subscriptionUsageWindows,
} from "../../lib/subscription-usage-windows.ts";
import { refreshThirdPartySubscriptionsIfStale$ } from "../external/third-party-subscriptions.ts";
import {
  accountMenuCodexResetDialog$,
  personalConfiguredProviders$,
  resetPersonalCodexSubscriptionUsage$,
  setAccountMenuCodexResetDialog$,
} from "./settings/personal-model-providers.ts";

export type AccountMenuSubscriptionUsage = NonNullable<
  ModelProviderResponse["subscriptionUsage"]
>;
export type AccountMenuSubscriptionUsageWindow = NonNullable<
  AccountMenuSubscriptionUsage["fiveHour"]
>;

export interface AccountMenuSubscriptionUsageRow {
  readonly type: ModelProviderType;
  readonly label: string;
  readonly usage: AccountMenuSubscriptionUsage | null;
  readonly credits?: ModelProviderResponse["subscriptionCredits"];
  readonly resetCredits?: number | null;
  readonly resetCreditsNextExpiresAt?: string | null;
}

export type AccountMenuSubscriptionUsageRowsCacheKey = string | null;

/** The rail follows connection, account-switch, and usage invalidations directly. */
export const sidebarSubscriptionUsage$ = computed(async (get) => {
  const rows = accountMenuSubscriptionUsageRows(
    await get(personalConfiguredProviders$),
  );
  const lowUsage = rows.some((row) => {
    return subscriptionUsageWindows(row.usage).some(({ kind, window }) => {
      if (row.type === "codex-oauth-token" && kind !== "week") {
        return false;
      }
      const remaining = subscriptionUsageWindowRemainingPercent(window);
      return remaining !== null && remaining < 20;
    });
  });
  return { rows, lowUsage };
});

export const ACCOUNT_MENU_SUBSCRIPTION_PROVIDERS = [
  { type: "codex-oauth-token", label: "ChatGPT" },
  { type: "claude-code-oauth-token", label: "Claude" },
  { type: "antigravity", label: "Google AI" },
] as const satisfies readonly {
  readonly type: ModelProviderType;
  readonly label: string;
}[];

interface AccountMenuSubscriptionUsageRowsCache {
  readonly key: AccountMenuSubscriptionUsageRowsCacheKey;
  readonly rows: readonly AccountMenuSubscriptionUsageRow[] | null;
}

const internalAccountMenuSubscriptionUsageRowsRequestId$ = state(0);
const internalAccountMenuSubscriptionUsageRowsRefreshPromise$ =
  state<Promise<void> | null>(null);
const internalAccountMenuSubscriptionUsageRowsCache$ =
  state<AccountMenuSubscriptionUsageRowsCache>({
    key: null,
    rows: null,
  });

export const accountMenuSubscriptionUsageRowsCache$ = computed((get) => {
  return get(internalAccountMenuSubscriptionUsageRowsCache$);
});

export const accountMenuSubscriptionUsageRowsRefreshPromise$ = computed(
  (get) => {
    return get(internalAccountMenuSubscriptionUsageRowsRefreshPromise$);
  },
);

export const reloadAccountMenuSubscriptionUsageRows$ = command(
  (
    { get, set },
    key: AccountMenuSubscriptionUsageRowsCacheKey,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const requestId =
      get(internalAccountMenuSubscriptionUsageRowsRequestId$) + 1;
    set(internalAccountMenuSubscriptionUsageRowsRequestId$, requestId);

    const promise = (async () => {
      set(refreshThirdPartySubscriptionsIfStale$);
      const providers = await get(personalConfiguredProviders$);
      signal.throwIfAborted();
      if (
        get(internalAccountMenuSubscriptionUsageRowsRequestId$) !== requestId
      ) {
        return;
      }
      const rows = accountMenuSubscriptionUsageRows(providers);
      set(internalAccountMenuSubscriptionUsageRowsCache$, { key, rows });
    })();

    set(internalAccountMenuSubscriptionUsageRowsRefreshPromise$, promise);

    return promise;
  },
);

export const confirmAccountMenuCodexUsageReset$ = command(
  async (
    { get, set },
    key: AccountMenuSubscriptionUsageRowsCacheKey,
    signal: AbortSignal,
  ) => {
    const dialog = get(accountMenuCodexResetDialog$);
    await set(resetPersonalCodexSubscriptionUsage$, signal);
    await set(reloadAccountMenuSubscriptionUsageRows$, key, signal);
    if (get(accountMenuCodexResetDialog$) === dialog) {
      set(setAccountMenuCodexResetDialog$, { ...dialog, open: false });
    }
  },
);

export function accountMenuSubscriptionUsageRows(
  providers: readonly ModelProviderResponse[],
): readonly AccountMenuSubscriptionUsageRow[] {
  return ACCOUNT_MENU_SUBSCRIPTION_PROVIDERS.flatMap((definition) => {
    const provider = providers.find((candidate) => {
      return candidate.type === definition.type;
    });
    if (!provider) {
      return [];
    }
    const usage = fallbackSubscriptionUsage(provider);
    const credits = provider.needsReconnect
      ? undefined
      : provider.subscriptionCredits;
    if (
      (provider.type !== "antigravity" || provider.needsReconnect) &&
      subscriptionUsageWindows(usage).length === 0 &&
      credits === undefined
    ) {
      return [];
    }
    const plan =
      provider.type === "antigravity" ? formatSubscriptionPlan(provider) : null;
    return [
      {
        type: definition.type,
        label: plan ? `${definition.label} ${plan}` : definition.label,
        usage,
        ...(credits === undefined ? {} : { credits }),
        ...(provider.type !== "codex-oauth-token" ||
        provider.subscriptionResetCredits === undefined
          ? {}
          : {
              resetCredits: provider.subscriptionResetCredits,
              resetCreditsNextExpiresAt:
                provider.subscriptionResetCreditsNextExpiresAt ?? null,
            }),
      },
    ];
  });
}

function fallbackSubscriptionUsage(
  provider: ModelProviderResponse,
): AccountMenuSubscriptionUsage | null {
  if (subscriptionUsageWindows(provider.subscriptionUsage).length > 0) {
    return provider.subscriptionUsage ?? null;
  }
  if (provider.needsReconnect) {
    return null;
  }

  const resetAt = provider.subscriptionNextResetAt?.trim();
  if (!resetAt) {
    return null;
  }

  const resetPeriod = provider.subscriptionResetPeriod?.trim().toLowerCase();
  const window = {
    usedPercent: null,
    remainingPercent: null,
    resetAt,
    windowSeconds: resetPeriod?.includes("5") ? 18_000 : 604_800,
  };

  return resetPeriod?.includes("5")
    ? { fiveHour: window, weekly: null }
    : { fiveHour: null, weekly: window };
}
