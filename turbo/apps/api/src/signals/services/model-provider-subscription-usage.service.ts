import { command } from "ccstate";
import type {
  ModelProviderListResponse,
  ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { and, eq } from "drizzle-orm";

import {
  invalidateCodexResetCreditExpiry,
  prepareCodexResetCreditExpiryRead,
} from "./codex-reset-credit-expiry.service";
import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { notFound } from "../../lib/error";
import { tapError } from "../utils";
import { resolveCurrentPersonalSubscriptionBundleForApi$ } from "./agent-webhook-firewall-auth.service";
import { refreshAntigravityAccessToken$ } from "./antigravity-run-credential.service";
import { fetchAntigravitySubscriptionMetadata } from "./antigravity-usage.service";
import { fetchClaudeCodeSubscriptionMetadata } from "./claude-code-usage.service";
import {
  consumeCodexRateLimitResetCredit,
  fetchCodexUsageMetadata,
  isCodexUsageRequestError,
  type CodexRateLimitResetCreditOutcome,
} from "./codex-usage.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  personalSubscriptionAccountAccessCondition,
  personalSubscriptionAccountsCiphertextsByIdFromRows,
  personalSubscriptionAccountsCiphertextsReadPlan,
  type PersonalSubscriptionAccountCiphertexts,
} from "./model-provider-account.service";
import { personalSubscriptionAccountIdentity } from "./execution-model-source.service";

const L = logger("model-provider-subscription-usage.service");

const CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME = "CLAUDE_CODE_OAUTH_TOKEN";

interface SubscriptionMetadata {
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: Date | null;
  readonly subscriptionUsage?: SubscriptionUsageMetadata | null;
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: Date | null;
}

type SerializedSubscriptionUsage = NonNullable<
  ModelProviderResponse["subscriptionUsage"]
>;

function serializeUsageWindow(
  window: SubscriptionUsageWindowMetadata | null,
): SerializedSubscriptionUsage["fiveHour"] {
  if (!window) {
    return null;
  }
  return {
    usedPercent: window.usedPercent,
    remainingPercent: window.remainingPercent,
    resetAt: window.resetAt?.toISOString() ?? null,
    windowSeconds: window.windowSeconds,
  };
}

function serializeSubscriptionUsage(
  usage: SubscriptionUsageMetadata | null | undefined,
): SerializedSubscriptionUsage | null {
  if (!usage) {
    return null;
  }

  const fiveHour = serializeUsageWindow(usage.fiveHour);
  const weekly = serializeUsageWindow(usage.weekly);
  if (!fiveHour && !weekly) {
    return null;
  }

  return {
    fiveHour,
    weekly,
  };
}

function withSubscriptionMetadata(
  provider: ModelProviderResponse,
  metadata: SubscriptionMetadata | null | undefined,
): ModelProviderResponse {
  if (!metadata) {
    return provider;
  }

  return {
    ...provider,
    accountEmail: metadata.accountEmail ?? provider.accountEmail,
    workspaceName: metadata.workspaceName ?? provider.workspaceName,
    planType: metadata.planType ?? provider.planType,
    subscriptionResetPeriod:
      metadata.subscriptionResetPeriod ?? provider.subscriptionResetPeriod,
    subscriptionNextResetAt:
      metadata.subscriptionNextResetAt?.toISOString() ??
      provider.subscriptionNextResetAt,
    subscriptionUsage: serializeSubscriptionUsage(metadata.subscriptionUsage),
    subscriptionResetCredits:
      metadata.subscriptionResetCredits ?? provider.subscriptionResetCredits,
    // No column backs this field, so there is no stored value to fall back to:
    // an absent expiry is reported as such rather than deferred to the row.
    subscriptionResetCreditsNextExpiresAt:
      metadata.subscriptionResetCreditsNextExpiresAt?.toISOString() ?? null,
  };
}

interface RefreshProviderArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly provider: ModelProviderResponse;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly expectedAccountIdentity?: string;
  readonly prefetchedCiphertexts?: PersonalSubscriptionAccountCiphertexts | null;
}

function accountNeedsCiphertextPrefetch(
  provider: ModelProviderResponse,
): boolean {
  if (!provider.modelProviderId) {
    return false;
  }
  if (provider.type === "codex-oauth-token") {
    return true;
  }
  if (provider.needsReconnect) {
    return false;
  }
  return (
    provider.type === "claude-code-oauth-token" ||
    provider.type === "antigravity"
  );
}

const refreshCodexProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<ModelProviderResponse> => {
    const readResetCreditExpiry = prepareCodexResetCreditExpiryRead(
      { orgId: args.orgId, userId: args.userId },
      args.provider.modelProviderId ? args.provider.id : null,
    );
    const accountMetadata = {
      sourceType: "model-provider" as const,
      sourceUserId: args.userId,
      ...(args.provider.modelProviderId ? { sourceId: args.provider.id } : {}),
      metadataKey: args.provider.type,
    };
    const accessTokenResult = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.orgId,
        userId: args.userId,
        key: "CHATGPT_ACCESS_TOKEN",
        providerKey: args.provider.type,
        metadata: accountMetadata,
        featureSwitchContext: args.featureSwitchContext,
        prefetchedCiphertexts: args.prefetchedCiphertexts,
      },
      signal,
    );
    signal.throwIfAborted();
    if (accessTokenResult.status === "unavailable") {
      return accessTokenResult.reconnectState
        ? {
            ...args.provider,
            needsReconnect: accessTokenResult.reconnectState.needsReconnect,
            lastRefreshErrorCode:
              accessTokenResult.reconnectState.lastRefreshErrorCode,
          }
        : args.provider;
    }

    const accountId = accessTokenResult.values.get("CHATGPT_ACCOUNT_ID");
    const idToken = accessTokenResult.values.get("CHATGPT_ID_TOKEN");
    const accessToken = accessTokenResult.values.get("CHATGPT_ACCESS_TOKEN");
    if (!accountId || !accessToken) {
      return args.provider;
    }
    if (
      args.expectedAccountIdentity &&
      personalSubscriptionAccountIdentity({
        type: args.provider.type,
        externalAccountId: accountId,
        accountEmail: null,
        workspaceName: null,
      }) !== args.expectedAccountIdentity
    ) {
      return args.provider;
    }

    const metadata = await fetchCodexUsageMetadata(
      {
        accessToken,
        accountId,
        idToken,
        readResetCreditExpiry,
      },
      signal,
    );

    return {
      ...withSubscriptionMetadata(args.provider, metadata),
      subscriptionCredits: metadata.subscriptionCredits,
    };
  },
);

/** An exact-account refresh only reads usage for the account it named. */
const accountMatchesExpectedIdentity$ = command(
  async (
    { get },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (!args.expectedAccountIdentity) {
      return true;
    }
    const [account] = await get(db$)
      .select()
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.id, args.provider.id),
          personalSubscriptionAccountAccessCondition(),
          eq(modelProviderAccounts.orgId, args.orgId),
          eq(modelProviderAccounts.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return (
      !!account &&
      personalSubscriptionAccountIdentity(account) ===
        args.expectedAccountIdentity
    );
  },
);

const refreshClaudeCodeProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<ModelProviderResponse> => {
    const bundle = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.orgId,
        userId: args.userId,
        key: CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME,
        providerKey: args.provider.type,
        metadata: {
          sourceType: "model-provider",
          sourceUserId: args.userId,
          metadataKey: args.provider.type,
          ...(args.provider.modelProviderId
            ? { sourceId: args.provider.id }
            : {}),
        },
        featureSwitchContext: args.featureSwitchContext,
        prefetchedCiphertexts: args.prefetchedCiphertexts,
      },
      signal,
    );
    const accessToken =
      bundle.status === "available"
        ? bundle.values.get(CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME)
        : undefined;
    if (!accessToken) {
      return args.provider;
    }
    if (!(await set(accountMatchesExpectedIdentity$, args, signal))) {
      return args.provider;
    }

    const metadata = await fetchClaudeCodeSubscriptionMetadata(
      {
        accessToken,
      },
      signal,
    );

    return withSubscriptionMetadata(args.provider, metadata);
  },
);

const refreshAntigravityProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<ModelProviderResponse> => {
    // Only a concrete personal account owns the stored Google AI grant.
    if (!args.provider.modelProviderId) {
      return args.provider;
    }
    if (!(await set(accountMatchesExpectedIdentity$, args, signal))) {
      return args.provider;
    }
    const grant = await set(
      refreshAntigravityAccessToken$,
      {
        orgId: args.orgId,
        userId: args.userId,
        accountId: args.provider.id,
        featureSwitchContext: args.featureSwitchContext,
        prefetchedCiphertexts: args.prefetchedCiphertexts,
      },
      signal,
    );
    signal.throwIfAborted();
    const metadata = await fetchAntigravitySubscriptionMetadata(
      { accessToken: grant.accessToken },
      signal,
    );
    return withSubscriptionMetadata(args.provider, metadata);
  },
);

const refreshProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<ModelProviderResponse> => {
    if (args.provider.type === "codex-oauth-token") {
      return await set(refreshCodexProvider$, args, signal);
    }
    if (args.provider.needsReconnect) {
      return args.provider;
    }
    if (args.provider.type === "claude-code-oauth-token") {
      return await set(refreshClaudeCodeProvider$, args, signal);
    }
    if (args.provider.type === "antigravity") {
      return await set(refreshAntigravityProvider$, args, signal);
    }
    return args.provider;
  },
);

export const refreshPersonalModelProviderSubscriptionUsage$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly result: ModelProviderListResponse;
      readonly expectedAccountIdentity?: string;
    },
    signal: AbortSignal,
  ): Promise<ModelProviderListResponse> => {
    if (args.result.modelProviders.length === 0) {
      return args.result;
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();

    const prefetchAccountIds = args.result.modelProviders
      .filter(accountNeedsCiphertextPrefetch)
      .map((provider) => {
        return provider.id;
      });
    const prefetchedCiphertextsById =
      prefetchAccountIds.length > 0
        ? await (async () => {
            const plan = personalSubscriptionAccountsCiphertextsReadPlan({
              orgId: args.orgId,
              userId: args.userId,
              accountIds: prefetchAccountIds,
            });
            const rows = await get(db$)
              .select(plan.columns)
              .from(plan.from)
              .leftJoin(plan.join.table, plan.join.on)
              .where(plan.where);
            signal.throwIfAborted();
            return personalSubscriptionAccountsCiphertextsByIdFromRows(rows);
          })()
        : null;

    const usageRequests = [];
    for (const provider of args.result.modelProviders) {
      const prefetchedCiphertexts =
        prefetchedCiphertextsById && accountNeedsCiphertextPrefetch(provider)
          ? (prefetchedCiphertextsById.get(provider.id) ?? null)
          : undefined;
      usageRequests.push(
        (async () => {
          return (
            (await tapError(
              set(
                refreshProvider$,
                {
                  orgId: args.orgId,
                  userId: args.userId,
                  provider,
                  featureSwitchContext,
                  expectedAccountIdentity: args.expectedAccountIdentity,
                  prefetchedCiphertexts,
                },
                signal,
              ),
              (error) => {
                signal.throwIfAborted();
                const providerFields = {
                  ...(provider.modelProviderId
                    ? { modelProviderAccountId: provider.id }
                    : {}),
                  orgId: args.orgId,
                  providerType: provider.type,
                  userId: args.userId,
                };
                // A 503 from the ChatGPT usage GET is an upstream outage this
                // service already handles: the list response still carries the
                // stored provider row, only without live usage. Record it so the
                // degradation stays traceable, but not at a severity that reads
                // as a fault here. Every other failure — including an
                // authentication rejection, an unrecognized response, and any
                // other provider's failure — keeps its existing severity.
                if (isCodexUsageRequestError(error) && error.status === 503) {
                  L.info("codex usage unavailable upstream", {
                    status: error.status,
                    ...providerFields,
                  });
                } else {
                  L.warn(
                    "failed to refresh personal model provider subscription usage",
                    { error, ...providerFields },
                  );
                }
              },
            )) ?? provider
          );
        })(),
      );
    }
    const refreshed = await Promise.all(usageRequests);
    signal.throwIfAborted();

    return {
      modelProviders: refreshed,
    };
  },
);

type NotFoundResponse = ReturnType<typeof notFound>;

export const consumePersonalCodexRateLimitResetCredit$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly idempotencyKey: string;
      readonly modelProviderAccountId?: string;
      readonly expectedAccountIdentity?: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly outcome: CodexRateLimitResetCreditOutcome;
      }
    | NotFoundResponse
  > => {
    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();

    const accessTokenResult = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.orgId,
        userId: args.userId,
        key: "CHATGPT_ACCESS_TOKEN",
        providerKey: "codex-oauth-token",
        metadata: {
          sourceType: "model-provider",
          sourceUserId: args.userId,
          ...(args.modelProviderAccountId
            ? { sourceId: args.modelProviderAccountId }
            : {}),
          metadataKey: "codex-oauth-token",
        },
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (accessTokenResult.status === "unavailable") {
      if (!accessTokenResult.reconnectState) {
        return notFound("Resource not found");
      }
      throw new Error(
        "Codex access token unavailable for reset-credit request",
      );
    }

    const accountId = accessTokenResult.values.get("CHATGPT_ACCOUNT_ID");
    const accessToken = accessTokenResult.values.get("CHATGPT_ACCESS_TOKEN");
    if (!accountId || !accessToken) {
      return notFound("Resource not found");
    }
    if (
      args.expectedAccountIdentity &&
      personalSubscriptionAccountIdentity({
        type: "codex-oauth-token",
        externalAccountId: accountId,
        accountEmail: null,
        workspaceName: null,
      }) !== args.expectedAccountIdentity
    ) {
      return notFound("Resource not found");
    }

    const invalidateExpiry = () => {
      invalidateCodexResetCreditExpiry(
        { orgId: args.orgId, userId: args.userId },
        { binding: args.modelProviderAccountId ?? null },
      );
    };
    invalidateExpiry();
    const result = await consumeCodexRateLimitResetCredit(
      {
        accessToken,
        accountId,
        idempotencyKey: args.idempotencyKey,
      },
      signal,
    ).finally(invalidateExpiry);
    signal.throwIfAborted();
    await publishPersonalModelProvidersChangedSafely(args.userId);
    signal.throwIfAborted();
    return result;
  },
);
