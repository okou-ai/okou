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

import { logger } from "../../lib/log";
import { singleton } from "../../lib/singleton";
import { now, nowDateSql, timestampWithoutTimeZone } from "../../lib/time";
import { writeDb$ } from "../external/db";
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
  codexWindowPeriod,
  FIVE_HOUR_SECONDS,
  providerUsageWindow,
  selectLiveWindow,
  WEEK_SECONDS,
} from "./subscription-usage-windows";

const L = logger("runner-subscription-usage.service");

const CODEX_PROVIDER_TYPE = "codex-oauth-token";
const CODEX_REQUIRED_SECRETS = [
  "CHATGPT_ACCESS_TOKEN",
  "CHATGPT_ACCOUNT_ID",
] as const;

const SANDBOX_READ_LEASE_MS = 30_000;
const SANDBOX_COLLECT_TIMEOUT_MS = 20_000;
const FAILED_PUBLISH_RETRY_DELAY_MS = 60_000;
const MIN_NEXT_CHECK_DELAY_MS = 1000;
const TELEMETRY_WINDOW_MS = 60_000;
const MAX_RFC3339_EPOCH_SECONDS = 253_402_300_799;

type AccountRow = typeof modelProviderAccounts.$inferSelect;

const telemetry = singleton(() => {
  return {
    since: now(),
    counts: {
      claimCollect: 0,
      claimSkipFresh: 0,
      claimSkipCooldown: 0,
      claimSkipInProgress: 0,
      claimStop: 0,
      publishVerified: 0,
      publishCancelled: 0,
      publishAuthRejected: 0,
      publishMissingObservation: 0,
      publishFailed: 0,
      publishClaimNotOwned: 0,
    },
  };
});

type TelemetryCounter = keyof ReturnType<typeof telemetry>["counts"];

function recordTelemetry(counter: TelemetryCounter): void {
  const bucket = telemetry();
  bucket.counts[counter] = Math.min(
    Number.MAX_SAFE_INTEGER,
    bucket.counts[counter] + 1,
  );
  const currentMs = now();
  if (currentMs - bucket.since >= TELEMETRY_WINDOW_MS) {
    // Bounded per-instance aggregate counts only; never log account IDs, run
    // IDs, credentials, or raw upstream responses.
    L.debug("runner sandbox subscription usage summary", {
      windowMs: currentMs - bucket.since,
      ...bucket.counts,
    });
    telemetry.reset();
  }
}

interface ActiveRunScope {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly status: string | null;
  readonly modelProvider: string | null;
  readonly modelProviderId: string | null;
  readonly modelProviderCredentialScope: string | null;
}

const loadRunScope$ = command(
  async (
    { set },
    runId: string,
    signal: AbortSignal,
  ): Promise<ActiveRunScope | undefined> => {
    const db = set(writeDb$);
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
  },
);

interface AccountGrantState {
  readonly account: AccountRow;
  readonly hasRequiredSecrets: boolean;
}

const loadCodexAccountGrantState$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
    },
    signal: AbortSignal,
  ): Promise<AccountGrantState | undefined> => {
    const db = set(writeDb$);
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
          inArray(modelProviderAccountSecrets.name, [
            ...CODEX_REQUIRED_SECRETS,
          ]),
        ),
      )
      .where(
        and(
          eq(modelProviderAccounts.id, args.accountId),
          eq(modelProviderAccounts.orgId, args.orgId),
          eq(modelProviderAccounts.userId, args.userId),
          eq(modelProviderAccounts.type, CODEX_PROVIDER_TYPE),
          isNull(modelProviderAccounts.disconnectedAt),
        ),
      );
    signal.throwIfAborted();
    const first = rows[0];
    if (!first) {
      return undefined;
    }
    const secretNames = new Set<string>();
    for (const row of rows) {
      if (row.secretName) {
        secretNames.add(row.secretName);
      }
    }
    return {
      account: first.account,
      hasRequiredSecrets: CODEX_REQUIRED_SECRETS.every((name) => {
        return secretNames.has(name);
      }),
    };
  },
);

function clampNextCheckAtMs(
  candidateMs: number,
  nowMs: number,
  minDelayMs = MIN_NEXT_CHECK_DELAY_MS,
): number {
  return Math.max(Math.trunc(candidateMs), nowMs + minDelayMs);
}

function classifyExistingClaimSkip(
  account: AccountRow,
  nowMs: number,
): RunnerSubscriptionUsageClaimResponse | null {
  const stored = storedSubscription(account);
  const pendingExpiresAtMs =
    account.subscriptionUsageCache?.pendingRead?.expiresAtMs;
  if (pendingExpiresAtMs !== undefined && pendingExpiresAtMs > nowMs) {
    recordTelemetry("claimSkipInProgress");
    return {
      action: "skip",
      reason: "in_progress",
      nextCheckAtMs: clampNextCheckAtMs(pendingExpiresAtMs, nowMs),
    };
  }
  const retryAfterMs = stored.snapshot?.usageRetryAfterMs;
  if (retryAfterMs !== undefined && retryAfterMs > nowMs) {
    recordTelemetry("claimSkipCooldown");
    return {
      action: "skip",
      reason: "cooldown",
      nextCheckAtMs: clampNextCheckAtMs(retryAfterMs, nowMs),
    };
  }
  if (!subscriptionUsageDue(stored, nowMs, false)) {
    recordTelemetry("claimSkipFresh");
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

function stopClaim(
  reason: Extract<
    RunnerSubscriptionUsageClaimResponse,
    { readonly action: "stop" }
  >["reason"],
): RunnerSubscriptionUsageClaimResponse {
  recordTelemetry("claimStop");
  return { action: "stop", reason };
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
    const run = await set(loadRunScope$, args.runId, signal);
    if (!run || run.status !== "running") {
      return stopClaim("run_inactive");
    }
    if (
      run.modelProvider !== CODEX_PROVIDER_TYPE ||
      run.modelProviderCredentialScope !== "member"
    ) {
      return stopClaim("provider_mismatch");
    }
    if (run.modelProviderId !== args.body.accountId) {
      return stopClaim("account_mismatch");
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
      return stopClaim("feature_disabled");
    }

    const grantState = await set(
      loadCodexAccountGrantState$,
      {
        orgId: run.orgId,
        userId: run.userId,
        accountId: args.body.accountId,
      },
      signal,
    );
    if (!grantState) {
      return stopClaim("account_unavailable");
    }
    if (grantState.account.needsReconnect) {
      return stopClaim("needs_reconnect");
    }
    if (!grantState.hasRequiredSecrets) {
      return stopClaim("credentials_unavailable");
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
    const db = set(writeDb$);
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
      recordTelemetry("claimCollect");
      return {
        action: "collect",
        readId: pendingRead.id,
        providerType: CODEX_PROVIDER_TYPE,
        excludeResetCreditDetails: true,
        timeoutMs: SANDBOX_COLLECT_TIMEOUT_MS,
        expiresAtMs: pendingRead.expiresAtMs,
      };
    }

    // Re-read once after losing the CAS race so the runner receives the winning
    // claim's deadline or terminal stop state.
    const latest = await set(
      loadCodexAccountGrantState$,
      {
        orgId: run.orgId,
        userId: run.userId,
        accountId: args.body.accountId,
      },
      signal,
    );
    if (!latest) {
      return stopClaim("account_unavailable");
    }
    if (latest.account.needsReconnect) {
      return stopClaim("needs_reconnect");
    }
    if (!latest.hasRequiredSecrets) {
      return stopClaim("credentials_unavailable");
    }
    const latestNowMs = now();
    const latestSkip = classifyExistingClaimSkip(latest.account, latestNowMs);
    if (latestSkip) {
      return latestSkip;
    }
    recordTelemetry("claimSkipInProgress");
    return {
      action: "skip",
      reason: "in_progress",
      nextCheckAtMs: latestNowMs + SANDBOX_READ_LEASE_MS,
    };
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
    typeof raw.resetAtEpochSeconds === "number" &&
    Number.isFinite(raw.resetAtEpochSeconds) &&
    raw.resetAtEpochSeconds >= 0 &&
    raw.resetAtEpochSeconds <= MAX_RFC3339_EPOCH_SECONDS
  ) {
    resetAt = new Date(Math.trunc(raw.resetAtEpochSeconds) * 1000);
  } else if (
    typeof raw.resetAfterSeconds === "number" &&
    Number.isFinite(raw.resetAfterSeconds) &&
    raw.resetAfterSeconds >= 0
  ) {
    const resetMs = observedAtMs + Math.trunc(raw.resetAfterSeconds) * 1000;
    if (
      Number.isFinite(resetMs) &&
      resetMs <= MAX_RFC3339_EPOCH_SECONDS * 1000
    ) {
      resetAt = new Date(resetMs);
    }
  }
  return providerUsageWindow({
    usedPercent: raw.usedPercent,
    resetAt,
    windowSeconds: raw.limitWindowSeconds,
  });
}

function usageFromHostWindows(
  primary: SubscriptionUsageWindowMetadata | null,
  secondary: SubscriptionUsageWindowMetadata | null,
  nowMs: number,
): SubscriptionUsageMetadata | null {
  function forPeriod(
    seconds: number,
    positional: SubscriptionUsageWindowMetadata | null,
  ): SubscriptionUsageWindowMetadata | null {
    const candidates = [primary, secondary].filter(
      (window): window is SubscriptionUsageWindowMetadata => {
        return window !== null && window.windowSeconds === seconds;
      },
    );
    if (
      positional &&
      positional.windowSeconds !== FIVE_HOUR_SECONDS &&
      positional.windowSeconds !== WEEK_SECONDS
    ) {
      candidates.push(positional);
    }
    return selectLiveWindow(candidates, nowMs);
  }
  const fiveHour = forPeriod(FIVE_HOUR_SECONDS, primary);
  const weekly = forPeriod(WEEK_SECONDS, secondary);
  if (!fiveHour && !weekly) {
    return null;
  }
  return { fiveHour, weekly };
}

function normalizePlanType(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  if (!trimmed || trimmed.toLowerCase() === "unknown") {
    return null;
  }
  return trimmed;
}

function hasMeasuredQuotaWindows(
  usage: SubscriptionUsageMetadata | null,
): boolean {
  if (!usage) {
    return false;
  }
  const hasFiveHour =
    usage.fiveHour !== null &&
    (usage.fiveHour.usedPercent !== null ||
      usage.fiveHour.remainingPercent !== null);
  const hasWeekly =
    usage.weekly !== null &&
    (usage.weekly.usedPercent !== null ||
      usage.weekly.remainingPercent !== null);
  return hasFiveHour || hasWeekly;
}

interface HostObservedPublishInput {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly usage: SubscriptionUsageMetadata | null;
  readonly resetCreditsCount: number | null;
  readonly hasMeasuredQuota: boolean;
}

function buildHostObservedSnapshot(
  hostBody: RunnerSubscriptionUsageCorroboratedBody,
  observedAtMs: number,
  nowMs: number,
): HostObservedPublishInput {
  const primary = parseHostWindow(hostBody.primaryWindow, observedAtMs);
  const secondary = parseHostWindow(hostBody.secondaryWindow, observedAtMs);
  const usage = usageFromHostWindows(primary, secondary, nowMs);
  const planType = normalizePlanType(hostBody.planType);
  const credits = hostBody.credits ?? null;
  const resetCreditsCount = hostBody.resetCreditsAvailableCount ?? null;
  const resetWindow = codexResetWindow(
    usage?.fiveHour ?? null,
    usage?.weekly ?? null,
  );
  const snapshot: ModelProviderSubscriptionUsageCache = {
    planType,
    ...(resetWindow
      ? {
          subscriptionResetPeriod: codexWindowPeriod(resetWindow.windowSeconds),
          subscriptionNextResetAt: resetWindow.resetAt?.toISOString() ?? null,
        }
      : {}),
    subscriptionCredits: credits
      ? { balance: credits.balance, unlimited: credits.unlimited }
      : null,
    subscriptionResetCredits: resetCreditsCount,
  };
  return {
    snapshot,
    usage,
    resetCreditsCount,
    hasMeasuredQuota: hasMeasuredQuotaWindows(usage),
  };
}

const stripPendingReadForId$ = command(
  async (
    { set },
    args: {
      readonly orgId?: string;
      readonly userId?: string;
      readonly accountId: string;
      readonly readId: string;
    },
    signal: AbortSignal,
  ): Promise<AccountRow | undefined> => {
    const db = set(writeDb$);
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
  },
);

const commitOwnedReadUpdate$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
      readonly readId: string;
      readonly expiresAtMs: number;
      readonly update: Record<string, unknown>;
    },
    signal: AbortSignal,
  ): Promise<AccountRow | undefined> => {
    const db = set(writeDb$);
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
  },
);

const publishFailureOutcome$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly account: AccountRow;
      readonly readId: string;
      readonly expiresAtMs: number;
      readonly nowMs: number;
      readonly reason: RunnerSubscriptionUsagePublishResponse["reason"];
      readonly counter: TelemetryCounter;
      readonly authRejected?: boolean;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const retryAfter = args.authRejected
      ? usageAuthRetryAfterMs(args.nowMs)
      : undefined;
    const update = {
      ...subscriptionCacheUpdate({
        account: args.account,
        readId: args.readId,
        nowMs: args.nowMs,
        usageRetryAfterMs: retryAfter,
      }),
      ...(args.authRejected ? { tokenExpiresAt: null } : {}),
    };
    const updated = await set(
      commitOwnedReadUpdate$,
      {
        orgId: args.orgId,
        userId: args.userId,
        accountId: args.account.id,
        readId: args.readId,
        expiresAtMs: args.expiresAtMs,
        update,
      },
      signal,
    );
    if (!updated) {
      recordTelemetry("publishClaimNotOwned");
      return {
        published: false,
        reason: "claim_not_owned",
        nextCheckAtMs: args.nowMs + FAILED_PUBLISH_RETRY_DELAY_MS,
      };
    }
    recordTelemetry(args.counter);
    const nextCheckAtMs = args.authRejected
      ? clampNextCheckAtMs(
          nextSubscriptionUsageCheckAtMs(
            storedSubscription(updated),
            args.nowMs,
          ),
          args.nowMs,
        )
      : clampNextCheckAtMs(
          nextSubscriptionUsageCheckAtMs(
            storedSubscription(updated),
            args.nowMs,
          ),
          args.nowMs,
          FAILED_PUBLISH_RETRY_DELAY_MS,
        );
    return {
      published: false,
      reason: args.reason,
      nextCheckAtMs,
    };
  },
);

interface OwnedPublishContext {
  readonly orgId: string;
  readonly userId: string;
  readonly account: AccountRow;
  readonly readId: string;
  readonly startedAtMs: number;
  readonly expiresAtMs: number;
  readonly nowMs: number;
}

const handleCancelledPublish$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly accountId: string;
      readonly readId: string;
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const updated = await set(
      stripPendingReadForId$,
      {
        orgId: args.orgId,
        userId: args.userId,
        accountId: args.accountId,
        readId: args.readId,
      },
      signal,
    );
    if (!updated) {
      recordTelemetry("publishClaimNotOwned");
      return {
        published: false,
        reason: "claim_not_owned",
        nextCheckAtMs: args.nowMs + FAILED_PUBLISH_RETRY_DELAY_MS,
      };
    }
    recordTelemetry("publishCancelled");
    return {
      published: false,
      reason: "cancelled",
      nextCheckAtMs: clampNextCheckAtMs(
        nextSubscriptionUsageCheckAtMs(storedSubscription(updated), args.nowMs),
        args.nowMs,
      ),
    };
  },
);

const publishVerifiedSnapshot$ = command(
  async (
    { set },
    args: {
      readonly owned: OwnedPublishContext;
      readonly hostBody: RunnerSubscriptionUsageCorroboratedBody;
      readonly observedAtMs: number;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const { owned, hostBody, observedAtMs } = args;
    const observed = buildHostObservedSnapshot(
      hostBody,
      observedAtMs,
      owned.nowMs,
    );

    const update = subscriptionCacheUpdate({
      account: owned.account,
      readId: owned.readId,
      nowMs: owned.nowMs,
      observed: {
        snapshot: observed.snapshot,
        usage: observed.usage,
        startedAtMs: owned.startedAtMs,
        preserveLiveResetCreditExpiry: true,
      },
    });
    const updated = await set(
      commitOwnedReadUpdate$,
      {
        orgId: owned.orgId,
        userId: owned.userId,
        accountId: owned.account.id,
        readId: owned.readId,
        expiresAtMs: owned.expiresAtMs,
        update,
      },
      signal,
    );
    if (!updated) {
      recordTelemetry("publishClaimNotOwned");
      return {
        published: false,
        reason: "claim_not_owned",
        nextCheckAtMs: owned.nowMs + FAILED_PUBLISH_RETRY_DELAY_MS,
      };
    }
    if (observed.resetCreditsCount === 0) {
      invalidateCodexResetCreditExpiry(
        { orgId: owned.orgId, userId: owned.userId },
        { binding: owned.account.id },
      );
    }
    recordTelemetry("publishVerified");
    return {
      published: true,
      reason: "published",
      nextCheckAtMs: clampNextCheckAtMs(
        nextSubscriptionUsageCheckAtMs(
          storedSubscription(updated),
          owned.nowMs,
        ),
        owned.nowMs,
        observed.hasMeasuredQuota
          ? MIN_NEXT_CHECK_DELAY_MS
          : FAILED_PUBLISH_RETRY_DELAY_MS,
      ),
    };
  },
);

const publishCollectedOrFailedOutcome$ = command(
  async (
    { set },
    args: {
      readonly owned: OwnedPublishContext;
      readonly body: RunnerSubscriptionUsagePublishRequest;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const { owned, body } = args;
    const fail = (
      reason: RunnerSubscriptionUsagePublishResponse["reason"],
      counter: TelemetryCounter,
      authRejected?: boolean,
    ) => {
      return set(
        publishFailureOutcome$,
        {
          orgId: owned.orgId,
          userId: owned.userId,
          account: owned.account,
          readId: owned.readId,
          expiresAtMs: owned.expiresAtMs,
          nowMs: owned.nowMs,
          reason,
          counter,
          ...(authRejected ? { authRejected: true } : {}),
        },
        signal,
      );
    };

    // Only a trusted MITM HTTP 401 observation triggers 60m cooldown and clears
    // tokenExpiresAt; failed attempts without host 401 only release the lease.
    if (body.hostObservation?.httpStatus === 401) {
      return await fail("auth_rejected", "publishAuthRejected", true);
    }
    if (body.outcome === "failed") {
      return await fail("failed", "publishFailed");
    }
    if (
      body.hostObservation?.httpStatus !== 200 ||
      !body.hostObservation.body
    ) {
      return await fail("missing_observation", "publishMissingObservation");
    }
    return await set(
      publishVerifiedSnapshot$,
      {
        owned,
        hostBody: body.hostObservation.body,
        observedAtMs: body.hostObservation.observedAtMs,
      },
      signal,
    );
  },
);

const releaseLeaseAndRejectPublish$ = command(
  async (
    { set },
    args: {
      readonly orgId?: string;
      readonly userId?: string;
      readonly accountId: string;
      readonly readId: string;
      readonly reason: "run_inactive" | "feature_disabled";
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    // Strip the owned lease so post-run reads and rollback EphemeralTasks
    // resume immediately without waiting for the 30-second lease to expire.
    await set(
      stripPendingReadForId$,
      {
        ...(args.orgId !== undefined ? { orgId: args.orgId } : {}),
        ...(args.userId !== undefined ? { userId: args.userId } : {}),
        accountId: args.accountId,
        readId: args.readId,
      },
      signal,
    );
    return {
      published: false,
      reason: args.reason,
      nextCheckAtMs: args.nowMs + FAILED_PUBLISH_RETRY_DELAY_MS,
    };
  },
);

const handleDeletedRunPublish$ = command(
  async (
    { set },
    args: {
      readonly accountId: string;
      readonly readId: string;
      readonly outcome: RunnerSubscriptionUsagePublishRequest["outcome"];
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    // Completed/failed/cancelled runs are removed from active_agent_runs.
    // Release the exact server-issued readId claim (never publish snapshot data
    // or set a cooldown) so post-run reads resume immediately.
    if (args.outcome === "cancelled") {
      const updated = await set(
        stripPendingReadForId$,
        { accountId: args.accountId, readId: args.readId },
        signal,
      );
      if (updated) {
        recordTelemetry("publishCancelled");
        return {
          published: false,
          reason: "cancelled",
          nextCheckAtMs: clampNextCheckAtMs(
            nextSubscriptionUsageCheckAtMs(
              storedSubscription(updated),
              args.nowMs,
            ),
            args.nowMs,
          ),
        };
      }
      return {
        published: false,
        reason: "run_inactive",
        nextCheckAtMs: args.nowMs + FAILED_PUBLISH_RETRY_DELAY_MS,
      };
    }
    return await set(
      releaseLeaseAndRejectPublish$,
      {
        accountId: args.accountId,
        readId: args.readId,
        reason: "run_inactive",
        nowMs: args.nowMs,
      },
      signal,
    );
  },
);

export const publishRunnerSubscriptionUsage$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly body: RunnerSubscriptionUsagePublishRequest;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const nowMs = now();
    const { readId, accountId, outcome } = args.body;
    const run = await set(loadRunScope$, args.runId, signal);
    if (!run) {
      return await set(
        handleDeletedRunPublish$,
        { accountId, readId, outcome, nowMs },
        signal,
      );
    }
    if (
      run.modelProvider !== CODEX_PROVIDER_TYPE ||
      run.modelProviderCredentialScope !== "member" ||
      run.modelProviderId !== accountId
    ) {
      return {
        published: false,
        reason: "run_inactive",
        nextCheckAtMs: nowMs + FAILED_PUBLISH_RETRY_DELAY_MS,
      };
    }

    const leaseScope = {
      orgId: run.orgId,
      userId: run.userId,
      accountId,
      readId,
      nowMs,
    };

    // Cancellation releases the exact readId claim even if the Run just
    // transitioned to terminal or the feature switch was turned off mid-flight,
    // without setting a cooldown or launching an EphemeralTask.
    if (outcome === "cancelled") {
      return await set(handleCancelledPublish$, leaseScope, signal);
    }

    if (run.status !== "running") {
      return await set(
        releaseLeaseAndRejectPublish$,
        { ...leaseScope, reason: "run_inactive" },
        signal,
      );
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
      return await set(
        releaseLeaseAndRejectPublish$,
        { ...leaseScope, reason: "feature_disabled" },
        signal,
      );
    }

    const grantState = await set(
      loadCodexAccountGrantState$,
      {
        orgId: run.orgId,
        userId: run.userId,
        accountId,
      },
      signal,
    );
    if (!grantState || grantState.account.needsReconnect) {
      return {
        published: false,
        reason: "account_unavailable",
        nextCheckAtMs: nowMs + FAILED_PUBLISH_RETRY_DELAY_MS,
      };
    }

    const { account } = grantState;
    const pendingRead = account.subscriptionUsageCache?.pendingRead;
    if (
      !pendingRead ||
      pendingRead.id !== readId ||
      pendingRead.expiresAtMs <= nowMs
    ) {
      recordTelemetry("publishClaimNotOwned");
      return {
        published: false,
        reason: "claim_not_owned",
        nextCheckAtMs: clampNextCheckAtMs(
          nextSubscriptionUsageCheckAtMs(storedSubscription(account), nowMs),
          nowMs,
        ),
      };
    }

    return await set(
      publishCollectedOrFailedOutcome$,
      {
        owned: {
          orgId: run.orgId,
          userId: run.userId,
          account,
          readId,
          startedAtMs: pendingRead.startedAtMs,
          expiresAtMs: pendingRead.expiresAtMs,
          nowMs,
        },
        body: args.body,
      },
      signal,
    );
  },
);
