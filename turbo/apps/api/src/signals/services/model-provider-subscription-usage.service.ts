import { HttpStatusError } from "@okouai/connectors/accept";
import { command } from "ccstate";
import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  type ModelProviderListResponse,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { and, eq, isNull } from "drizzle-orm";
import { number, object, string } from "zod";

import {
  invalidateCodexResetCreditExpiry,
  prepareCodexResetCreditExpiryRead,
} from "./codex-reset-credit-expiry.service";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { notFound } from "../../lib/error";
import { settle, startUntrackedBestEffortCleanup, tapError } from "../utils";
import { resolveCurrentPersonalSubscriptionBundleForApi$ } from "./agent-webhook-firewall-auth.service";
import {
  AntigravityAccountUnavailable,
  refreshAntigravityAccessToken$,
} from "./antigravity-run-credential.service";
import {
  fetchAntigravitySubscriptionMetadata,
  type AntigravitySubscriptionMetadata,
} from "./antigravity-usage.service";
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
  personalSubscriptionAccountsCiphertextsByIdFromRows,
  personalSubscriptionAccountsCiphertextsReadPlan,
  type PersonalSubscriptionAccountCiphertexts,
  type StoredSubscriptionUsageCache,
} from "./model-provider-account.service";

const L = logger("model-provider-subscription-usage.service");

const CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME = "CLAUDE_CODE_OAUTH_TOKEN";

const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;
const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;

const storedSubscriptionUsageCacheSchema = object({
  accountEmail: string().nullable().optional(),
  workspaceName: string().nullable().optional(),
  planType: string().nullable().optional(),
  subscriptionResetPeriod: string().nullable().optional(),
  subscriptionNextResetAt: string().nullable().optional(),
  subscriptionUsage: modelProviderSubscriptionUsageSchema.nullable().optional(),
  subscriptionCredits: modelProviderSubscriptionCreditsSchema
    .nullable()
    .optional(),
  subscriptionResetCredits: number().int().nonnegative().nullable().optional(),
  subscriptionResetCreditsNextExpiresAt: string().nullable().optional(),
});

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

export function buildUsageCacheSnapshot(
  metadata: SubscriptionMetadata,
  subscriptionCredits?: ModelProviderResponse["subscriptionCredits"],
): ModelProviderSubscriptionUsageCache {
  return {
    accountEmail: metadata.accountEmail ?? null,
    workspaceName: metadata.workspaceName ?? null,
    planType: metadata.planType ?? null,
    subscriptionResetPeriod: metadata.subscriptionResetPeriod ?? null,
    subscriptionNextResetAt:
      metadata.subscriptionNextResetAt?.toISOString() ?? null,
    subscriptionUsage: serializeSubscriptionUsage(metadata.subscriptionUsage),
    ...(subscriptionCredits !== undefined ? { subscriptionCredits } : {}),
    subscriptionResetCredits: metadata.subscriptionResetCredits ?? null,
    subscriptionResetCreditsNextExpiresAt:
      metadata.subscriptionResetCreditsNextExpiresAt?.toISOString() ?? null,
  };
}

function applyCachedSubscriptionUsage(
  provider: ModelProviderResponse,
  cached: StoredSubscriptionUsageCache,
  nowMs: number,
): ModelProviderResponse | null {
  if (nowMs - cached.cachedAt.getTime() >= SUBSCRIPTION_USAGE_CACHE_TTL_MS) {
    return null;
  }
  const parsed = storedSubscriptionUsageCacheSchema.safeParse(cached.snapshot);
  if (!parsed.success) {
    return null;
  }
  const data = parsed.data;
  const rawExpiresAt = data.subscriptionResetCreditsNextExpiresAt ?? null;
  const expiresAtMs = rawExpiresAt ? Date.parse(rawExpiresAt) : Number.NaN;
  const subscriptionResetCreditsNextExpiresAt =
    rawExpiresAt && Number.isFinite(expiresAtMs) && expiresAtMs > nowMs
      ? rawExpiresAt
      : null;

  return {
    ...provider,
    accountEmail: data.accountEmail ?? provider.accountEmail,
    workspaceName: data.workspaceName ?? provider.workspaceName,
    planType: data.planType ?? provider.planType,
    subscriptionResetPeriod:
      data.subscriptionResetPeriod ?? provider.subscriptionResetPeriod,
    subscriptionNextResetAt:
      data.subscriptionNextResetAt ?? provider.subscriptionNextResetAt,
    subscriptionUsage: data.subscriptionUsage ?? null,
    subscriptionUsageCachedAt: cached.cachedAt.toISOString(),
    ...(data.subscriptionCredits !== undefined
      ? { subscriptionCredits: data.subscriptionCredits }
      : {}),
    subscriptionResetCredits:
      data.subscriptionResetCredits ?? provider.subscriptionResetCredits,
    subscriptionResetCreditsNextExpiresAt,
  };
}

interface PersistedSubscriptionMetadata {
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: Date | null;
}

function boundedText(
  value: string | null | undefined,
  maxLength: number,
): string | null {
  const trimmed = value?.trim();
  return trimmed && trimmed.length <= maxLength ? trimmed : null;
}

function validDate(value: Date | null | undefined): Date | null {
  return value && Number.isFinite(value.getTime()) ? value : null;
}

function persistedSubscriptionMetadata(
  metadata: SubscriptionMetadata | null | undefined,
): PersistedSubscriptionMetadata | null {
  if (!metadata) {
    return null;
  }
  return {
    planType: metadata.planType ?? null,
    subscriptionResetPeriod: metadata.subscriptionResetPeriod ?? null,
    subscriptionNextResetAt: metadata.subscriptionNextResetAt ?? null,
  };
}

interface RefreshedProviderResult {
  readonly provider: ModelProviderResponse;
  readonly cacheSnapshot: ModelProviderSubscriptionUsageCache | null;
  readonly persistedMetadata?: PersistedSubscriptionMetadata | null;
}

interface RefreshProviderArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly provider: ModelProviderResponse;
  readonly featureSwitchContext: FeatureSwitchContext;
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

function unavailableCodexProviderResult(
  provider: ModelProviderResponse,
  reconnectState: {
    readonly needsReconnect: boolean;
    readonly lastRefreshErrorCode: string | null;
  } | null,
): RefreshedProviderResult {
  return {
    provider: reconnectState
      ? {
          ...provider,
          needsReconnect: reconnectState.needsReconnect,
          lastRefreshErrorCode: reconnectState.lastRefreshErrorCode,
        }
      : provider,
    cacheSnapshot: null,
  };
}

function codexRefreshedProviderResult(
  provider: ModelProviderResponse,
  metadata: Awaited<ReturnType<typeof fetchCodexUsageMetadata>>,
): RefreshedProviderResult {
  return {
    provider: {
      ...withSubscriptionMetadata(provider, metadata),
      needsReconnect: false,
      lastRefreshErrorCode: null,
      subscriptionCredits: metadata.subscriptionCredits,
    },
    cacheSnapshot: buildUsageCacheSnapshot(
      metadata,
      metadata.subscriptionCredits,
    ),
    persistedMetadata: persistedSubscriptionMetadata(metadata),
  };
}

const refreshCodexProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<RefreshedProviderResult> => {
    const expiryBinding = args.provider.modelProviderId
      ? args.provider.id
      : null;
    const accountMetadata = {
      sourceType: "model-provider" as const,
      sourceUserId: args.userId,
      ...(args.provider.modelProviderId ? { sourceId: args.provider.id } : {}),
      metadataKey: args.provider.type,
    };
    const readResetCreditExpiry = prepareCodexResetCreditExpiryRead(
      { orgId: args.orgId, userId: args.userId },
      expiryBinding,
    );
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
      return unavailableCodexProviderResult(
        args.provider,
        accessTokenResult.reconnectState,
      );
    }

    const accountId = accessTokenResult.values.get("CHATGPT_ACCOUNT_ID");
    const idToken = accessTokenResult.values.get("CHATGPT_ID_TOKEN");
    const accessToken = accessTokenResult.values.get("CHATGPT_ACCESS_TOKEN");
    if (!accountId || !accessToken) {
      return { provider: args.provider, cacheSnapshot: null };
    }

    const firstMetadata = await settle(
      fetchCodexUsageMetadata(
        {
          accessToken,
          accountId,
          idToken,
          readResetCreditExpiry,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (firstMetadata.ok) {
      return codexRefreshedProviderResult(args.provider, firstMetadata.value);
    }
    if (
      accessTokenResult.refreshed ||
      !isCodexUsageRequestError(firstMetadata.error) ||
      firstMetadata.error.status !== 401
    ) {
      throw firstMetadata.error;
    }

    // Cached access token was rejected upstream: force one refresh against the
    // current stored grant (reusing a concurrently refreshed stored token if
    // already rotated) so an early revocation recovers or surfaces
    // needsReconnect immediately instead of waiting out tokenExpiresAt.
    const retriedResetCreditExpiry = prepareCodexResetCreditExpiryRead(
      { orgId: args.orgId, userId: args.userId },
      expiryBinding,
    );
    const retriedAccessTokenResult = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.orgId,
        userId: args.userId,
        key: "CHATGPT_ACCESS_TOKEN",
        providerKey: args.provider.type,
        metadata: accountMetadata,
        featureSwitchContext: args.featureSwitchContext,
        forceRefresh: true,
        rejectedAccessToken: accessToken,
      },
      signal,
    );
    signal.throwIfAborted();
    if (retriedAccessTokenResult.status === "unavailable") {
      return unavailableCodexProviderResult(
        args.provider,
        retriedAccessTokenResult.reconnectState,
      );
    }

    const retriedAccountId =
      retriedAccessTokenResult.values.get("CHATGPT_ACCOUNT_ID");
    const retriedIdToken =
      retriedAccessTokenResult.values.get("CHATGPT_ID_TOKEN");
    const retriedAccessToken = retriedAccessTokenResult.values.get(
      "CHATGPT_ACCESS_TOKEN",
    );
    if (!retriedAccountId || !retriedAccessToken) {
      return { provider: args.provider, cacheSnapshot: null };
    }

    const retriedMetadata = await fetchCodexUsageMetadata(
      {
        accessToken: retriedAccessToken,
        accountId: retriedAccountId,
        idToken: retriedIdToken,
        readResetCreditExpiry: retriedResetCreditExpiry,
      },
      signal,
    );
    signal.throwIfAborted();
    return codexRefreshedProviderResult(args.provider, retriedMetadata);
  },
);

const refreshClaudeCodeProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<RefreshedProviderResult> => {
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
      return { provider: args.provider, cacheSnapshot: null };
    }

    const metadata = await fetchClaudeCodeSubscriptionMetadata(
      {
        accessToken,
      },
      signal,
    );

    return {
      provider: withSubscriptionMetadata(args.provider, metadata),
      cacheSnapshot:
        metadata && metadata.usageResolved
          ? buildUsageCacheSnapshot(metadata)
          : null,
      persistedMetadata: persistedSubscriptionMetadata(metadata),
    };
  },
);

function unavailableAntigravityProviderResult(
  provider: ModelProviderResponse,
  error: unknown,
): RefreshedProviderResult | null {
  if (!(error instanceof AntigravityAccountUnavailable)) {
    return null;
  }
  if (error.reason === "reconnect_required") {
    return {
      provider: {
        ...provider,
        needsReconnect: true,
        lastRefreshErrorCode: error.lastRefreshErrorCode ?? null,
      },
      cacheSnapshot: null,
    };
  }
  return { provider, cacheSnapshot: null };
}

export async function readAntigravitySubscriptionMetadata(
  accessToken: string,
  signal: AbortSignal,
): Promise<
  | {
      readonly ok: true;
      readonly value: AntigravitySubscriptionMetadata | undefined;
    }
  | { readonly ok: false; readonly error: unknown }
> {
  const result = await settle(
    fetchAntigravitySubscriptionMetadata({ accessToken }, signal),
    signal,
  );
  signal.throwIfAborted();
  if (!result.ok && result.error instanceof HttpStatusError) {
    startUntrackedBestEffortCleanup(
      result.error.response.body?.cancel() ?? Promise.resolve(),
    );
  }
  return result;
}

function antigravityRefreshedProviderResult(
  provider: ModelProviderResponse,
  metadata: Awaited<ReturnType<typeof fetchAntigravitySubscriptionMetadata>>,
): RefreshedProviderResult {
  return {
    provider: withSubscriptionMetadata(provider, metadata),
    cacheSnapshot: metadata ? buildUsageCacheSnapshot(metadata) : null,
    persistedMetadata: persistedSubscriptionMetadata(metadata),
  };
}

const refreshAntigravityProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<RefreshedProviderResult> => {
    // Only a concrete personal account owns the stored Google AI grant.
    if (!args.provider.modelProviderId) {
      return { provider: args.provider, cacheSnapshot: null };
    }
    const grant = await settle(
      set(
        refreshAntigravityAccessToken$,
        {
          orgId: args.orgId,
          userId: args.userId,
          accountId: args.provider.id,
          featureSwitchContext: args.featureSwitchContext,
          prefetchedCiphertexts: args.prefetchedCiphertexts,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!grant.ok) {
      const unavailable = unavailableAntigravityProviderResult(
        args.provider,
        grant.error,
      );
      if (unavailable) {
        return unavailable;
      }
      throw grant.error;
    }
    const firstMetadata = await readAntigravitySubscriptionMetadata(
      grant.value.accessToken,
      signal,
    );
    if (firstMetadata.ok) {
      return antigravityRefreshedProviderResult(
        args.provider,
        firstMetadata.value,
      );
    }
    if (
      grant.value.refreshed ||
      !(firstMetadata.error instanceof HttpStatusError) ||
      firstMetadata.error.status !== 401
    ) {
      throw firstMetadata.error;
    }
    // Cached access token was rejected upstream: force one refresh against the
    // current stored grant so an early revocation either recovers or surfaces
    // needsReconnect immediately instead of waiting out the cached token TTL.
    const retriedGrant = await settle(
      set(
        refreshAntigravityAccessToken$,
        {
          orgId: args.orgId,
          userId: args.userId,
          accountId: args.provider.id,
          forceRefresh: true,
          featureSwitchContext: args.featureSwitchContext,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!retriedGrant.ok) {
      const unavailable = unavailableAntigravityProviderResult(
        args.provider,
        retriedGrant.error,
      );
      if (unavailable) {
        return unavailable;
      }
      throw retriedGrant.error;
    }
    const retriedMetadata = await readAntigravitySubscriptionMetadata(
      retriedGrant.value.accessToken,
      signal,
    );
    if (!retriedMetadata.ok) {
      throw retriedMetadata.error;
    }
    return antigravityRefreshedProviderResult(
      args.provider,
      retriedMetadata.value,
    );
  },
);

const refreshProvider$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<RefreshedProviderResult> => {
    if (args.provider.type === "codex-oauth-token") {
      return await set(refreshCodexProvider$, args, signal);
    }
    if (args.provider.needsReconnect) {
      return { provider: args.provider, cacheSnapshot: null };
    }
    if (args.provider.type === "claude-code-oauth-token") {
      return await set(refreshClaudeCodeProvider$, args, signal);
    }
    if (args.provider.type === "antigravity") {
      return await set(refreshAntigravityProvider$, args, signal);
    }
    return { provider: args.provider, cacheSnapshot: null };
  },
);

function partitionCachedSubscriptionUsage(args: {
  readonly modelProviders: readonly ModelProviderResponse[];
  readonly usageCacheByAccountId?: ReadonlyMap<
    string,
    StoredSubscriptionUsageCache
  >;
  readonly forceRefresh?: boolean;
  readonly nowMs: number;
}): {
  readonly cachedProvidersById: ReadonlyMap<string, ModelProviderResponse>;
  readonly providersToRefresh: readonly ModelProviderResponse[];
} {
  const cachedProvidersById = new Map<string, ModelProviderResponse>();
  const providersToRefresh: ModelProviderResponse[] = [];
  for (const provider of args.modelProviders) {
    const cached =
      !args.forceRefresh && !provider.needsReconnect
        ? args.usageCacheByAccountId?.get(provider.id)
        : undefined;
    const hydrated = cached
      ? applyCachedSubscriptionUsage(provider, cached, args.nowMs)
      : null;
    if (hydrated) {
      cachedProvidersById.set(provider.id, hydrated);
    } else {
      providersToRefresh.push(provider);
    }
  }
  return { cachedProvidersById, providersToRefresh };
}

const persistRefreshedSubscriptionUsage$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly refreshedEntries: readonly RefreshedProviderResult[];
    },
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, ModelProviderResponse>> => {
    const refreshedProvidersById = new Map<string, ModelProviderResponse>();
    const cachedAt = nowDate();
    const cachedAtIso = cachedAt.toISOString();
    for (const entry of args.refreshedEntries) {
      if (entry.cacheSnapshot !== null && entry.provider.modelProviderId) {
        const planType = boundedText(
          entry.persistedMetadata?.planType,
          PLAN_TYPE_MAX_LENGTH,
        );
        const subscriptionResetPeriod = boundedText(
          entry.persistedMetadata?.subscriptionResetPeriod,
          SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH,
        );
        const subscriptionNextResetAt = validDate(
          entry.persistedMetadata?.subscriptionNextResetAt,
        );
        await set(writeDb$)
          .update(modelProviderAccounts)
          .set({
            subscriptionUsageCache: entry.cacheSnapshot,
            subscriptionUsageCachedAt: cachedAt,
            ...(planType !== null ? { planType } : {}),
            ...(subscriptionResetPeriod !== null
              ? { subscriptionResetPeriod }
              : {}),
            ...(subscriptionNextResetAt !== null
              ? { subscriptionNextResetAt }
              : {}),
          })
          .where(
            and(
              eq(modelProviderAccounts.id, entry.provider.id),
              eq(modelProviderAccounts.orgId, args.orgId),
              eq(modelProviderAccounts.userId, args.userId),
              isNull(modelProviderAccounts.disconnectedAt),
            ),
          );
        signal.throwIfAborted();
        refreshedProvidersById.set(entry.provider.id, {
          ...entry.provider,
          subscriptionUsageCachedAt: cachedAtIso,
        });
      } else {
        refreshedProvidersById.set(entry.provider.id, {
          ...entry.provider,
          subscriptionUsageCachedAt: null,
        });
      }
    }
    return refreshedProvidersById;
  },
);

function logRefreshProviderError(args: {
  readonly error: unknown;
  readonly orgId: string;
  readonly userId: string;
  readonly provider: ModelProviderResponse;
}): void {
  const providerFields = {
    ...(args.provider.modelProviderId
      ? { modelProviderAccountId: args.provider.id }
      : {}),
    orgId: args.orgId,
    providerType: args.provider.type,
    userId: args.userId,
  };
  // A 503 from the ChatGPT usage GET is an upstream outage this service already
  // handles: the list response still carries the stored provider row, only
  // without live usage. Record it so the degradation stays traceable, but not
  // at a severity that reads as a fault here. Every other failure — including
  // an authentication rejection, an unrecognized response, and any other
  // provider's failure — keeps its existing severity.
  if (isCodexUsageRequestError(args.error) && args.error.status === 503) {
    L.info("codex usage unavailable upstream", {
      status: args.error.status,
      ...providerFields,
    });
  } else {
    L.warn("failed to refresh personal model provider subscription usage", {
      error: args.error,
      ...providerFields,
    });
  }
}

export const refreshPersonalModelProviderSubscriptionUsage$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly result: ModelProviderListResponse;
      readonly usageCacheByAccountId?: ReadonlyMap<
        string,
        StoredSubscriptionUsageCache
      >;
      readonly forceRefresh?: boolean;
    },
    signal: AbortSignal,
  ): Promise<ModelProviderListResponse> => {
    if (args.result.modelProviders.length === 0) {
      return args.result;
    }

    const { cachedProvidersById, providersToRefresh } =
      partitionCachedSubscriptionUsage({
        modelProviders: args.result.modelProviders,
        usageCacheByAccountId: args.usageCacheByAccountId,
        forceRefresh: args.forceRefresh,
        nowMs: now(),
      });

    if (providersToRefresh.length === 0) {
      return {
        modelProviders: args.result.modelProviders.map((provider) => {
          return cachedProvidersById.get(provider.id) ?? provider;
        }),
      };
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();

    const prefetchAccountIds = providersToRefresh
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

    const usageRequests: Promise<RefreshedProviderResult>[] = [];
    for (const provider of providersToRefresh) {
      const prefetchedCiphertexts =
        prefetchedCiphertextsById && accountNeedsCiphertextPrefetch(provider)
          ? (prefetchedCiphertextsById.get(provider.id) ?? null)
          : undefined;
      usageRequests.push(
        (async (): Promise<RefreshedProviderResult> => {
          return (
            (await tapError(
              set(
                refreshProvider$,
                {
                  orgId: args.orgId,
                  userId: args.userId,
                  provider,
                  featureSwitchContext,
                  prefetchedCiphertexts,
                },
                signal,
              ),
              (error) => {
                signal.throwIfAborted();
                logRefreshProviderError({
                  error,
                  orgId: args.orgId,
                  userId: args.userId,
                  provider,
                });
              },
            )) ?? { provider, cacheSnapshot: null }
          );
        })(),
      );
    }
    const refreshedEntries = await Promise.all(usageRequests);
    signal.throwIfAborted();

    const refreshedProvidersById = await set(
      persistRefreshedSubscriptionUsage$,
      {
        orgId: args.orgId,
        userId: args.userId,
        refreshedEntries,
      },
      signal,
    );

    return {
      modelProviders: args.result.modelProviders.map((provider) => {
        return (
          cachedProvidersById.get(provider.id) ??
          refreshedProvidersById.get(provider.id) ??
          provider
        );
      }),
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

    const invalidateExpiry = () => {
      invalidateCodexResetCreditExpiry(
        { orgId: args.orgId, userId: args.userId },
        { binding: args.modelProviderAccountId ?? null },
      );
    };
    const clearUsageCache = async () => {
      await set(writeDb$)
        .update(modelProviderAccounts)
        .set({
          subscriptionUsageCache: null,
          subscriptionUsageCachedAt: null,
        })
        .where(
          and(
            eq(modelProviderAccounts.orgId, args.orgId),
            eq(modelProviderAccounts.userId, args.userId),
            eq(modelProviderAccounts.type, "codex-oauth-token"),
            isNull(modelProviderAccounts.disconnectedAt),
            ...(args.modelProviderAccountId
              ? [eq(modelProviderAccounts.id, args.modelProviderAccountId)]
              : [eq(modelProviderAccounts.isActive, true)]),
          ),
        );
    };
    invalidateExpiry();
    await clearUsageCache();
    signal.throwIfAborted();
    const result = await consumeCodexRateLimitResetCredit(
      {
        accessToken,
        accountId,
        idempotencyKey: args.idempotencyKey,
      },
      signal,
    ).finally(invalidateExpiry);
    signal.throwIfAborted();
    await clearUsageCache();
    signal.throwIfAborted();
    await publishPersonalModelProvidersChangedSafely(args.userId);
    signal.throwIfAborted();
    return result;
  },
);
