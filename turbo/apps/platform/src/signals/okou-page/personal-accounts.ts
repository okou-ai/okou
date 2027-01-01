import type {
  ModelProviderResponse,
  PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import type { GrokAccount } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state, type Command } from "ccstate";
import { reloadThirdPartySubscriptions$ } from "../external/third-party-subscriptions.ts";
import { subscriptionReload$ } from "../external/user-models.ts";
import type { SubscriptionLinkingProvider } from "./subscription-linking.ts";

interface PersonalAccounts<T extends ModelProviderResponse> {
  readonly revision: number;
  readonly subscriptions: readonly T[];
  readonly grokAccounts: readonly GrokAccount[];
}

export interface PersonalAccountGroup<T = ModelProviderResponse | GrokAccount> {
  readonly provider: SubscriptionLinkingProvider;
  readonly revision: number;
  readonly accounts: readonly T[];
  readonly canAdd: boolean;
  readonly feature?: FeatureSwitchKey;
}

export function personalAccountGroups<T extends ModelProviderResponse>(
  { revision, subscriptions, grokAccounts }: PersonalAccounts<T>,
  features: Record<FeatureSwitchKey, boolean> | undefined,
) {
  function group<A extends ModelProviderResponse | GrokAccount>(
    provider: SubscriptionLinkingProvider,
    accounts: readonly A[],
    feature?: FeatureSwitchKey,
  ): PersonalAccountGroup<A> | null {
    const enabled = feature === undefined || features?.[feature] === true;
    if (!enabled && accounts.length === 0) {
      return null;
    }
    const canAdd =
      enabled &&
      accounts.every((account) => {
        return (
          "hideAccountIdentity" in account &&
          account.hideAccountIdentity === true
        );
      });
    return { provider, revision, accounts, canAdd, feature };
  }

  function subscription(
    type: PersonalSubscriptionProviderType,
  ): PersonalAccountGroup<T> {
    const accounts = subscriptions.filter((account) => {
      return account.type === type;
    });
    const canAdd = accounts.every((account) => {
      return (
        "hideAccountIdentity" in account && account.hideAccountIdentity === true
      );
    });
    return { provider: type, revision, accounts, canAdd };
  }

  return {
    "codex-oauth-token": subscription("codex-oauth-token"),
    "claude-code-oauth-token": subscription("claude-code-oauth-token"),
    antigravity: subscription("antigravity"),
    grok: group("grok", grokAccounts, FeatureSwitchKey.GrokSubscription),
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
