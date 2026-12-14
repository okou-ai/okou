import { randomUUID } from "node:crypto";
import type {
  RunnerSubscriptionUsageClaimRequest,
  RunnerSubscriptionUsageClaimResponse,
  RunnerSubscriptionUsageCorroboratedBody,
  RunnerSubscriptionUsageCorroboratedWindow,
  RunnerSubscriptionUsagePublishRequest,
  RunnerSubscriptionUsagePublishResponse,
} from "@okouai/api-contracts/contracts/runners";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  modelProviderAccounts,
  modelProviderAccountSecrets,
} from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq, inArray, isNull, sql } from "drizzle-orm";

import { now, nowDateSql, timestampWithoutTimeZone } from "../../lib/time";
import { writeDb$, type Db } from "../external/db";
import { invalidateCodexResetCreditExpiry } from "./codex-reset-credit-expiry.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  nextSubscriptionUsageCheckAtMs,
  storedSubscription,
  subscriptionCacheUpdate,
  subscriptionUsageDue,
  usageAuthRetryAfterMs,
} from "./subscription-usage-cache";
import {
  codexResetWindow,
  codexUsageFromWindows,
  codexWindowPeriod,
  providerUsageWindow,
} from "./subscription-usage-windows";

const CODEX_PROVIDER_TYPE = "codex-oauth-token";
const CODEX_REQUIRED_SECRETS = [
  "CHATGPT_ACCESS_TOKEN",
  "CHATGPT_ACCOUNT_ID",
] as const;

const SANDBOX_READ_LEASE_MS = 30_000;
const SANDBOX_COLLECT_TIMEOUT_MS = 20_000;
const FAILED_PUBLISH_RETRY_DELAY_MS = 60_000;
const MIN_NEXT_CHECK_DELAY_MS = 1000;
const MAX_RFC3339_EPOCH_SECONDS = 253_402_300_799;

type AccountRow = typeof modelProviderAccounts.$inferSelect;
type PublishReason = RunnerSubscriptionUsagePublishResponse["reason"];

interface ActiveRunScope {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly status: string | null;
  readonly modelProvider: string | null;
  readonly modelProviderId: string | null;
  readonly modelProviderCredentialScope: string | null;
}

interface AccountGrantState {
  readonly account: AccountRow;
  readonly hasRequiredSecrets: boolean;
}

async function loadRunScope(
  db: Db,
  runId: string,
  signal: AbortSignal,
): Promise<ActiveRunScope | undefined> {
  const [row] = await db
    .select({
      runId: activeAgentRuns.runId,
      orgId: activeAgentRuns.orgId,
      userId: activeAgentRuns.userId,
      status: activeAgentRuns.status,
      modelProvider: activeAgentRuns.modelProvider,
      modelProviderId: activeAgentRuns.modelProviderId,
      modelProviderCredentialScope:
        activeAgentRuns.modelProviderCredentialScope,
    })
    .from(activeAgentRuns)
    .where(eq(activeAgentRuns.runId, runId))
    .limit(1);
  signal.throwIfAborted();
  return row;
}

async function loadCodexAccountGrantState(
  db: Db,
  scope: {
    readonly orgId: string;
    readonly userId: string;
    readonly accountId: string;
  },
  signal: AbortSignal,
): Promise<AccountGrantState | undefined> {
  // Verify concrete account ownership and DB grant presence without
  // decrypting secrets or triggering OAuth refresh on the claim hot path.
  const rows = await db
    .select({
      account: modelProviderAccounts,
      secretName: modelProviderAccountSecrets.name,
    })
    .from(modelProviderAccounts)
    .leftJoin(
      modelProviderAccountSecrets,
      and(
        eq(
          modelProviderAccountSecrets.modelProviderAccountId,
          modelProviderAccounts.id,
        ),
        inArray(modelProviderAccountSecrets.name, [...CODEX_REQUIRED_SECRETS]),
      ),
    )
    .where(
      and(
        eq(modelProviderAccounts.id, scope.accountId),
        eq(modelProviderAccounts.orgId, scope.orgId),
        eq(modelProviderAccounts.userId, scope.userId),
        eq(modelProviderAccounts.type, CODEX_PROVIDER_TYPE),
        isNull(modelProviderAccounts.disconnectedAt),
      ),
    );
  signal.throwIfAborted();
  const first = rows[0];
  if (!first) {
    return undefined;
  }
  const secretNames = new Set(
    rows
      .map((row) => {
        return row.secretName;
      })
      .filter((name): name is string => {
        return name !== null;
      }),
  );
  return {
    account: first.account,
    hasRequiredSecrets: CODEX_REQUIRED_SECRETS.every((name) => {
      return secretNames.has(name);
    }),
  };
}

function clampNextCheckAtMs(
  candidateMs: number,
  nowMs: number,
  minDelayMs = MIN_NEXT_CHECK_DELAY_MS,
): number {
  return Math.max(Math.trunc(candidateMs), nowMs + minDelayMs);
}

function checkGrantEligibility(
  grantState: AccountGrantState | undefined,
): RunnerSubscriptionUsageClaimResponse | null {
  if (!grantState) {
    return { action: "stop", reason: "account_unavailable" };
  }
  if (grantState.account.needsReconnect) {
    return { action: "stop", reason: "needs_reconnect" };
  }
  if (!grantState.hasRequiredSecrets) {
    return { action: "stop", reason: "credentials_unavailable" };
  }
  return null;
}

function classifyExistingClaimSkip(
  account: AccountRow,
  nowMs: number,
): RunnerSubscriptionUsageClaimResponse | null {
  const stored = storedSubscription(account);
  const pendingExpiresAtMs =
    account.subscriptionUsageCache?.pendingRead?.expiresAtMs;
  if (pendingExpiresAtMs !== undefined && pendingExpiresAtMs > nowMs) {
    return {
      action: "skip",
      reason: "in_progress",
      nextCheckAtMs: clampNextCheckAtMs(pendingExpiresAtMs, nowMs),
    };
  }
  const retryAfterMs = stored.snapshot?.usageRetryAfterMs;
  if (retryAfterMs !== undefined && retryAfterMs > nowMs) {
    return {
      action: "skip",
      reason: "cooldown",
      nextCheckAtMs: clampNextCheckAtMs(retryAfterMs, nowMs),
    };
  }
  if (!subscriptionUsageDue(stored, nowMs, false)) {
    return {
      action: "skip",
      reason: "fresh",
      nextCheckAtMs: clampNextCheckAtMs(
        nextSubscriptionUsageCheckAtMs(stored, nowMs),
        nowMs,
      ),
    };
  }
  return null;
}

export const claimRunnerSubscriptionUsage$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly body: RunnerSubscriptionUsageClaimRequest;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsageClaimResponse> => {
    const db = set(writeDb$);
    const run = await loadRunScope(db, args.runId, signal);
    if (!run || run.status !== "running") {
      return { action: "stop", reason: "run_inactive" };
    }
    if (
      run.modelProvider !== CODEX_PROVIDER_TYPE ||
      run.modelProviderCredentialScope !== "member"
    ) {
      return { action: "stop", reason: "provider_mismatch" };
    }
    if (run.modelProviderId !== args.body.accountId) {
      return { action: "stop", reason: "account_mismatch" };
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(run.orgId, run.userId),
    );
    signal.throwIfAborted();
    if (
      !isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        featureSwitchContext,
      )
    ) {
      return { action: "stop", reason: "feature_disabled" };
    }

    const scope = {
      orgId: run.orgId,
      userId: run.userId,
      accountId: args.body.accountId,
    };
    const grantState = await loadCodexAccountGrantState(db, scope, signal);
    const ineligible = checkGrantEligibility(grantState);
    if (ineligible || !grantState) {
      return ineligible ?? { action: "stop", reason: "account_unavailable" };
    }

    const nowMs = now();
    const skip = classifyExistingClaimSkip(grantState.account, nowMs);
    if (skip) {
      return skip;
    }

    const pendingRead = {
      id: randomUUID(),
      startedAtMs: nowMs,
      expiresAtMs: nowMs + SANDBOX_READ_LEASE_MS,
    };
    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
    const claimed = await db
      .update(modelProviderAccounts)
      .set({
        subscriptionUsageCache: sql`coalesce(${cache}, '{}'::jsonb) || ${sql.param({ pendingRead }, cache)}::jsonb`,
      })
      .where(
        and(
          eq(modelProviderAccounts.id, grantState.account.id),
          eq(modelProviderAccounts.orgId, run.orgId),
          eq(modelProviderAccounts.userId, run.userId),
          eq(modelProviderAccounts.type, CODEX_PROVIDER_TYPE),
          isNull(modelProviderAccounts.disconnectedAt),
          eq(modelProviderAccounts.needsReconnect, false),
          grantState.account.subscriptionUsageCache
            ? eq(cache, grantState.account.subscriptionUsageCache)
            : isNull(cache),
          grantState.account.subscriptionUsageCachedAt
            ? eq(cachedAt, grantState.account.subscriptionUsageCachedAt)
            : isNull(cachedAt),
        ),
      )
      .returning({ id: modelProviderAccounts.id });
    signal.throwIfAborted();

    if (claimed.length === 1) {
      return {
        action: "collect",
        readId: pendingRead.id,
        timeoutMs: SANDBOX_COLLECT_TIMEOUT_MS,
        expiresAtMs: pendingRead.expiresAtMs,
      };
    }

    // Re-read once after losing the CAS race so the runner receives the winning
    // claim's deadline or terminal stop state.
    const latest = await loadCodexAccountGrantState(db, scope, signal);
    const latestIneligible = checkGrantEligibility(latest);
    if (latestIneligible || !latest) {
      return (
        latestIneligible ?? { action: "stop", reason: "account_unavailable" }
      );
    }
    const latestNowMs = now();
    return (
      classifyExistingClaimSkip(latest.account, latestNowMs) ?? {
        action: "skip",
        reason: "in_progress",
        nextCheckAtMs: latestNowMs + SANDBOX_READ_LEASE_MS,
      }
    );
  },
);

function parseHostWindow(
  raw: RunnerSubscriptionUsageCorroboratedWindow | null | undefined,
  observedAtMs: number,
): SubscriptionUsageWindowMetadata | null {
  if (!raw) {
    return null;
  }
  let resetAt: Date | null = null;
  if (
    raw.resetAtEpochSeconds !== null &&
    raw.resetAtEpochSeconds !== undefined &&
    raw.resetAtEpochSeconds <= MAX_RFC3339_EPOCH_SECONDS
  ) {
    resetAt = new Date(raw.resetAtEpochSeconds * 1000);
  } else if (
    raw.resetAfterSeconds !== null &&
    raw.resetAfterSeconds !== undefined
  ) {
    const resetMs = observedAtMs + raw.resetAfterSeconds * 1000;
    if (resetMs <= MAX_RFC3339_EPOCH_SECONDS * 1000) {
      resetAt = new Date(resetMs);
    }
  }
  return providerUsageWindow({
    usedPercent: raw.usedPercent,
    resetAt,
    windowSeconds: raw.limitWindowSeconds,
  });
}

function buildHostObservedSnapshot(
  hostBody: RunnerSubscriptionUsageCorroboratedBody,
  observedAtMs: number,
  nowMs: number,
): {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly usage: SubscriptionUsageMetadata | null;
  readonly resetCreditsCount: number | null;
} {
  const primary = parseHostWindow(hostBody.primaryWindow, observedAtMs);
  const secondary = parseHostWindow(hostBody.secondaryWindow, observedAtMs);
  const usage = codexUsageFromWindows(primary, secondary, nowMs);
  const trimmedPlan = hostBody.planType?.trim();
  const planType =
    trimmedPlan && trimmedPlan.toLowerCase() !== "unknown" ? trimmedPlan : null;
  const credits = hostBody.credits ?? null;
  const resetCreditsCount = hostBody.resetCreditsAvailableCount ?? null;
  const resetWindow = codexResetWindow(
    usage?.fiveHour ?? null,
    usage?.weekly ?? null,
  );
  return {
    snapshot: {
      planType,
      ...(resetWindow
        ? {
            subscriptionResetPeriod: codexWindowPeriod(
              resetWindow.windowSeconds,
            ),
            subscriptionNextResetAt: resetWindow.resetAt?.toISOString() ?? null,
          }
        : {}),
      subscriptionCredits: credits
        ? { balance: credits.balance, unlimited: credits.unlimited }
        : null,
      subscriptionResetCredits: resetCreditsCount,
    },
    usage,
    resetCreditsCount,
  };
}

async function stripPendingRead(
  db: Db,
  args: {
    readonly orgId?: string;
    readonly userId?: string;
    readonly accountId: string;
    readonly readId: string;
  },
  signal: AbortSignal,
): Promise<AccountRow | undefined> {
  const cache = modelProviderAccounts.subscriptionUsageCache;
  const [updated] = await db
    .update(modelProviderAccounts)
    .set({
      subscriptionUsageCache: sql`CASE WHEN ${cache} IS NULL THEN NULL ELSE nullif(${cache} - 'pendingRead', '{}'::jsonb) END`,
    })
    .where(
      and(
        eq(modelProviderAccounts.id, args.accountId),
        ...(args.orgId !== undefined
          ? [eq(modelProviderAccounts.orgId, args.orgId)]
          : []),
        ...(args.userId !== undefined
          ? [eq(modelProviderAccounts.userId, args.userId)]
          : []),
        eq(modelProviderAccounts.type, CODEX_PROVIDER_TYPE),
        isNull(modelProviderAccounts.disconnectedAt),
        sql`${cache}->'pendingRead'->>'id' = ${args.readId}`,
      ),
    )
    .returning();
  signal.throwIfAborted();
  return updated;
}

async function commitOwnedReadUpdate(
  db: Db,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly accountId: string;
    readonly readId: string;
    readonly expiresAtMs: number;
    readonly update: Record<string, unknown>;
  },
  signal: AbortSignal,
): Promise<AccountRow | undefined> {
  const cache = modelProviderAccounts.subscriptionUsageCache;
  const [updated] = await db
    .update(modelProviderAccounts)
    .set(args.update)
    .where(
      and(
        eq(modelProviderAccounts.id, args.accountId),
        eq(modelProviderAccounts.orgId, args.orgId),
        eq(modelProviderAccounts.userId, args.userId),
        eq(modelProviderAccounts.type, CODEX_PROVIDER_TYPE),
        isNull(modelProviderAccounts.disconnectedAt),
        eq(modelProviderAccounts.needsReconnect, false),
        sql`${cache}->'pendingRead'->>'id' = ${args.readId}`,
        sql`${nowDateSql()} < ${timestampWithoutTimeZone(new Date(args.expiresAtMs))}::timestamp`,
      ),
    )
    .returning();
  signal.throwIfAborted();
  return updated;
}

function nextCheckFromAccount(
  account: AccountRow,
  nowMs: number,
  minDelayMs = MIN_NEXT_CHECK_DELAY_MS,
): number {
  return clampNextCheckAtMs(
    nextSubscriptionUsageCheckAtMs(storedSubscription(account), nowMs),
    nowMs,
    minDelayMs,
  );
}

function classifyPublishFailure(
  outcome: RunnerSubscriptionUsagePublishRequest["outcome"],
  hostObservation: RunnerSubscriptionUsagePublishRequest["hostObservation"],
): PublishReason | null {
  // Only a trusted MITM HTTP 401 observation triggers 60m cooldown and clears
  // tokenExpiresAt; failed attempts without host 401 only release the lease.
  if (hostObservation?.httpStatus === 401) {
    return "auth_rejected";
  }
  if (outcome === "failed") {
    return "failed";
  }
  if (hostObservation?.httpStatus !== 200 || !hostObservation.body) {
    return "missing_observation";
  }
  return null;
}

async function commitOwnedPublish(
  db: Db,
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly account: AccountRow;
    readonly readId: string;
    readonly pendingRead: {
      readonly startedAtMs: number;
      readonly expiresAtMs: number;
    };
    readonly outcome: RunnerSubscriptionUsagePublishRequest["outcome"];
    readonly hostObservation: RunnerSubscriptionUsagePublishRequest["hostObservation"];
    readonly nowMs: number;
  },
  signal: AbortSignal,
): Promise<RunnerSubscriptionUsagePublishResponse> {
  const {
    orgId,
    userId,
    account,
    readId,
    pendingRead,
    outcome,
    hostObservation,
    nowMs,
  } = args;
  const retryLaterMs = nowMs + FAILED_PUBLISH_RETRY_DELAY_MS;
  const failureReason = classifyPublishFailure(outcome, hostObservation);
  const authRejected = failureReason === "auth_rejected";
  const observed =
    failureReason === null && hostObservation?.body
      ? buildHostObservedSnapshot(
          hostObservation.body,
          hostObservation.observedAtMs,
          nowMs,
        )
      : null;

  const cacheUpdate = subscriptionCacheUpdate({
    account,
    readId,
    nowMs,
    observed: observed
      ? {
          snapshot: observed.snapshot,
          usage: observed.usage,
          startedAtMs: pendingRead.startedAtMs,
        }
      : undefined,
    usageRetryAfterMs: authRejected ? usageAuthRetryAfterMs(nowMs) : undefined,
  });
  const updated = await commitOwnedReadUpdate(
    db,
    {
      orgId,
      userId,
      accountId: account.id,
      readId,
      expiresAtMs: pendingRead.expiresAtMs,
      update: authRejected
        ? { ...cacheUpdate, tokenExpiresAt: null }
        : cacheUpdate,
    },
    signal,
  );
  if (!updated) {
    return { reason: "claim_not_owned", nextCheckAtMs: retryLaterMs };
  }
  if (observed?.resetCreditsCount === 0) {
    invalidateCodexResetCreditExpiry(
      { orgId, userId },
      { binding: account.id },
    );
  }
  const advancedQuotaFreshness =
    observed !== null &&
    (cacheUpdate.subscriptionUsageCachedAt?.getTime() ?? null) !==
      (account.subscriptionUsageCachedAt?.getTime() ?? null);
  return {
    reason: failureReason ?? "published",
    nextCheckAtMs: nextCheckFromAccount(
      updated,
      nowMs,
      authRejected || advancedQuotaFreshness
        ? MIN_NEXT_CHECK_DELAY_MS
        : FAILED_PUBLISH_RETRY_DELAY_MS,
    ),
  };
}

export const publishRunnerSubscriptionUsage$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly body: RunnerSubscriptionUsagePublishRequest;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const db = set(writeDb$);
    const nowMs = now();
    const retryLaterMs = nowMs + FAILED_PUBLISH_RETRY_DELAY_MS;
    const { readId, accountId, outcome, hostObservation } = args.body;
    const run = await loadRunScope(db, args.runId, signal);

    // Completed/failed/cancelled runs are removed from active_agent_runs.
    // Release the exact server-issued readId claim (never publish snapshot data
    // or set a cooldown) so post-run reads resume immediately.
    if (!run) {
      const updated = await stripPendingRead(db, { accountId, readId }, signal);
      if (outcome === "cancelled" && updated) {
        return {
          reason: "cancelled",
          nextCheckAtMs: nextCheckFromAccount(updated, nowMs),
        };
      }
      return { reason: "run_inactive", nextCheckAtMs: retryLaterMs };
    }

    if (
      run.modelProvider !== CODEX_PROVIDER_TYPE ||
      run.modelProviderCredentialScope !== "member" ||
      run.modelProviderId !== accountId
    ) {
      return { reason: "run_inactive", nextCheckAtMs: retryLaterMs };
    }

    const leaseScope = {
      orgId: run.orgId,
      userId: run.userId,
      accountId,
      readId,
    };

    // Cancellation releases the exact readId claim even if the Run just
    // transitioned to terminal or the feature switch was turned off mid-flight,
    // without setting a cooldown or launching an EphemeralTask.
    if (outcome === "cancelled") {
      const updated = await stripPendingRead(db, leaseScope, signal);
      return updated
        ? {
            reason: "cancelled",
            nextCheckAtMs: nextCheckFromAccount(updated, nowMs),
          }
        : { reason: "claim_not_owned", nextCheckAtMs: retryLaterMs };
    }

    if (run.status !== "running") {
      await stripPendingRead(db, leaseScope, signal);
      return { reason: "run_inactive", nextCheckAtMs: retryLaterMs };
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(run.orgId, run.userId),
    );
    signal.throwIfAborted();
    if (
      !isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        featureSwitchContext,
      )
    ) {
      await stripPendingRead(db, leaseScope, signal);
      return { reason: "feature_disabled", nextCheckAtMs: retryLaterMs };
    }

    const grantState = await loadCodexAccountGrantState(
      db,
      { orgId: run.orgId, userId: run.userId, accountId },
      signal,
    );
    if (!grantState || grantState.account.needsReconnect) {
      return { reason: "account_unavailable", nextCheckAtMs: retryLaterMs };
    }

    const { account } = grantState;
    const pendingRead = account.subscriptionUsageCache?.pendingRead;
    if (
      !pendingRead ||
      pendingRead.id !== readId ||
      pendingRead.expiresAtMs <= nowMs
    ) {
      return {
        reason: "claim_not_owned",
        nextCheckAtMs: nextCheckFromAccount(account, nowMs),
      };
    }

    return await commitOwnedPublish(
      db,
      {
        orgId: run.orgId,
        userId: run.userId,
        account,
        readId,
        pendingRead,
        outcome,
        hostObservation,
        nowMs,
      },
      signal,
    );
  },
);
