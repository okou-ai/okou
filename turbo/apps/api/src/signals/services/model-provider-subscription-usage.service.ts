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
import { subscriptionUsageQueries } from "@okouai/db/schema/subscription-usage-query";
import { and, eq, inArray, isNull, lt, sql } from "drizzle-orm";
import { number, object, string } from "zod";

import { parseRawRows } from "../../lib/db-raw-rows";
import { notFound } from "../../lib/error";
import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { writeDb$, db$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import { settle } from "../utils";
import { resolveCurrentPersonalSubscriptionBundleForApi$ } from "./agent-webhook-firewall-auth.service";
import {
  AntigravityAccountUnavailable,
  refreshAntigravityAccessToken$,
} from "./antigravity-run-credential.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import type { StoredSubscriptionUsageCache } from "./model-provider-account.service";
import {
  consumeCodexResetCreditViaWorker,
  isSubscriptionProbeWorkerConfigured,
  probeSubscriptionUsageViaWorker,
  type CodexRateLimitResetCreditOutcome,
  type SubscriptionProbeSnapshot,
  type SubscriptionProbeUsageResult,
} from "./subscription-probe-client.service";

const L = logger("model-provider-subscription-usage.service");

const CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME = "CLAUDE_CODE_OAUTH_TOKEN";

const SUBSCRIPTION_USAGE_CACHE_TTL_MS = 5 * 60 * 1000;
const STALE_RUNNING_QUERY_TIMEOUT_MS = 2 * 60 * 1000;
const TERMINAL_QUERY_RETENTION_MS = 24 * 60 * 60 * 1000;
const MAX_QUERIES_PER_CRON_TICK = 10;

const PLAN_TYPE_MAX_LENGTH = 32;
const ACCOUNT_EMAIL_MAX_LENGTH = 320;
const WORKSPACE_NAME_MAX_LENGTH = 255;
const SUBSCRIPTION_RESET_PERIOD_MAX_LENGTH = 64;
const ERROR_MESSAGE_MAX_LENGTH = 500;

function isProbeableProviderType(type: string): boolean {
  return (
    type === "antigravity" ||
    type === "claude-code-oauth-token" ||
    type === "codex-oauth-token"
  );
}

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

const claimedQueryRowSchema = object({
  id: string(),
  model_provider_account_id: string(),
  org_id: string(),
  user_id: string(),
  provider_type: string(),
});

function hydrateProviderFromCachedSnapshot(
  provider: ModelProviderResponse,
  cached: StoredSubscriptionUsageCache,
  nowMs: number,
): ModelProviderResponse | null {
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

function truncateErrorMessage(message: string): string {
  const trimmed = message.trim();
  if (trimmed.length <= ERROR_MESSAGE_MAX_LENGTH) {
    return trimmed;
  }
  return trimmed.slice(0, ERROR_MESSAGE_MAX_LENGTH);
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

function isCacheFresh(
  cached: StoredSubscriptionUsageCache | undefined,
  nowMs: number,
): boolean {
  if (!cached) {
    return false;
  }
  return nowMs - cached.cachedAt.getTime() < SUBSCRIPTION_USAGE_CACHE_TTL_MS;
}

function shouldEnqueueUsageQuery(args: {
  readonly provider: ModelProviderResponse;
  readonly cached: StoredSubscriptionUsageCache | undefined;
  readonly forceRefresh: boolean | undefined;
  readonly nowMs: number;
}): boolean {
  if (!args.provider.modelProviderId) {
    return false;
  }
  if (!isProbeableProviderType(args.provider.type)) {
    return false;
  }
  if (args.provider.needsReconnect) {
    return false;
  }
  if (args.forceRefresh) {
    return true;
  }
  return !isCacheFresh(args.cached, args.nowMs);
}

/**
 * Hydrate personal subscription accounts from the DB cache and enqueue
 * out-of-band CLI probe jobs for any accounts with missing or expired cache
 * (or when `forceRefresh` is requested). Never calls provider APIs inline.
 */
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

    let usageCacheByAccountId = args.usageCacheByAccountId;
    if (!usageCacheByAccountId) {
      const accountIds = args.result.modelProviders
        .filter((provider) => {
          return Boolean(provider.modelProviderId);
        })
        .map((provider) => {
          return provider.id;
        });
      if (accountIds.length > 0) {
        const rows = await get(db$)
          .select({
            id: modelProviderAccounts.id,
            subscriptionUsageCache:
              modelProviderAccounts.subscriptionUsageCache,
            subscriptionUsageCachedAt:
              modelProviderAccounts.subscriptionUsageCachedAt,
          })
          .from(modelProviderAccounts)
          .where(
            and(
              eq(modelProviderAccounts.orgId, args.orgId),
              eq(modelProviderAccounts.userId, args.userId),
              inArray(modelProviderAccounts.id, accountIds),
              isNull(modelProviderAccounts.disconnectedAt),
            ),
          );
        signal.throwIfAborted();
        const loaded = new Map<string, StoredSubscriptionUsageCache>();
        for (const row of rows) {
          if (row.subscriptionUsageCache && row.subscriptionUsageCachedAt) {
            loaded.set(row.id, {
              snapshot: row.subscriptionUsageCache,
              cachedAt: row.subscriptionUsageCachedAt,
            });
          }
        }
        usageCacheByAccountId = loaded;
      }
    }

    const nowMs = now();
    const accountsToQueue: {
      readonly modelProviderAccountId: string;
      readonly providerType: string;
    }[] = [];

    const modelProviders = args.result.modelProviders.map((provider) => {
      const cached = usageCacheByAccountId?.get(provider.id);
      if (
        shouldEnqueueUsageQuery({
          provider,
          cached,
          forceRefresh: args.forceRefresh,
          nowMs,
        })
      ) {
        accountsToQueue.push({
          modelProviderAccountId: provider.id,
          providerType: provider.type,
        });
      }
      if (!cached || provider.needsReconnect) {
        return provider;
      }
      return (
        hydrateProviderFromCachedSnapshot(provider, cached, nowMs) ?? provider
      );
    });

    if (accountsToQueue.length > 0) {
      const requestedAt = new Date(nowMs);
      await set(writeDb$)
        .insert(subscriptionUsageQueries)
        .values(
          accountsToQueue.map((item) => {
            return {
              modelProviderAccountId: item.modelProviderAccountId,
              orgId: args.orgId,
              userId: args.userId,
              providerType: item.providerType,
              status: "pending" as const,
              requestedAt,
              createdAt: requestedAt,
              updatedAt: requestedAt,
            };
          }),
        )
        .onConflictDoNothing();
      signal.throwIfAborted();
    }

    return { modelProviders };
  },
);

function snapshotToUsageCache(
  snapshot: SubscriptionProbeSnapshot,
  account: typeof modelProviderAccounts.$inferSelect,
): ModelProviderSubscriptionUsageCache {
  return {
    accountEmail: snapshot.accountEmail ?? account.accountEmail ?? null,
    workspaceName: snapshot.workspaceName ?? account.workspaceName ?? null,
    planType: snapshot.planType ?? account.planType ?? null,
    subscriptionResetPeriod: snapshot.subscriptionResetPeriod ?? null,
    subscriptionNextResetAt: snapshot.subscriptionNextResetAt ?? null,
    subscriptionUsage: snapshot.subscriptionUsage ?? null,
    ...(snapshot.subscriptionCredits !== undefined
      ? { subscriptionCredits: snapshot.subscriptionCredits }
      : {}),
    subscriptionResetCredits: snapshot.subscriptionResetCredits ?? null,
    subscriptionResetCreditsNextExpiresAt:
      snapshot.subscriptionResetCreditsNextExpiresAt ?? null,
  };
}

const persistProbeSnapshotToAccount$ = command(
  async (
    { set },
    args: {
      readonly account: typeof modelProviderAccounts.$inferSelect;
      readonly snapshot: SubscriptionProbeSnapshot;
      readonly cachedAt: Date;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const cache = snapshotToUsageCache(args.snapshot, args.account);
    const planType = boundedText(cache.planType, PLAN_TYPE_MAX_LENGTH);
    const accountEmail = boundedText(
      args.snapshot.accountEmail,
      ACCOUNT_EMAIL_MAX_LENGTH,
    );
    const workspaceName = boundedText(
      args.snapshot.workspaceName,
      WORKSPACE_NAME_MAX_LENGTH,
    );

    await set(writeDb$)
      .update(modelProviderAccounts)
      .set({
        subscriptionUsageCache: cache,
        subscriptionUsageCachedAt: args.cachedAt,
        ...(planType ? { planType } : {}),
        ...(accountEmail && !args.account.accountEmail ? { accountEmail } : {}),
        ...(workspaceName && !args.account.workspaceName
          ? { workspaceName }
          : {}),
        ...persistedResetColumns(cache),
        ...(args.account.type === "codex-oauth-token"
          ? { needsReconnect: false, lastRefreshErrorCode: null }
          : {}),
        updatedAt: args.cachedAt,
      })
      .where(
        and(
          eq(modelProviderAccounts.id, args.account.id),
          isNull(modelProviderAccounts.disconnectedAt),
        ),
      );
    signal.throwIfAborted();
  },
);

type ProbeAccountOutcome =
  | {
      readonly kind: "completed";
      readonly notifyUser: boolean;
    }
  | {
      readonly kind: "failed";
      readonly errorMessage: string;
      readonly notifyUser: boolean;
    };

const probeCodexAccount$ = command(
  async (
    { set },
    args: {
      readonly account: typeof modelProviderAccounts.$inferSelect;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<ProbeAccountOutcome> => {
    const bundle = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.account.orgId,
        userId: args.account.userId,
        key: "CHATGPT_ACCESS_TOKEN",
        providerKey: "codex-oauth-token",
        metadata: {
          sourceType: "model-provider",
          sourceUserId: args.account.userId,
          sourceId: args.account.id,
          metadataKey: "codex-oauth-token",
        },
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (bundle.status === "unavailable") {
      return {
        kind: "failed",
        errorMessage: "Codex credentials unavailable",
        notifyUser: Boolean(bundle.reconnectState?.needsReconnect),
      };
    }

    const accessToken = bundle.values.get("CHATGPT_ACCESS_TOKEN");
    const accountId = bundle.values.get("CHATGPT_ACCOUNT_ID");
    const idToken = bundle.values.get("CHATGPT_ID_TOKEN") ?? null;
    if (!accessToken || !accountId) {
      return {
        kind: "failed",
        errorMessage: "Codex account credentials incomplete",
        notifyUser: false,
      };
    }

    const probeResult = await probeSubscriptionUsageViaWorker(
      {
        provider: "codex-oauth-token",
        accessToken,
        accountId,
        idToken,
      },
      signal,
    );
    signal.throwIfAborted();
    if (probeResult.status !== "ok") {
      return {
        kind: "failed",
        errorMessage: `${probeResult.errorCode}: ${probeResult.message}`,
        notifyUser: false,
      };
    }

    await set(
      persistProbeSnapshotToAccount$,
      {
        account: args.account,
        snapshot: probeResult.snapshot,
        cachedAt: nowDate(),
      },
      signal,
    );
    return { kind: "completed", notifyUser: true };
  },
);

const probeClaudeCodeAccount$ = command(
  async (
    { set },
    args: {
      readonly account: typeof modelProviderAccounts.$inferSelect;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<ProbeAccountOutcome> => {
    const bundle = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.account.orgId,
        userId: args.account.userId,
        key: CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME,
        providerKey: "claude-code-oauth-token",
        metadata: {
          sourceType: "model-provider",
          sourceUserId: args.account.userId,
          sourceId: args.account.id,
          metadataKey: "claude-code-oauth-token",
        },
        featureSwitchContext: args.featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    const accessToken =
      bundle.status === "available"
        ? bundle.values.get(CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME)
        : undefined;
    if (!accessToken) {
      return {
        kind: "failed",
        errorMessage: "Claude Code OAuth token unavailable",
        notifyUser: false,
      };
    }

    const probeResult = await probeSubscriptionUsageViaWorker(
      {
        provider: "claude-code-oauth-token",
        accessToken,
      },
      signal,
    );
    signal.throwIfAborted();
    if (probeResult.status !== "ok") {
      return {
        kind: "failed",
        errorMessage: `${probeResult.errorCode}: ${probeResult.message}`,
        notifyUser: false,
      };
    }

    await set(
      persistProbeSnapshotToAccount$,
      {
        account: args.account,
        snapshot: probeResult.snapshot,
        cachedAt: nowDate(),
      },
      signal,
    );
    return { kind: "completed", notifyUser: true };
  },
);

const probeAntigravityAccount$ = command(
  async (
    { set },
    args: {
      readonly account: typeof modelProviderAccounts.$inferSelect;
      readonly featureSwitchContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<ProbeAccountOutcome> => {
    const grant = await settle(
      set(
        refreshAntigravityAccessToken$,
        {
          orgId: args.account.orgId,
          userId: args.account.userId,
          accountId: args.account.id,
          featureSwitchContext: args.featureSwitchContext,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();
    if (!grant.ok) {
      if (grant.error instanceof AntigravityAccountUnavailable) {
        return {
          kind: "failed",
          errorMessage: grant.error.message,
          notifyUser: grant.error.reason === "reconnect_required",
        };
      }
      throw grant.error;
    }

    let probeResult: SubscriptionProbeUsageResult =
      await probeSubscriptionUsageViaWorker(
        {
          provider: "antigravity",
          accessToken: grant.value.accessToken,
        },
        signal,
      );
    signal.throwIfAborted();

    if (probeResult.status === "auth_error" && !grant.value.refreshed) {
      const retriedGrant = await settle(
        set(
          refreshAntigravityAccessToken$,
          {
            orgId: args.account.orgId,
            userId: args.account.userId,
            accountId: args.account.id,
            forceRefresh: true,
            featureSwitchContext: args.featureSwitchContext,
          },
          signal,
        ),
        signal,
      );
      signal.throwIfAborted();
      if (!retriedGrant.ok) {
        if (retriedGrant.error instanceof AntigravityAccountUnavailable) {
          return {
            kind: "failed",
            errorMessage: retriedGrant.error.message,
            notifyUser: retriedGrant.error.reason === "reconnect_required",
          };
        }
        throw retriedGrant.error;
      }
      probeResult = await probeSubscriptionUsageViaWorker(
        {
          provider: "antigravity",
          accessToken: retriedGrant.value.accessToken,
        },
        signal,
      );
      signal.throwIfAborted();
    }

    if (probeResult.status !== "ok") {
      return {
        kind: "failed",
        errorMessage: `${probeResult.errorCode}: ${probeResult.message}`,
        notifyUser: false,
      };
    }

    await set(
      persistProbeSnapshotToAccount$,
      {
        account: args.account,
        snapshot: probeResult.snapshot,
        cachedAt: nowDate(),
      },
      signal,
    );
    return { kind: "completed", notifyUser: true };
  },
);

const executeClaimedUsageQuery$ = command(
  async (
    { get, set },
    job: {
      readonly id: string;
      readonly modelProviderAccountId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly providerType: string;
    },
    signal: AbortSignal,
  ): Promise<ProbeAccountOutcome> => {
    const db = set(writeDb$);
    const [account] = await db
      .select()
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.id, job.modelProviderAccountId),
          eq(modelProviderAccounts.orgId, job.orgId),
          eq(modelProviderAccounts.userId, job.userId),
          isNull(modelProviderAccounts.disconnectedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (!account || account.needsReconnect) {
      return { kind: "completed", notifyUser: false };
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(account.orgId, account.userId),
    );
    signal.throwIfAborted();

    if (account.type === "codex-oauth-token") {
      return await set(
        probeCodexAccount$,
        { account, featureSwitchContext },
        signal,
      );
    }
    if (account.type === "claude-code-oauth-token") {
      return await set(
        probeClaudeCodeAccount$,
        { account, featureSwitchContext },
        signal,
      );
    }
    if (account.type === "antigravity") {
      return await set(
        probeAntigravityAccount$,
        { account, featureSwitchContext },
        signal,
      );
    }

    return {
      kind: "failed",
      errorMessage: `Unsupported provider type: ${account.type}`,
      notifyUser: false,
    };
  },
);

const claimNextUsageQueries$ = command(async ({ set }, signal: AbortSignal) => {
  const db = set(writeDb$);
  const currentNow = nowDate();
  const staleCutoff = new Date(
    currentNow.getTime() - STALE_RUNNING_QUERY_TIMEOUT_MS,
  );
  const retentionCutoff = new Date(
    currentNow.getTime() - TERMINAL_QUERY_RETENTION_MS,
  );

  const reclaimed = await db
    .update(subscriptionUsageQueries)
    .set({
      status: "failed",
      errorMessage: "Subscription usage probe timed out",
      finishedAt: currentNow,
      updatedAt: currentNow,
    })
    .where(
      and(
        eq(subscriptionUsageQueries.status, "running"),
        lt(subscriptionUsageQueries.startedAt, staleCutoff),
      ),
    );
  signal.throwIfAborted();
  const reclaimedStale = reclaimed.rowCount ?? 0;

  await db
    .delete(subscriptionUsageQueries)
    .where(
      and(
        inArray(subscriptionUsageQueries.status, ["completed", "failed"]),
        lt(subscriptionUsageQueries.finishedAt, retentionCutoff),
      ),
    );
  signal.throwIfAborted();

  const claimedRows = parseRawRows(
    claimedQueryRowSchema,
    await db.execute(sql`
        WITH next_jobs AS (
          SELECT id
          FROM ${subscriptionUsageQueries}
          WHERE status = 'pending'
          ORDER BY requested_at ASC
          LIMIT ${MAX_QUERIES_PER_CRON_TICK}
          FOR UPDATE SKIP LOCKED
        )
        UPDATE ${subscriptionUsageQueries} q
        SET status = 'running',
            started_at = ${currentNow},
            updated_at = ${currentNow}
        FROM next_jobs
        WHERE q.id = next_jobs.id
        RETURNING q.id, q.model_provider_account_id, q.org_id, q.user_id, q.provider_type
      `),
  );
  signal.throwIfAborted();
  return { claimedRows, reclaimedStale };
});

const finalizeClaimedUsageQuery$ = command(
  async (
    { set },
    row: {
      readonly id: string;
      readonly model_provider_account_id: string;
      readonly org_id: string;
      readonly user_id: string;
      readonly provider_type: string;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly status: "completed" | "failed";
    readonly notifyUser: boolean;
  }> => {
    const db = set(writeDb$);
    const result = await settle(
      set(
        executeClaimedUsageQuery$,
        {
          id: row.id,
          modelProviderAccountId: row.model_provider_account_id,
          orgId: row.org_id,
          userId: row.user_id,
          providerType: row.provider_type,
        },
        signal,
      ),
      signal,
    );
    signal.throwIfAborted();

    const finishedAt = nowDate();
    if (result.ok && result.value.kind === "completed") {
      await db
        .update(subscriptionUsageQueries)
        .set({
          status: "completed",
          errorMessage: null,
          finishedAt,
          updatedAt: finishedAt,
        })
        .where(eq(subscriptionUsageQueries.id, row.id));
      signal.throwIfAborted();
      return { status: "completed", notifyUser: result.value.notifyUser };
    }

    const failedOutcome =
      result.ok && result.value.kind === "failed" ? result.value : null;
    const errorMessage = failedOutcome
      ? failedOutcome.errorMessage
      : !result.ok && result.error instanceof Error
        ? result.error.message
        : "Subscription usage probe failed";
    L.warn("subscription usage probe job failed", {
      queryId: row.id,
      modelProviderAccountId: row.model_provider_account_id,
      orgId: row.org_id,
      userId: row.user_id,
      providerType: row.provider_type,
      errorMessage: truncateErrorMessage(errorMessage),
    });
    await db
      .update(subscriptionUsageQueries)
      .set({
        status: "failed",
        errorMessage: truncateErrorMessage(errorMessage),
        finishedAt,
        updatedAt: finishedAt,
      })
      .where(eq(subscriptionUsageQueries.id, row.id));
    signal.throwIfAborted();
    return {
      status: "failed",
      notifyUser: failedOutcome?.notifyUser ?? false,
    };
  },
);

export const processSubscriptionUsageQueries$ = command(
  async (
    { set },
    signal: AbortSignal,
  ): Promise<{
    readonly claimed: number;
    readonly completed: number;
    readonly failed: number;
    readonly reclaimedStale: number;
  }> => {
    const { claimedRows, reclaimedStale } = await set(
      claimNextUsageQueries$,
      signal,
    );
    if (claimedRows.length === 0) {
      return { claimed: 0, completed: 0, failed: 0, reclaimedStale };
    }

    if (!isSubscriptionProbeWorkerConfigured()) {
      const db = set(writeDb$);
      const finishedAt = nowDate();
      await db
        .update(subscriptionUsageQueries)
        .set({
          status: "failed",
          errorMessage: "SUBSCRIPTION_PROBE_WORKER_URL is not configured",
          finishedAt,
          updatedAt: finishedAt,
        })
        .where(
          inArray(
            subscriptionUsageQueries.id,
            claimedRows.map((row) => {
              return row.id;
            }),
          ),
        );
      signal.throwIfAborted();
      return {
        claimed: claimedRows.length,
        completed: 0,
        failed: claimedRows.length,
        reclaimedStale,
      };
    }

    let completed = 0;
    let failed = 0;
    const notifiedUserIds = new Set<string>();

    await Promise.all(
      claimedRows.map(async (row) => {
        const outcome = await set(finalizeClaimedUsageQuery$, row, signal);
        if (outcome.status === "completed") {
          completed += 1;
        } else {
          failed += 1;
        }
        if (outcome.notifyUser) {
          notifiedUserIds.add(row.user_id);
        }
      }),
    );
    signal.throwIfAborted();

    for (const userId of notifiedUserIds) {
      await publishPersonalModelProvidersChangedSafely(userId);
      signal.throwIfAborted();
    }

    return {
      claimed: claimedRows.length,
      completed,
      failed,
      reclaimedStale,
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
    const idToken = accessTokenResult.values.get("CHATGPT_ID_TOKEN") ?? null;
    if (!accountId || !accessToken) {
      return notFound("Resource not found");
    }

    const db = set(writeDb$);
    const targetCondition = and(
      eq(modelProviderAccounts.orgId, args.orgId),
      eq(modelProviderAccounts.userId, args.userId),
      eq(modelProviderAccounts.type, "codex-oauth-token"),
      isNull(modelProviderAccounts.disconnectedAt),
      ...(args.modelProviderAccountId
        ? [eq(modelProviderAccounts.id, args.modelProviderAccountId)]
        : [eq(modelProviderAccounts.isActive, true)]),
    );

    const [targetAccount] = await db
      .select()
      .from(modelProviderAccounts)
      .where(targetCondition)
      .limit(1);
    signal.throwIfAborted();

    const clearUsageCache = async () => {
      await db
        .update(modelProviderAccounts)
        .set({
          subscriptionUsageCache: null,
          subscriptionUsageCachedAt: null,
        })
        .where(targetCondition);
    };

    await clearUsageCache();
    signal.throwIfAborted();

    const result = await consumeCodexResetCreditViaWorker(
      {
        accessToken,
        accountId,
        idToken,
        idempotencyKey: args.idempotencyKey,
      },
      signal,
    );
    signal.throwIfAborted();

    if (result.status !== "ok") {
      throw new Error(
        `Codex reset credit consume failed (${result.errorCode}): ${result.message}`,
      );
    }

    if (targetAccount && result.snapshot) {
      await set(
        persistProbeSnapshotToAccount$,
        {
          account: targetAccount,
          snapshot: result.snapshot,
          cachedAt: nowDate(),
        },
        signal,
      );
    } else {
      await clearUsageCache();
    }
    signal.throwIfAborted();

    await publishPersonalModelProvidersChangedSafely(args.userId);
    signal.throwIfAborted();
    return { outcome: result.outcome };
  },
);
