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
  storedSubscription,
  subscriptionCacheUpdate,
  subscriptionResetFields,
  subscriptionResponse,
  subscriptionUsageDue,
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
  connectedPersonalAccounts,
  isPersonalSubscriptionProviderType,
  personalModelProviderAccountOrder,
  personalSubscriptionAccountsCiphertextsByIdFromRows,
  personalSubscriptionAccountsCiphertextsReadPlan,
  type PersonalSubscriptionAccountCiphertexts,
} from "./model-provider-account.service";

const L = logger("model-provider-subscription-usage.service");

const CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME = "CLAUDE_CODE_OAUTH_TOKEN";

const READ_TIMEOUT_MS = 30_000;
const OBSERVATION_DELAYS_MS = Object.freeze([75, 225, 600]);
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
  readonly subscriptionNextResetAt?: Date | null;
} {
  if (!snapshot.subscriptionNextResetAt) {
    return {};
  }
  const reset = subscriptionResetFields(snapshot, nowMs);
  if (!reset.subscriptionNextResetAt) {
    // The new deadline elapsed during I/O. Retire the previous one too.
    return { subscriptionResetPeriod: null, subscriptionNextResetAt: null };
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

interface RefreshProviderArgs {
  readonly credentials: PersonalSubscriptionAccountCiphertexts;
  readonly featureSwitchContext: FeatureSwitchContext;
}

const readAntigravityUsage$ = command(
  async ({ set }, args: RefreshProviderArgs, signal: AbortSignal) => {
    const { account } = args.credentials;
    const scope = {
      orgId: account.orgId,
      userId: account.userId,
      accountId: account.id,
      featureSwitchContext: args.featureSwitchContext,
    };
    const grant = await set(
      refreshAntigravityAccessToken$,
      { ...scope, prefetchedCiphertexts: args.credentials },
      signal,
    );
    const first = await settle(
      fetchAntigravitySubscriptionMetadata(
        { accessToken: grant.accessToken },
        signal,
      ),
      signal,
    );
    if (first.ok) {
      return first.value;
    }
    if (
      grant.refreshed ||
      !(first.error instanceof HttpStatusError) ||
      first.error.status !== 401
    ) {
      throw first.error;
    }
    // A cached access token can be revoked early. Renew against the current
    // stored grant once, preserving the existing reconnect behavior.
    const renewed = await set(
      refreshAntigravityAccessToken$,
      { ...scope, forceRefresh: true },
      signal,
    );
    return await fetchAntigravitySubscriptionMetadata(
      { accessToken: renewed.accessToken },
      signal,
    );
  },
);

function credentialRequest(args: RefreshProviderArgs, key: string) {
  const { orgId, userId, type, id } = args.credentials.account;
  return {
    orgId,
    userId,
    key,
    providerKey: type,
    metadata: {
      sourceType: "model-provider" as const,
      sourceUserId: userId,
      sourceId: id,
      metadataKey: type,
    },
    featureSwitchContext: args.featureSwitchContext,
    prefetchedCiphertexts: args.credentials,
  };
}

// Provider reads produce observations only. The connected account row owns
// selection and reconnect state, even during token renewal.
const readProviderUsage$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<ModelProviderSubscriptionUsageCache | null> => {
    const { account } = args.credentials;
    if (account.type === "antigravity") {
      const metadata = await set(readAntigravityUsage$, args, signal);
      return metadata ? buildUsageCacheSnapshot(metadata) : null;
    }

    if (account.type === "codex-oauth-token") {
      const readResetCreditExpiry = prepareCodexResetCreditExpiryRead(
        { orgId: account.orgId, userId: account.userId },
        account,
      );
      const bundle = await set(
        resolveCurrentPersonalSubscriptionBundleForApi$,
        credentialRequest(args, "CHATGPT_ACCESS_TOKEN"),
        signal,
      );
      if (bundle.status === "unavailable") {
        return null;
      }
      const accountId = bundle.values.get("CHATGPT_ACCOUNT_ID");
      const accessToken = bundle.values.get("CHATGPT_ACCESS_TOKEN");
      if (!accountId || !accessToken) {
        return null;
      }
      const metadata = await fetchCodexUsageMetadata(
        {
          accessToken,
          accountId,
          idToken: bundle.values.get("CHATGPT_ID_TOKEN"),
          readResetCreditExpiry,
        },
        signal,
      );
      return buildUsageCacheSnapshot(metadata, metadata.subscriptionCredits);
    }

    if (account.type === "claude-code-oauth-token") {
      const bundle = await set(
        resolveCurrentPersonalSubscriptionBundleForApi$,
        credentialRequest(args, CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME),
        signal,
      );
      const accessToken =
        bundle.status === "available"
          ? bundle.values.get(CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME)
          : undefined;
      if (!accessToken) {
        return null;
      }
      const metadata = await fetchClaudeCodeSubscriptionMetadata(
        { accessToken },
        signal,
      );
      return metadata && (metadata.usageResolved || metadata.planType)
        ? buildUsageCacheSnapshot(metadata)
        : null;
    }
    return null;
  },
);

type AccountRow = typeof modelProviderAccounts.$inferSelect;
type PendingRead = NonNullable<
  ModelProviderSubscriptionUsageCache["pendingRead"]
>;

interface SubscriptionRequest {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId?: string;
  readonly forceRefresh: boolean;
}

// The same scope applies at admission and after I/O. Detail reads never
// enumerate or substitute another account.
const readSubscriptionAccounts$ = command(
  async ({ get }, request: SubscriptionRequest, signal: AbortSignal) => {
    const rows = await get(db$)
      .select()
      .from(modelProviderAccounts)
      .where(connectedPersonalAccounts(request, request.accountId))
      .orderBy(...personalModelProviderAccountOrder());
    signal.throwIfAborted();
    return rows.filter((row) => {
      return isPersonalSubscriptionProviderType(row.type);
    });
  },
);

function readInProgress(account: AccountRow, nowMs: number) {
  return (
    (account.subscriptionUsageCache?.pendingRead?.expiresAtMs ?? 0) > nowMs
  );
}

// Live readers need evidence of a successful observation since admission.
// A failed read leaves the old quota in place for ordinary cache hits.
// Google sign-in can still seed a snapshot without a completed read ID.
function subscriptionReadStatus(
  account: AccountRow,
  previous: AccountRow | undefined,
  nowMs: number,
) {
  if (account.needsReconnect) {
    return "unavailable";
  }
  if (!previous) {
    return "available";
  }
  const last = account.subscriptionUsageCache?.lastRead;
  if (last && last.id !== previous.subscriptionUsageCache?.lastRead?.id) {
    return last.hasUsage ? "available" : "unavailable";
  }
  if (
    !last &&
    account.subscriptionUsageCachedAt &&
    account.subscriptionUsageCachedAt.getTime() !==
      previous.subscriptionUsageCachedAt?.getTime()
  ) {
    return "available";
  }
  return readInProgress(account, nowMs) ? "pending" : "unavailable";
}

const startSubscriptionReads$ = command(
  async (
    { get, set },
    args: {
      readonly request: SubscriptionRequest;
      readonly candidates: readonly AccountRow[];
      readonly pendingRead: PendingRead;
    },
    signal: AbortSignal,
  ) => {
    const { request, candidates, pendingRead } = args;
    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
    // Compare the exact state used to decide freshness, including an
    // in-progress read on an account without a successful quota observation.
    const started = await set(writeDb$)
      .update(modelProviderAccounts)
      .set({
        subscriptionUsageCache: sql`coalesce(${cache}, '{}'::jsonb) || ${sql.param({ pendingRead }, cache)}::jsonb`,
      })
      .where(
        and(
          connectedPersonalAccounts(request),
          eq(modelProviderAccounts.needsReconnect, false),
          or(
            ...candidates.map((account) => {
              return and(
                eq(modelProviderAccounts.id, account.id),
                eq(modelProviderAccounts.type, account.type),
                account.subscriptionUsageCache
                  ? eq(cache, account.subscriptionUsageCache)
                  : isNull(cache),
                account.subscriptionUsageCachedAt
                  ? eq(cachedAt, account.subscriptionUsageCachedAt)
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
      orgId: request.orgId,
      userId: request.userId,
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
      userFeatureSwitchContext(request.orgId, request.userId),
    );
    signal.throwIfAborted();
    return {
      credentials: personalSubscriptionAccountsCiphertextsByIdFromRows(rows),
      featureSwitchContext,
    };
  },
);

const refreshSubscription$ = command(
  async (
    { get, set },
    args: RefreshProviderArgs & {
      readonly request: SubscriptionRequest;
      readonly pendingRead: PendingRead;
    },
    signal: AbortSignal,
  ) => {
    // Use the snapshot read with this grant. It owns the attempt, including
    // when an empty account was rebound before admission.
    const { pendingRead, credentials, request } = args;
    const { account } = credentials;
    const result = await settle(set(readProviderUsage$, args, signal), signal);
    signal.throwIfAborted();
    if (
      !result.ok &&
      !(result.error instanceof AntigravityAccountUnavailable)
    ) {
      logRefreshProviderError(account, result.error);
    }
    const snapshot = result.ok ? result.value : null;
    const nowMs = now();
    const update = subscriptionCacheUpdate({
      account,
      readId: pendingRead.id,
      nowMs,
      observed: snapshot
        ? {
            snapshot,
            startedAtMs: pendingRead.startedAtMs,
            cachedAt: nextSubscriptionUsageCachedAt({
              refreshStartedAtMs: pendingRead.startedAtMs,
              priorCachedAt: account.subscriptionUsageCachedAt ?? undefined,
              forceRefresh: request.forceRefresh,
            }),
          }
        : undefined,
      retryAfterMs:
        !result.ok && result.error instanceof AntigravityCloudCodeForbiddenError
          ? antigravityQuotaRetryAfterMs()
          : undefined,
    });
    const cache = modelProviderAccounts.subscriptionUsageCache;
    // Reset, rebinding and terminal refresh failures revoke the attempt.
    // Same-grant token renewal leaves it intact.
    const publish = set(writeDb$)
      .update(modelProviderAccounts)
      .set({
        ...update,
        planType: boundedText(snapshot?.planType, PLAN_TYPE_MAX_LENGTH),
        ...(snapshot?.subscriptionUsage
          ? persistedResetColumns(snapshot, nowMs)
          : {}),
      })
      .where(
        and(
          connectedPersonalAccounts(request, account.id),
          eq(modelProviderAccounts.type, account.type),
          eq(modelProviderAccounts.needsReconnect, false),
          sql`${cache}->'pendingRead'->>'id' = ${pendingRead.id}`,
          sql`${nowDateSql()} < ${timestampWithoutTimeZone(new Date(pendingRead.expiresAtMs))}::timestamp`,
        ),
      );
    const run = get(runSubscriptionQuery$);
    // Only an exact-ID read can use the committed row as its entire response.
    if (request.accountId !== undefined) {
      const [row] = await run(publish.returning(), signal);
      signal.throwIfAborted();
      return row;
    }
    await run(publish, signal);
    signal.throwIfAborted();
    return undefined;
  },
);

function logRefreshProviderError(account: AccountRow, error: unknown): void {
  const providerFields = {
    modelProviderAccountId: account.id,
    orgId: account.orgId,
    providerType: account.type,
    userId: account.userId,
  };
  if (isCodexUsageRequestError(error) && error.status === 503) {
    L.info("codex usage unavailable upstream", {
      status: error.status,
      ...providerFields,
    });
    return;
  }
  L.warn("failed to refresh personal model provider subscription usage", {
    error,
    ...(error instanceof AntigravityCloudCodeForbiddenError
      ? error.logFields
      : {}),
    ...providerFields,
  });
}

const refreshDueSubscriptions$ = command(
  async (
    { set },
    args: {
      readonly request: SubscriptionRequest;
      readonly due: ReadonlyMap<string, AccountRow>;
      readonly startedAtMs: number;
    },
    signal: AbortSignal,
  ) => {
    const { request, due, startedAtMs } = args;
    const candidates = Array.from(due.values()).filter((account) => {
      return !readInProgress(account, startedAtMs);
    });
    const pendingRead: PendingRead = {
      id: randomUUID(),
      startedAtMs,
      expiresAtMs: startedAtMs + READ_TIMEOUT_MS,
    };
    const started = candidates.length
      ? await set(
          startSubscriptionReads$,
          { request, candidates, pendingRead },
          signal,
        )
      : null;
    if (started && now() < pendingRead.expiresAtMs) {
      // Publish independently, so other requests can reuse early results.
      const reads: Promise<AccountRow | undefined>[] = [];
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
              request,
              pendingRead,
              credentials,
              featureSwitchContext: started.featureSwitchContext,
            },
            signal,
          ),
        );
      }
      const [detail] = await joinAll(reads);
      signal.throwIfAborted();
      if (detail) {
        return [storedSubscription(detail)];
      }
    }

    // A list can change membership or selection during I/O. Read the whole
    // requested scope together, even if it started with just one account.
    // Only attempts due at admission can make this request wait.
    let rows = await set(readSubscriptionAccounts$, request, signal);
    for (const wait of OBSERVATION_DELAYS_MS) {
      const nowMs = now();
      const waiting = rows.some((account) => {
        return (
          subscriptionReadStatus(account, due.get(account.id), nowMs) ===
          "pending"
        );
      });
      if (!waiting) {
        break;
      }
      await delay(wait, { signal });
      rows = await set(readSubscriptionAccounts$, request, signal);
    }
    return rows.map(storedSubscription);
  },
);

export const refreshPersonalModelProviderSubscriptionUsage$ = command(
  async (
    { set },
    request: SubscriptionRequest,
    signal: AbortSignal,
  ): Promise<ModelProviderListResponse> => {
    const rows = await set(readSubscriptionAccounts$, request, signal);
    const initial = rows.map(storedSubscription);
    const startedAtMs = now();
    const due = new Map<string, AccountRow>();
    for (const subscription of initial) {
      if (
        subscriptionUsageDue(subscription, startedAtMs, request.forceRefresh)
      ) {
        due.set(subscription.account.id, subscription.account);
      }
    }
    const current = due.size
      ? await set(
          refreshDueSubscriptions$,
          { request, due, startedAtMs },
          signal,
        )
      : initial;

    const nowMs = now();
    return {
      modelProviders: current.map((subscription) => {
        const { account } = subscription;
        const status = subscriptionReadStatus(
          account,
          due.get(account.id),
          nowMs,
        );
        return subscriptionResponse(
          subscription,
          status === "available",
          nowMs,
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
