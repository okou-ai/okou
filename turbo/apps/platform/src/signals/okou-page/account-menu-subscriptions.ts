import { command, computed } from "ccstate";
import type {
  ModelProviderResponse,
  ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  fallbackSubscriptionUsage,
  formatSubscriptionPlan,
  subscriptionUsageWindowRemainingPercent,
  subscriptionUsageWindows,
} from "../../lib/subscription-usage-windows.ts";
import { reloadThirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import { reloadAccountMenuCreditBalances$ } from "./billing.ts";
import {
  accountMenuCodexResetDialog$,
  personalConfiguredProviders$,
  resetPersonalCodexSubscriptionUsage$,
  setAccountMenuCodexResetDialog$,
} from "./settings/personal-model-providers.ts";

type AccountMenuSubscriptionUsage = NonNullable<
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
  readonly nextResetAt?: string | null;
  readonly resetPassed: boolean;
  readonly credits?: ModelProviderResponse["subscriptionCredits"];
  readonly resetCredits?: number | null;
  readonly resetCreditsNextExpiresAt?: string | null;
}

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
  { type: "grok", label: "Grok" },
] as const satisfies readonly {
  readonly type: ModelProviderType;
  readonly label: string;
}[];

export const refreshAccountMenuOnOpen$ = command(
  ({ set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(reloadThirdPartySubscriptions$);
    return set(reloadAccountMenuCreditBalances$, signal);
  },
);

export const confirmAccountMenuCodexUsageReset$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const dialog = get(accountMenuCodexResetDialog$);
    await set(resetPersonalCodexSubscriptionUsage$, signal);
    signal.throwIfAborted();
    // The reset command invalidates this query. Keep confirmation locked
    // until the replacement usage is ready.
    await get(sidebarSubscriptionUsage$);
    signal.throwIfAborted();
    if (get(accountMenuCodexResetDialog$) === dialog) {
      set(setAccountMenuCodexResetDialog$, { ...dialog, open: false });
    }
  },
);

function accountMenuSubscriptionUsageRows(
  providers: readonly ModelProviderResponse[],
): readonly AccountMenuSubscriptionUsageRow[] {
  return ACCOUNT_MENU_SUBSCRIPTION_PROVIDERS.flatMap((definition) => {
    const provider = providers.find((candidate) => {
      return candidate.type === definition.type && candidate.isActive !== false;
    });
    if (!provider) {
      return [];
    }
    const usage = fallbackSubscriptionUsage(provider);
    if (provider.needsReconnect && !usage) {
      return [];
    }
    const credits = provider.needsReconnect
      ? undefined
      : provider.subscriptionCredits;
    const plan =
      provider.type === "antigravity" ? formatSubscriptionPlan(provider) : null;
    const previous = provider.subscriptionUsageBeforeReset;
    // A short-only Codex report is hidden here, including after it expires.
    const resetPassed =
      !usage &&
      !!(provider.type === "codex-oauth-token" ? previous?.weekly : previous);
    return [
      {
        type: definition.type,
        label: plan ? `${definition.label} ${plan}` : definition.label,
        usage,
        usageCachedAt: resetPassed
          ? previous?.observedAt
          : provider.subscriptionUsageCachedAt,
        nextResetAt:
          usage || provider.subscriptionResetPeriod
            ? null
            : provider.subscriptionNextResetAt,
        resetPassed,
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
