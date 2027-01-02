import type {
  ModelProviderResponse,
  PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state, type Command } from "ccstate";
import { reloadThirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import { subscriptionReload$ } from "../external/user-models.ts";
import type { SubscriptionLinkingProvider } from "./subscription-linking.ts";

const accountAddSwitches: Readonly<
  Partial<Record<PersonalSubscriptionProviderType, FeatureSwitchKey>>
> = {
  grok: FeatureSwitchKey.GrokSubscription,
} as const;

export function isAccountAdditionEnabled(
  provider: PersonalSubscriptionProviderType,
  features: Record<FeatureSwitchKey, boolean> | undefined,
) {
  const feature = accountAddSwitches[provider];
  return feature === undefined || features?.[feature] === true;
}

interface PersonalAccounts<T extends ModelProviderResponse> {
  readonly revision: number;
  readonly subscriptions: readonly T[];
}

export interface PersonalAccountGroup<T = ModelProviderResponse> {
  readonly provider: SubscriptionLinkingProvider;
  readonly revision: number;
  readonly accounts: readonly T[];
  readonly canAdd: boolean;
  readonly feature?: FeatureSwitchKey;
}

export function personalAccountGroups<T extends ModelProviderResponse>(
  { revision, subscriptions }: PersonalAccounts<T>,
  features: Record<FeatureSwitchKey, boolean> | undefined,
) {
  function subscription(
    provider: PersonalSubscriptionProviderType,
  ): PersonalAccountGroup<T> | null {
    const feature = accountAddSwitches[provider];
    const accounts = subscriptions.filter((account) => {
      return account.type === provider;
    });
    const enabled = isAccountAdditionEnabled(provider, features);
    if (!enabled && accounts.length === 0) {
      return null;
    }
    const canAdd =
      enabled &&
      accounts.every((account) => {
        return account.hideAccountIdentity === true;
      });
    return { provider, revision, accounts, canAdd, feature };
  }

  return {
    "codex-oauth-token": subscription("codex-oauth-token"),
    "claude-code-oauth-token": subscription("claude-code-oauth-token"),
    antigravity: subscription("antigravity"),
    grok: subscription("grok"),
  };
}

const cancelling$ = state<readonly SubscriptionLinkingProvider[]>([]);
const cancellationRefresh$ = state<{
  provider: SubscriptionLinkingProvider;
  previous: number;
  revision: number;
} | null>(null);

// Device codes poll for approval. Manual flows cannot have linked an account
// until they submit a code or redirect.
interface SignInSession {
  readonly sessionToken: string;
  readonly submitted?: boolean;
}

export const cancelPersonalSignIn$ = command(
  async (
    { get, set },
    provider: SubscriptionLinkingProvider,
    cancelSession$: Command<Promise<void>, [string, AbortSignal]>,
    session: SignInSession,
    signal: AbortSignal,
  ) => {
    set(cancelling$, (providers) => {
      return [...providers, provider];
    });
    const cancellation = set(cancelSession$, session.sessionToken, signal);
    await cancellation.finally(() => {
      if (session.submitted !== false) {
        const previous = get(subscriptionReload$);
        set(reloadThirdPartySubscriptions$);
        set(cancellationRefresh$, {
          provider,
          previous,
          revision: get(subscriptionReload$),
        });
      }
      set(cancelling$, (providers) => {
        // Two explicit reconnects can leave two cancellations for one provider.
        const finished = providers.indexOf(provider);
        return providers.filter((_, index) => {
          return index !== finished;
        });
      });
    });
  },
);

export const personalAccountChanges$ = computed((get) => {
  const revision = get(subscriptionReload$);
  const refresh = get(cancellationRefresh$);
  return {
    cancelling: get(cancelling$),
    revision,
    cancellation: refresh?.revision === revision ? refresh : null,
  };
});
