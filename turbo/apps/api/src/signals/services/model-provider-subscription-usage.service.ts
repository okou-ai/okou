import { HttpStatusError } from "@okouai/connectors/accept";
import { command } from "ccstate";
import {
  modelProviderSubscriptionCreditsSchema,
  modelProviderSubscriptionUsageSchema,
  type ModelProviderListResponse,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  ModelProviderSubscriptionUsageCache,
  ModelProviderSubscriptionModelAccess,
} from "@okouai/db/jsonb-contracts/model-provider-account";
import {
  subscriptionModelAccessSchema,
  subscriptionModelAccessOnlyCache,
} from "./subscription-model-access.service";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";
import { and, eq, exists, isNull, lt, or, sql } from "drizzle-orm";
import { number, object, string } from "zod";

import {
  invalidateCodexResetCreditExpiry,
  prepareCodexResetCreditExpiryRead,
} from "./codex-reset-credit-expiry.service";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { notFound } from "../../lib/error";
import { settle, tapError } from "../utils";
import { resolveCurrentPersonalSubscriptionBundleForApi$ } from "./agent-webhook-firewall-auth.service";
import {
  AntigravityAccountUnavailable,
  refreshAntigravityAccessToken$,
} from "./antigravity-run-credential.service";
import {
  antigravityQuotaRetryAfterMs,
  AntigravityCloudCodeForbiddenError,
  fetchAntigravitySubscriptionMetadata,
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
  accountResponse,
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
  modelAccess: subscriptionModelAccessSchema.optional(),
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
  readonly modelAccess?: ModelProviderSubscriptionModelAccess;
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

  const nextResetAt = metadata.subscriptionNextResetAt?.toISOString() ?? null;
  return {
    ...provider,
    accountEmail: metadata.accountEmail ?? provider.accountEmail,
    workspaceName: metadata.workspaceName ?? provider.workspaceName,
    planType: metadata.planType ?? provider.planType,
    subscriptionResetPeriod: nextResetAt
      ? (metadata.subscriptionResetPeriod ?? null)
      : provider.subscriptionResetPeriod,
    subscriptionNextResetAt: nextResetAt ?? provider.subscriptionNextResetAt,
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
    ...(metadata.modelAccess !== undefined
      ? { modelAccess: metadata.modelAccess }
      : {}),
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
  if (
    cached.cachedAt === null ||
    nowMs - cached.cachedAt.getTime() >= SUBSCRIPTION_USAGE_CACHE_TTL_MS
  ) {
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

  const cachedNextResetAt = data.subscriptionNextResetAt ?? null;
  return {
    ...provider,
    accountEmail: data.accountEmail ?? provider.accountEmail,
    workspaceName: data.workspaceName ?? provider.workspaceName,
    planType: data.planType ?? provider.planType,
    subscriptionResetPeriod: cachedNextResetAt
      ? (data.subscriptionResetPeriod ?? null)
      : provider.subscriptionResetPeriod,
    subscriptionNextResetAt:
      cachedNextResetAt ?? provider.subscriptionNextResetAt,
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

function boundedText(
  value: string | null | undefined,
  maxLength: number,
): string | undefined {
  const trimmed = value?.trim();
  return trimmed && trimmed.length <= maxLength ? trimmed : undefined;
}

function persistedResetColumns(snapshot: ModelProviderSubscriptionUsageCache): {
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: Date;
} {
  if (!snapshot.subscriptionNextResetAt) {
    return {};
  }
  const nextResetAt = new Date(snapshot.subscriptionNextResetAt);
  if (Number.isNaN(nextResetAt.getTime())) {
    return {};
  }
  return {
    subscriptionResetPeriod:
      boundedText(
        snapshot.subscriptionResetPeriod,
        SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH,
      ) ?? null,
    subscriptionNextResetAt: nextResetAt,
  };
}

function nextSubscriptionUsageCachedAt(args: {
  readonly refreshStartedAtMs: number;
  readonly priorCachedAt: Date | undefined;
  readonly forceRefresh: boolean | undefined;
}): Date {
  if (
    args.forceRefresh &&
    args.priorCachedAt !== undefined &&
    args.refreshStartedAtMs <= args.priorCachedAt.getTime()
  ) {
    return new Date(args.priorCachedAt.getTime() + 1);
  }
  return new Date(args.refreshStartedAtMs);
}

function supersededProviderResponse(
  row: typeof modelProviderAccounts.$inferSelect,
  nowMs: number,
): ModelProviderResponse {
  const published = accountResponse({
    account: row,
    provider: { id: row.modelProviderId },
  });
  const cached =
    row.subscriptionUsageCachedAt && row.subscriptionUsageCache
      ? applyCachedSubscriptionUsage(
          published,
          {
            snapshot: row.subscriptionUsageCache,
            cachedAt: row.subscriptionUsageCachedAt,
          },
          nowMs,
        )
      : null;
  return cached ?? { ...published, subscriptionUsageCachedAt: null };
}

interface RefreshedProviderResult {
  readonly provider: ModelProviderResponse;
  readonly cacheSnapshot: ModelProviderSubscriptionUsageCache | null;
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

    const metadata = await fetchCodexUsageMetadata(
      {
        modelAvailabilityEnabled: isFeatureEnabled(
          FeatureSwitchKey.SubscriptionModelAvailability,
          args.featureSwitchContext,
        ),
        accessToken,
        accountId,
        idToken,
        readResetCreditExpiry,
      },
      signal,
    );
    signal.throwIfAborted();
    return codexRefreshedProviderResult(args.provider, metadata);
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
        modelAvailabilityEnabled: isFeatureEnabled(
          FeatureSwitchKey.SubscriptionModelAvailability,
          args.featureSwitchContext,
        ),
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

function antigravityRefreshedProviderResult(
  provider: ModelProviderResponse,
  metadata: Awaited<ReturnType<typeof fetchAntigravitySubscriptionMetadata>>,
): RefreshedProviderResult {
  return {
    provider: withSubscriptionMetadata(provider, metadata),
    cacheSnapshot: metadata ? buildUsageCacheSnapshot(metadata) : null,
  };
}

const readAntigravityQuota$ = command(
  async (
    { set },
    args: RefreshProviderArgs & {
      readonly grant: {
        readonly accessToken: string;
        readonly accountUpdatedAt: Date;
      };
      readonly refreshStartedAtMs: number;
    },
    signal: AbortSignal,
  ) => {
    const result = await settle(
      fetchAntigravitySubscriptionMetadata(
        {
          accessToken: args.grant.accessToken,
          modelAvailabilityEnabled: isFeatureEnabled(
            FeatureSwitchKey.SubscriptionModelAvailability,
            args.featureSwitchContext,
          ),
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (
      !result.ok &&
      result.error instanceof AntigravityCloudCodeForbiddenError
    ) {
      await tapError(
        set(
          recordAntigravityQuotaDenial$,
          {
            credentials: args.prefetchedCiphertexts,
            accountUpdatedAt: args.grant.accountUpdatedAt,
            refreshStartedAtMs: args.refreshStartedAtMs,
          },
          signal,
        ),
        () => {
          signal.throwIfAborted();
          L.warn("failed to cache Antigravity quota denial", {
            modelProviderAccountId: args.provider.id,
          });
        },
      );
    }
    return result;
  },
);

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
    const refreshStartedAtMs = now();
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
    const firstMetadata = await set(
      readAntigravityQuota$,
      { ...args, grant: grant.value, refreshStartedAtMs },
      signal,
    );
    signal.throwIfAborted();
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
    const retriedMetadata = await set(
      readAntigravityQuota$,
      { ...args, grant: retriedGrant.value, refreshStartedAtMs },
      signal,
    );
    signal.throwIfAborted();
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
    } else if (
      provider.type === "antigravity" &&
      typeof cached?.snapshot.antigravityQuotaRetryAfterMs === "number" &&
      cached.snapshot.antigravityQuotaRetryAfterMs > args.nowMs
    ) {
      cachedProvidersById.set(provider.id, {
        ...provider,
        subscriptionUsageCachedAt: null,
      });
    } else {
      providersToRefresh.push(provider);
    }
  }
  return { cachedProvidersById, providersToRefresh };
}

function priorUsageCachedAtByAccountId(
  usageCacheByAccountId:
    ReadonlyMap<string, StoredSubscriptionUsageCache> | undefined,
  prefetchedCiphertextsById: ReadonlyMap<
    string,
    PersonalSubscriptionAccountCiphertexts
  > | null,
): ReadonlyMap<string, Date> {
  const byAccountId = new Map<string, Date>();
  for (const [accountId, cached] of usageCacheByAccountId ?? []) {
    if (cached.cachedAt !== null) {
      byAccountId.set(accountId, cached.cachedAt);
    }
  }
  for (const [accountId, bundle] of prefetchedCiphertextsById ?? []) {
    if (
      !byAccountId.has(accountId) &&
      bundle.account.subscriptionUsageCachedAt !== null
    ) {
      byAccountId.set(accountId, bundle.account.subscriptionUsageCachedAt);
    }
  }
  return byAccountId;
}

const persistRefreshedSubscriptionUsage$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly refreshedEntries: readonly RefreshedProviderResult[];
      readonly refreshStartedAtMs: number;
      readonly priorCachedAtByAccountId: ReadonlyMap<string, Date>;
      readonly forceRefresh?: boolean;
    },
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, ModelProviderResponse>> => {
    const refreshedProvidersById = new Map<string, ModelProviderResponse>();
    for (const entry of args.refreshedEntries) {
      const snapshot = entry.cacheSnapshot;
      if (snapshot !== null && entry.provider.modelProviderId) {
        const cachedAt = nextSubscriptionUsageCachedAt({
          refreshStartedAtMs: args.refreshStartedAtMs,
          priorCachedAt: args.priorCachedAtByAccountId.get(entry.provider.id),
          forceRefresh: args.forceRefresh,
        });
        const db = set(writeDb$);
        const account = and(
          eq(modelProviderAccounts.id, entry.provider.id),
          eq(modelProviderAccounts.orgId, args.orgId),
          eq(modelProviderAccounts.userId, args.userId),
          isNull(modelProviderAccounts.disconnectedAt),
        );
        const storedCache = sql`COALESCE(${modelProviderAccounts.subscriptionUsageCache}, '{}'::jsonb)`;
        const priorSnapshot =
          entry.provider.type === "antigravity"
            ? sql`(${storedCache} - 'antigravityQuotaRetryAfterMs')`
            : storedCache;
        const write = await db
          .update(modelProviderAccounts)
          .set({
            // Optional catalog discovery can fail independently of quota reads.
            // Preserve the last confirmed permissions instead of widening access.
            subscriptionUsageCache: sql`${priorSnapshot} || ${sql.param(snapshot, modelProviderAccounts.subscriptionUsageCache)}::jsonb`,
            subscriptionUsageCachedAt: cachedAt,
            planType: boundedText(
              snapshot.planType ?? entry.provider.planType,
              PLAN_TYPE_MAX_LENGTH,
            ),
            ...persistedResetColumns(snapshot),
          })
          .where(
            and(
              account,
              // For reads started in the same millisecond, keep the first published snapshot.
              or(
                isNull(modelProviderAccounts.subscriptionUsageCachedAt),
                lt(modelProviderAccounts.subscriptionUsageCachedAt, cachedAt),
              ),
            ),
          );
        signal.throwIfAborted();
        if (write.rowCount === 1) {
          refreshedProvidersById.set(entry.provider.id, {
            ...entry.provider,
            subscriptionUsageCachedAt: cachedAt.toISOString(),
          });
          continue;
        }
        // Only a superseded write needs to read the published account back.
        const [row] = await db
          .select()
          .from(modelProviderAccounts)
          .where(account);
        signal.throwIfAborted();
        if (row) {
          refreshedProvidersById.set(
            entry.provider.id,
            supersededProviderResponse(row, now()),
          );
        }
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

const recordAntigravityQuotaDenial$ = command(
  async (
    { set },
    args: {
      readonly credentials:
        PersonalSubscriptionAccountCiphertexts | null | undefined;
      readonly accountUpdatedAt: Date;
      readonly refreshStartedAtMs: number;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const refreshGrant = args.credentials?.secrets.find((secret) => {
      return secret.name === "ANTIGRAVITY_REFRESH_TOKEN";
    });
    if (!args.credentials || !refreshGrant) {
      return;
    }
    const { account } = args.credentials;
    const db = set(writeDb$);
    const currentGrant = db
      .select({ id: modelProviderAccountSecrets.id })
      .from(modelProviderAccountSecrets)
      .where(
        and(
          eq(modelProviderAccountSecrets.modelProviderAccountId, account.id),
          eq(modelProviderAccountSecrets.name, refreshGrant.name),
          eq(
            modelProviderAccountSecrets.encryptedValue,
            refreshGrant.encryptedValue,
          ),
        ),
      );
    const outcome: ModelProviderSubscriptionUsageCache = {
      antigravityQuotaRetryAfterMs: antigravityQuotaRetryAfterMs(),
    };
    // A delayed 403 must not suppress reads on a replacement grant or after
    // a successful read already superseded this attempt.
    await db
      .update(modelProviderAccounts)
      .set({
        subscriptionUsageCache: sql`COALESCE(${modelProviderAccounts.subscriptionUsageCache}, '{}'::jsonb) || ${sql.param(outcome, modelProviderAccounts.subscriptionUsageCache)}::jsonb`,
      })
      .where(
        and(
          eq(modelProviderAccounts.id, account.id),
          eq(modelProviderAccounts.orgId, account.orgId),
          eq(modelProviderAccounts.userId, account.userId),
          eq(modelProviderAccounts.updatedAt, args.accountUpdatedAt),
          eq(modelProviderAccounts.needsReconnect, false),
          isNull(modelProviderAccounts.disconnectedAt),
          or(
            isNull(modelProviderAccounts.subscriptionUsageCachedAt),
            lt(
              modelProviderAccounts.subscriptionUsageCachedAt,
              new Date(args.refreshStartedAtMs),
            ),
          ),
          exists(currentGrant),
        ),
      );
    signal.throwIfAborted();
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
  // The list still carries the stored account during a Codex usage outage.
  if (isCodexUsageRequestError(args.error) && args.error.status === 503) {
    L.info("codex usage unavailable upstream", {
      status: args.error.status,
      ...providerFields,
    });
    return;
  }
  const denied =
    args.error instanceof AntigravityCloudCodeForbiddenError
      ? args.error
      : null;
  L.warn("failed to refresh personal model provider subscription usage", {
    error: args.error,
    ...denied?.logFields,
    ...providerFields,
  });
}

function subscriptionModelsChanged(args: {
  readonly previous: readonly ModelProviderResponse[];
  readonly refreshed: readonly RefreshedProviderResult[];
  readonly published: ReadonlyMap<string, ModelProviderResponse>;
  readonly accounts: ReadonlyMap<
    string,
    PersonalSubscriptionAccountCiphertexts
  > | null;
}): boolean {
  return args.refreshed.some((entry) => {
    const prior = args.previous.find((provider) => {
      return provider.id === entry.provider.id;
    });
    const previousAccess = args.accounts?.get(entry.provider.id)?.account
      .subscriptionUsageCache?.modelAccess;
    return (
      prior?.planType !== args.published.get(entry.provider.id)?.planType ||
      (entry.cacheSnapshot?.modelAccess !== undefined &&
        JSON.stringify(previousAccess) !==
          JSON.stringify(entry.cacheSnapshot.modelAccess))
    );
  });
}

function refreshedSubscriptionList(
  result: ModelProviderListResponse,
  cached: ReadonlyMap<string, ModelProviderResponse>,
  refreshed?: ReadonlyMap<string, ModelProviderResponse>,
): ModelProviderListResponse {
  return {
    modelProviders: result.modelProviders.map((provider) => {
      return cached.get(provider.id) ?? refreshed?.get(provider.id) ?? provider;
    }),
  };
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

    const refreshStartedAtMs = now();
    const { cachedProvidersById, providersToRefresh } =
      partitionCachedSubscriptionUsage({
        modelProviders: args.result.modelProviders,
        usageCacheByAccountId: args.usageCacheByAccountId,
        forceRefresh: args.forceRefresh,
        nowMs: refreshStartedAtMs,
      });

    if (providersToRefresh.length === 0) {
      return refreshedSubscriptionList(args.result, cachedProvidersById);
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
        refreshStartedAtMs,
        priorCachedAtByAccountId: priorUsageCachedAtByAccountId(
          args.usageCacheByAccountId,
          prefetchedCiphertextsById,
        ),
        forceRefresh: args.forceRefresh,
      },
      signal,
    );

    const modelsChanged = subscriptionModelsChanged({
      previous: args.result.modelProviders,
      refreshed: refreshedEntries,
      published: refreshedProvidersById,
      accounts: prefetchedCiphertextsById,
    });
    if (modelsChanged) {
      await publishPersonalModelProvidersChangedSafely(args.userId);
      signal.throwIfAborted();
    }

    return refreshedSubscriptionList(
      args.result,
      cachedProvidersById,
      refreshedProvidersById,
    );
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
          subscriptionUsageCache: subscriptionModelAccessOnlyCache(),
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
