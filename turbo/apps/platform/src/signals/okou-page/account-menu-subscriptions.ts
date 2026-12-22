import { command, computed, state } from "ccstate";
import type {
  ModelProviderResponse,
  ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  fallbackSubscriptionUsage,
  formatSubscriptionPlan,
  subscriptionUsageDisplayWindows,
  subscriptionUsageWindowRemainingPercent,
  subscriptionUsageWindows,
} from "../../lib/subscription-usage-windows.ts";
import { reloadThirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import { detach, Reason } from "../utils.ts";
import { reloadAccountMenuCreditBalances$ } from "./billing.ts";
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
  readonly usageCachedAt?: string | null;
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
      set(reloadThirdPartySubscriptions$);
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

export const refreshAccountMenuOnOpen$ = command(
  (
    { set },
    args: {
      readonly showSubscriptionEntry: boolean;
      readonly linkingEnabled: boolean;
      readonly subscriptionRowsCacheKey: AccountMenuSubscriptionUsageRowsCacheKey;
    },
    signal: AbortSignal,
  ): void => {
    // Refresh credit balances every time the menu opens so the displayed
    // remaining credits reflect the latest usage.
    detach(
      set(reloadAccountMenuCreditBalances$, signal),
      Reason.DomCallback,
      "reload account menu credit balances",
    );
    if (args.showSubscriptionEntry) {
      if (args.linkingEnabled) {
        set(reloadThirdPartySubscriptions$);
      }
      return;
    }

    detach(
      set(
        reloadAccountMenuSubscriptionUsageRows$,
        args.subscriptionRowsCacheKey,
        signal,
      ),
      Reason.DomCallback,
      "reload account menu subscriptions",
    );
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
      subscriptionUsageDisplayWindows(usage).length === 0 &&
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
        usageCachedAt: provider.subscriptionUsageCachedAt,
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
