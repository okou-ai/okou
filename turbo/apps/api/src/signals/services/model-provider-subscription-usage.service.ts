import { randomUUID } from "node:crypto";
import { HttpStatusError } from "@okouai/connectors/accept";
import { command } from "ccstate";
import type {
  ModelProviderListResponse,
  ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { and, eq, isNull, or, sql } from "drizzle-orm";
import { delay } from "signal-timers";

import {
  storedSubscriptionUsage,
  subscriptionReadResult,
  subscriptionResetFields,
  subscriptionResponse,
  subscriptionWindowsCurrent,
  type SubscriptionResult,
} from "./subscription-usage-cache";
import {
  invalidateCodexResetCreditExpiry,
  prepareCodexResetCreditExpiryRead,
} from "./codex-reset-credit-expiry.service";
import { logger } from "../../lib/log";
import { now, nowDateSql, timestampWithoutTimeZone } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { notFound } from "../../lib/error";
import { joinAll, settle } from "../utils";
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
import { runSubscriptionQuery$ } from "./personal-subscription-refresh-persistence.service";
import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  accountResponse,
  personalModelProviderAccountOrder,
  personalSubscriptionAccountsCiphertextsByIdFromRows,
  personalSubscriptionAccountsCiphertextsReadPlan,
  type PersonalSubscriptionAccountCiphertexts,
  type StoredSubscriptionUsageCache,
  type PersonalModelProviderAccountsWithUsageCache,
} from "./model-provider-account.service";

const L = logger("model-provider-subscription-usage.service");

const CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME = "CLAUDE_CODE_OAUTH_TOKEN";

const READ_TIMEOUT_MS = 30_000;
const OBSERVATION_DELAYS_MS = Object.freeze([0, 75, 225, 600]);
const PLAN_TYPE_MAX_LENGTH = 32;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;

interface SubscriptionMetadata {
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: Date | null;
  readonly subscriptionUsage?: SubscriptionUsageMetadata | null;
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: Date | null;
  readonly resetCreditExpiryTrustedUntilMs?: number;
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
    resetCreditExpiryTrustedUntilMs: metadata.resetCreditExpiryTrustedUntilMs,
  };
}

function boundedText(
  value: string | null | undefined,
  maxLength: number,
): string | undefined {
  const trimmed = value?.trim();
  return trimmed && trimmed.length <= maxLength ? trimmed : undefined;
}

function persistedResetColumns(
  snapshot: ModelProviderSubscriptionUsageCache,
  nowMs: number,
): {
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: Date;
} {
  const reset = subscriptionResetFields(snapshot, nowMs);
  if (!reset.subscriptionNextResetAt) {
    return {};
  }
  return {
    subscriptionResetPeriod:
      boundedText(
        reset.subscriptionResetPeriod,
        SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH,
      ) ?? null,
    subscriptionNextResetAt: new Date(reset.subscriptionNextResetAt),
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

interface RefreshedProviderResult {
  readonly provider: ModelProviderResponse;
  readonly cacheSnapshot: ModelProviderSubscriptionUsageCache | null;
}

interface RefreshProviderArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly provider: ModelProviderResponse;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly prefetchedCiphertexts: PersonalSubscriptionAccountCiphertexts;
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
    const accountMetadata = {
      sourceType: "model-provider" as const,
      sourceUserId: args.userId,
      ...(args.provider.modelProviderId ? { sourceId: args.provider.id } : {}),
      metadataKey: args.provider.type,
    };
    const readResetCreditExpiry = prepareCodexResetCreditExpiryRead(
      { orgId: args.orgId, userId: args.userId },
      args.prefetchedCiphertexts.account,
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
        accessToken,
      },
      signal,
    );

    return {
      provider: withSubscriptionMetadata(args.provider, metadata),
      cacheSnapshot:
        metadata && (metadata.usageResolved || metadata.planType)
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
    const firstMetadata = await settle(
      fetchAntigravitySubscriptionMetadata(
        { accessToken: grant.value.accessToken },
        signal,
      ),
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
    const retriedMetadata = await fetchAntigravitySubscriptionMetadata(
      { accessToken: retriedGrant.value.accessToken },
      signal,
    );
    signal.throwIfAborted();
    return antigravityRefreshedProviderResult(args.provider, retriedMetadata);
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

interface Member {
  readonly orgId: string;
  readonly userId: string;
}

interface SubscriptionListRead
  extends Member, PersonalModelProviderAccountsWithUsageCache {
  readonly forceRefresh?: boolean;
}

interface UsageObservation extends RefreshedProviderResult {
  readonly retryAfterMs?: number;
}

type PendingRead = NonNullable<
  ModelProviderSubscriptionUsageCache["pendingRead"]
>;

function connectedAccount(member: Member) {
  return and(
    eq(modelProviderAccounts.orgId, member.orgId),
    eq(modelProviderAccounts.userId, member.userId),
    isNull(modelProviderAccounts.disconnectedAt),
  );
}

function sameAccount(provider: ModelProviderResponse) {
  return and(
    eq(modelProviderAccounts.id, provider.id),
    eq(modelProviderAccounts.type, provider.type),
  );
}

function readInProgress(
  snapshot: ModelProviderSubscriptionUsageCache | null | undefined,
  nowMs: number,
) {
  return (snapshot?.pendingRead?.expiresAtMs ?? 0) > nowMs;
}

function cachedResponse(
  provider: ModelProviderResponse,
  cached: StoredSubscriptionUsageCache | undefined,
  nowMs: number,
  forceRefresh?: boolean,
): SubscriptionResult | null {
  if (provider.needsReconnect || !provider.modelProviderId) {
    return { provider, hasUsage: false };
  }
  if (!cached || forceRefresh) {
    return null;
  }
  const hit = storedSubscriptionUsage(provider, cached, nowMs);
  if (hit && subscriptionWindowsCurrent(hit.snapshot, nowMs)) {
    return hit;
  }
  if (
    provider.type === "antigravity" &&
    (cached.snapshot.antigravityQuotaRetryAfterMs ?? 0) > nowMs
  ) {
    return subscriptionReadResult({ provider, previous: cached, nowMs });
  }
  return null;
}

const startSubscriptionReads$ = command(
  async (
    { get, set },
    args: {
      readonly list: SubscriptionListRead;
      readonly candidates: readonly ModelProviderResponse[];
      readonly pendingRead: PendingRead;
    },
    signal: AbortSignal,
  ) => {
    const { list, candidates, pendingRead } = args;
    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
    // Check the exact state on which freshness was decided. A competing
    // refresh changes the JSON even when there was no successful read yet.
    const started = await set(writeDb$)
      .update(modelProviderAccounts)
      .set({
        subscriptionUsageCache: sql`coalesce(${cache}, '{}'::jsonb) || ${sql.param({ pendingRead }, cache)}::jsonb`,
      })
      .where(
        and(
          connectedAccount(list),
          eq(modelProviderAccounts.needsReconnect, false),
          or(
            ...candidates.map((provider) => {
              const prior = list.usageCacheByAccountId.get(provider.id);
              return and(
                sameAccount(provider),
                prior ? eq(cache, prior.snapshot) : isNull(cache),
                prior?.cachedAt
                  ? eq(cachedAt, prior.cachedAt)
                  : isNull(cachedAt),
              );
            }),
          ),
        ),
      )
      .returning({ id: modelProviderAccounts.id });
    signal.throwIfAborted();
    if (!started.length) {
      return null;
    }

    const plan = personalSubscriptionAccountsCiphertextsReadPlan({
      orgId: list.orgId,
      userId: list.userId,
      accountIds: started.map(({ id }) => {
        return id;
      }),
    });
    const rows = await get(db$)
      .select(plan.columns)
      .from(plan.from)
      .leftJoin(plan.join.table, plan.join.on)
      .where(plan.where);
    signal.throwIfAborted();
    const featureSwitchContext = await get(
      userFeatureSwitchContext(list.orgId, list.userId),
    );
    signal.throwIfAborted();
    return {
      credentials: personalSubscriptionAccountsCiphertextsByIdFromRows(rows),
      featureSwitchContext,
    };
  },
);

// A failed or partial read can keep the prior usage timestamp. Sign-in can
// also seed quota directly without a completed refresh ID.
function hasNewUsage(
  cached: StoredSubscriptionUsageCache,
  previous: StoredSubscriptionUsageCache | undefined,
) {
  const lastRead = cached.snapshot.lastRead;
  return lastRead
    ? lastRead.hasUsage && lastRead.id !== previous?.snapshot.lastRead?.id
    : cached.cachedAt?.getTime() !== previous?.cachedAt?.getTime();
}

// A competing request may be on a different API instance. Only observe its
// progress here. An abandoned read can be replaced by a subsequent request.
const publishedSubscriptions$ = command(
  async (
    { get },
    args: {
      readonly list: SubscriptionListRead;
      readonly responses: ReadonlyMap<string, SubscriptionResult>;
    },
    signal: AbortSignal,
  ) => {
    const { list, responses } = args;
    const providers = list.result.modelProviders;
    const ready: SubscriptionResult[] = [];
    for (const provider of providers) {
      const response = responses.get(provider.id);
      if (!response || response.provider.isActive !== provider.isActive) {
        break;
      }
      ready.push(response);
    }
    if (ready.length === providers.length) {
      return ready;
    }

    // A switch or disconnect can change two rows together. Take membership,
    // active flags and ordering from one observation of the requested IDs.
    const db = get(db$);
    const scope = and(
      connectedAccount(list),
      or(...providers.map(sameAccount)),
    );
    let rows: (typeof modelProviderAccounts.$inferSelect)[] = [];
    for (const wait of OBSERVATION_DELAYS_MS) {
      if (wait) {
        await delay(wait, { signal });
      }
      rows = await db
        .select()
        .from(modelProviderAccounts)
        .where(scope)
        .orderBy(...personalModelProviderAccountOrder());
      signal.throwIfAborted();
      const nowMs = now();
      const waiting = rows.some((row) => {
        return (
          !responses.has(row.id) &&
          !row.needsReconnect &&
          readInProgress(row.subscriptionUsageCache, nowMs)
        );
      });
      if (!waiting) {
        break;
      }
    }

    const nowMs = now();
    return rows.map((row): SubscriptionResult => {
      const provider = accountResponse({
        account: row,
        provider: { id: row.modelProviderId },
      });
      if (provider.needsReconnect) {
        return { provider, hasUsage: false };
      }
      const cached = row.subscriptionUsageCache
        ? {
            snapshot: row.subscriptionUsageCache,
            cachedAt: row.subscriptionUsageCachedAt,
          }
        : undefined;
      const previous = list.usageCacheByAccountId.get(row.id);
      const completed =
        cached &&
        (responses.get(row.id)?.hasUsage ||
          (!readInProgress(cached.snapshot, nowMs) &&
            hasNewUsage(cached, previous)))
          ? storedSubscriptionUsage(provider, cached, nowMs)
          : null;
      return (
        completed ??
        subscriptionReadResult({ provider, previous: cached, nowMs })
      );
    });
  },
);

const observeSubscription$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<UsageObservation> => {
    const result = await settle(set(refreshProvider$, args, signal), signal);
    signal.throwIfAborted();
    if (result.ok) {
      return result.value;
    }
    logRefreshProviderError({ ...args, error: result.error });
    return {
      provider: args.provider,
      cacheSnapshot: null,
      retryAfterMs:
        result.error instanceof AntigravityCloudCodeForbiddenError
          ? antigravityQuotaRetryAfterMs()
          : undefined,
    };
  },
);

const refreshSubscription$ = command(
  async (
    { get, set },
    args: {
      readonly list: SubscriptionListRead;
      readonly pendingRead: PendingRead;
      readonly credentials: PersonalSubscriptionAccountCiphertexts;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ) => {
    const { list, pendingRead, credentials } = args;
    // An empty cache may have been rebound before admission. Use the
    // account read with the credentials, not the original list entry.
    const { account } = credentials;
    const entry = await set(
      observeSubscription$,
      {
        orgId: list.orgId,
        userId: list.userId,
        provider: accountResponse({
          account,
          provider: { id: account.modelProviderId },
        }),
        prefetchedCiphertexts: credentials,
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    const previous = list.usageCacheByAccountId.get(entry.provider.id);
    const nowMs = now();
    const result = subscriptionReadResult({
      provider: entry.provider,
      previous,
      nowMs,
      observed: entry.cacheSnapshot
        ? {
            snapshot: entry.cacheSnapshot,
            startedAtMs: pendingRead.startedAtMs,
            cachedAt: nextSubscriptionUsageCachedAt({
              refreshStartedAtMs: pendingRead.startedAtMs,
              priorCachedAt: previous?.cachedAt ?? undefined,
              forceRefresh: list.forceRefresh,
            }),
          }
        : undefined,
      retryAfterMs: entry.retryAfterMs,
    });
    const cache = modelProviderAccounts.subscriptionUsageCache;
    // Reset, rebinding and terminal refresh failures clear or replace the
    // snapshot. Ordinary token renewal leaves this attempt intact.
    const publish = set(writeDb$)
      .update(modelProviderAccounts)
      .set({
        subscriptionUsageCache: {
          ...result.snapshot,
          lastRead: { id: pendingRead.id, hasUsage: result.hasUsage },
        },
        subscriptionUsageCachedAt: result.cachedAt,
        planType: boundedText(
          entry.cacheSnapshot?.planType,
          PLAN_TYPE_MAX_LENGTH,
        ),
        ...(entry.cacheSnapshot?.subscriptionUsage
          ? persistedResetColumns(entry.cacheSnapshot, nowMs)
          : {}),
      })
      .where(
        and(
          connectedAccount(list),
          sameAccount(entry.provider),
          eq(modelProviderAccounts.needsReconnect, false),
          sql`${cache}->'pendingRead'->>'id' = ${pendingRead.id}`,
          sql`${nowDateSql()} < ${timestampWithoutTimeZone(new Date(pendingRead.expiresAtMs))}::timestamp`,
        ),
      )
      .returning({ id: modelProviderAccounts.id });
    const [updated] = await get(runSubscriptionQuery$)(publish, signal);
    signal.throwIfAborted();
    return updated ? result : null;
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

export const refreshPersonalModelProviderSubscriptionUsage$ = command(
  async (
    { set },
    args: SubscriptionListRead,
    signal: AbortSignal,
  ): Promise<ModelProviderListResponse> => {
    const refreshStartedAtMs = now();
    const responses = new Map<string, SubscriptionResult>();
    const candidates: ModelProviderResponse[] = [];
    for (const provider of args.result.modelProviders) {
      const cached = args.usageCacheByAccountId.get(provider.id);
      const hit = cachedResponse(
        provider,
        cached,
        refreshStartedAtMs,
        args.forceRefresh,
      );
      if (hit) {
        responses.set(provider.id, hit);
      } else if (!readInProgress(cached?.snapshot, refreshStartedAtMs)) {
        candidates.push(provider);
      }
    }

    if (responses.size === args.result.modelProviders.length) {
      return {
        modelProviders: Array.from(responses.values(), (hit) => {
          return subscriptionResponse(hit, refreshStartedAtMs);
        }),
      };
    }
    const pendingRead: PendingRead = {
      id: randomUUID(),
      startedAtMs: refreshStartedAtMs,
      expiresAtMs: refreshStartedAtMs + READ_TIMEOUT_MS,
    };
    const started = candidates.length
      ? await set(
          startSubscriptionReads$,
          { list: args, candidates, pendingRead },
          signal,
        )
      : null;
    signal.throwIfAborted();

    // Publish each result as soon as its provider responds. Credential and
    // quota statements share the same per-request execution order.
    if (started && now() < pendingRead.expiresAtMs) {
      const reads: Promise<SubscriptionResult | null>[] = [];
      for (const credentials of started.credentials.values()) {
        if (
          credentials.account.subscriptionUsageCache?.pendingRead?.id !==
          pendingRead.id
        ) {
          continue;
        }
        reads.push(
          set(
            refreshSubscription$,
            {
              list: args,
              pendingRead,
              credentials,
              featureSwitchContext: started.featureSwitchContext,
            },
            signal,
          ),
        );
      }
      const completed = await joinAll(reads);
      signal.throwIfAborted();
      for (const response of completed) {
        if (response) {
          responses.set(response.provider.id, response);
        }
      }
    }

    const published = await set(
      publishedSubscriptions$,
      { list: args, responses },
      signal,
    );
    const nowMs = now();
    return {
      modelProviders: published.map((response) => {
        return subscriptionResponse(response, nowMs);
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
