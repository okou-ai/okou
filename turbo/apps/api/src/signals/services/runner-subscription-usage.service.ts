import { randomUUID } from "node:crypto";
import type {
  RunnerSubscriptionUsageBody,
  RunnerSubscriptionUsagePublishRequest,
  RunnerSubscriptionUsagePublishResponse,
  RunnerSubscriptionUsageStatusResponse,
  RunnerSubscriptionUsageWindow,
} from "@okouai/api-contracts/contracts/runners";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq, isNull } from "drizzle-orm";

import { now } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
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
  codexUsageFromWindows,
  providerUsageWindow,
} from "./subscription-usage-windows";

const CODEX_PROVIDER_TYPE = "codex-oauth-token";
const RETRY_DELAY_MS = 60_000;
const MIN_NEXT_CHECK_DELAY_MS = 1000;
const MAX_OBSERVATION_AGE_MS = 5 * 60 * 1000;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;
const MAX_RFC3339_EPOCH_SECONDS = 253_402_300_799;

type AccountRow = typeof modelProviderAccounts.$inferSelect;

interface EligibleRunScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
}

function clampNextCheckAtMs(
  candidateMs: number,
  nowMs: number,
  minDelayMs = MIN_NEXT_CHECK_DELAY_MS,
): number {
  return Math.max(Math.trunc(candidateMs), nowMs + minDelayMs);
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

const loadEligibleRunScope$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly expectedAccountId?: string;
    },
    signal: AbortSignal,
  ): Promise<EligibleRunScope | undefined> => {
    const [run] = await get(db$)
      .select({
        orgId: activeAgentRuns.orgId,
        userId: activeAgentRuns.userId,
        status: activeAgentRuns.status,
        modelProvider: activeAgentRuns.modelProvider,
        modelProviderId: activeAgentRuns.modelProviderId,
        modelProviderCredentialScope:
          activeAgentRuns.modelProviderCredentialScope,
      })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.runId, args.runId))
      .limit(1);
    signal.throwIfAborted();
    if (
      !run ||
      run.status !== "running" ||
      run.modelProvider !== CODEX_PROVIDER_TYPE ||
      run.modelProviderCredentialScope !== "member" ||
      !run.modelProviderId
    ) {
      return undefined;
    }
    if (
      args.expectedAccountId !== undefined &&
      run.modelProviderId !== args.expectedAccountId
    ) {
      return undefined;
    }
    return {
      orgId: run.orgId,
      userId: run.userId,
      accountId: run.modelProviderId,
    };
  },
);

const loadConnectedCodexAccount$ = command(
  async (
    { get },
    scope: EligibleRunScope,
    signal: AbortSignal,
  ): Promise<AccountRow | undefined> => {
    const [account] = await get(db$)
      .select()
      .from(modelProviderAccounts)
      .where(
        and(
          eq(modelProviderAccounts.id, scope.accountId),
          eq(modelProviderAccounts.orgId, scope.orgId),
          eq(modelProviderAccounts.userId, scope.userId),
          eq(modelProviderAccounts.type, CODEX_PROVIDER_TYPE),
          isNull(modelProviderAccounts.disconnectedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return account;
  },
);

function parseHostWindow(
  raw: RunnerSubscriptionUsageWindow | undefined,
  observedAtMs: number,
): SubscriptionUsageWindowMetadata | null {
  if (!raw) {
    return null;
  }
  let resetAt: Date | null = null;
  if (
    raw.resetAtEpochSeconds !== undefined &&
    raw.resetAtEpochSeconds <= MAX_RFC3339_EPOCH_SECONDS
  ) {
    resetAt = new Date(raw.resetAtEpochSeconds * 1000);
  } else if (raw.resetAfterSeconds !== undefined) {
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
  hostBody: RunnerSubscriptionUsageBody,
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
  return {
    snapshot: {
      planType,
      subscriptionCredits: credits
        ? { balance: credits.balance, unlimited: credits.unlimited }
        : null,
      subscriptionResetCredits: resetCreditsCount,
    },
    usage,
    resetCreditsCount,
  };
}

function shouldIgnoreObservation(
  account: AccountRow,
  httpStatus: number,
  effectiveObservedAtMs: number,
  nowMs: number,
): boolean {
  const pendingExpiresAtMs =
    account.subscriptionUsageCache?.pendingRead?.expiresAtMs;
  if (pendingExpiresAtMs !== undefined && pendingExpiresAtMs > nowMs) {
    return true;
  }
  // Ignore observations captured before the latest account mutation
  // (reconnect, token rotation, Reset Credit invalidation, disconnect).
  if (effectiveObservedAtMs < account.updatedAt.getTime()) {
    return true;
  }
  const stored = storedSubscription(account);
  const latestObservedAtMs = Math.max(
    account.subscriptionUsageCachedAt?.getTime() ?? 0,
    stored.snapshot?.metadataObservedAtMs ?? 0,
  );
  if (latestObservedAtMs > 0 && effectiveObservedAtMs <= latestObservedAtMs) {
    return true;
  }
  return (
    httpStatus === 401 && (stored.snapshot?.usageRetryAfterMs ?? 0) > nowMs
  );
}

export const getRunnerSubscriptionUsageStatus$ = command(
  async (
    { get, set },
    args: { readonly runId: string },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsageStatusResponse> => {
    const scope = await set(
      loadEligibleRunScope$,
      { runId: args.runId },
      signal,
    );
    if (!scope) {
      return { action: "stop" };
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(scope.orgId, scope.userId),
    );
    signal.throwIfAborted();
    if (
      !isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        featureSwitchContext,
      )
    ) {
      return { action: "stop" };
    }

    const account = await set(loadConnectedCodexAccount$, scope, signal);
    if (!account || account.needsReconnect) {
      return { action: "stop" };
    }

    const nowMs = now();
    const stored = storedSubscription(account);
    const pendingExpiresAtMs =
      account.subscriptionUsageCache?.pendingRead?.expiresAtMs;
    if (
      (pendingExpiresAtMs !== undefined && pendingExpiresAtMs > nowMs) ||
      (stored.snapshot?.usageRetryAfterMs ?? 0) > nowMs ||
      !subscriptionUsageDue(stored, nowMs, false)
    ) {
      return {
        action: "skip",
        nextCheckAtMs: nextCheckFromAccount(account, nowMs),
      };
    }
    return { action: "collect" };
  },
);

type ParsedObservation =
  | { readonly kind: "auth_rejected"; readonly effectiveObservedAtMs: number }
  | {
      readonly kind: "success";
      readonly body: RunnerSubscriptionUsageBody;
      readonly effectiveObservedAtMs: number;
    };

function hasRecognizedWindowField(
  window: RunnerSubscriptionUsageWindow | undefined,
): boolean {
  return Boolean(
    window &&
    (window.usedPercent !== undefined ||
      window.resetAtEpochSeconds !== undefined ||
      window.resetAfterSeconds !== undefined),
  );
}

function hasRecognizedObservationField(
  body: RunnerSubscriptionUsageBody,
): boolean {
  const trimmedPlan = body.planType?.trim();
  const hasPlan = Boolean(
    trimmedPlan && trimmedPlan.toLowerCase() !== "unknown",
  );
  return (
    hasPlan ||
    hasRecognizedWindowField(body.primaryWindow) ||
    hasRecognizedWindowField(body.secondaryWindow) ||
    body.credits !== undefined ||
    body.resetCreditsAvailableCount !== undefined
  );
}

function parseObservationPayload(
  body: RunnerSubscriptionUsagePublishRequest,
  nowMs: number,
): ParsedObservation | null {
  const { observedAtMs, httpStatus, body: hostBody } = body;
  if (
    observedAtMs < nowMs - MAX_OBSERVATION_AGE_MS ||
    observedAtMs > nowMs + MAX_FUTURE_CLOCK_SKEW_MS
  ) {
    return null;
  }
  const effectiveObservedAtMs = Math.min(observedAtMs, nowMs);
  if (httpStatus === 401) {
    return { kind: "auth_rejected", effectiveObservedAtMs };
  }
  if (
    httpStatus === 200 &&
    hostBody !== undefined &&
    hasRecognizedObservationField(hostBody)
  ) {
    return { kind: "success", body: hostBody, effectiveObservedAtMs };
  }
  return null;
}

const commitObservedAccountUsage$ = command(
  async (
    { set },
    args: {
      readonly scope: EligibleRunScope;
      readonly account: AccountRow;
      readonly parsed: ParsedObservation;
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse | null> => {
    const { scope, account, parsed, nowMs } = args;
    const isAuthRejected = parsed.kind === "auth_rejected";
    const observed =
      parsed.kind === "success"
        ? buildHostObservedSnapshot(
            parsed.body,
            parsed.effectiveObservedAtMs,
            nowMs,
          )
        : null;
    const cacheUpdate = subscriptionCacheUpdate({
      account,
      readId: randomUUID(),
      nowMs,
      observed: observed
        ? {
            snapshot: observed.snapshot,
            usage: observed.usage,
            startedAtMs: parsed.effectiveObservedAtMs,
          }
        : undefined,
      usageRetryAfterMs: isAuthRejected
        ? usageAuthRetryAfterMs(nowMs)
        : undefined,
    });

    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
    const [updated] = await set(writeDb$)
      .update(modelProviderAccounts)
      .set(
        isAuthRejected ? { ...cacheUpdate, tokenExpiresAt: null } : cacheUpdate,
      )
      .where(
        and(
          eq(modelProviderAccounts.id, account.id),
          eq(modelProviderAccounts.orgId, scope.orgId),
          eq(modelProviderAccounts.userId, scope.userId),
          eq(modelProviderAccounts.type, CODEX_PROVIDER_TYPE),
          isNull(modelProviderAccounts.disconnectedAt),
          eq(modelProviderAccounts.needsReconnect, false),
          eq(modelProviderAccounts.updatedAt, account.updatedAt),
          account.subscriptionUsageCache
            ? eq(cache, account.subscriptionUsageCache)
            : isNull(cache),
          account.subscriptionUsageCachedAt
            ? eq(cachedAt, account.subscriptionUsageCachedAt)
            : isNull(cachedAt),
        ),
      )
      .returning();
    signal.throwIfAborted();
    if (!updated) {
      return null;
    }

    if (
      observed !== null &&
      (updated.subscriptionUsageCache?.subscriptionResetCredits ?? 0) <= 0
    ) {
      invalidateCodexResetCreditExpiry(
        { orgId: scope.orgId, userId: scope.userId },
        { binding: account.id },
      );
    }
    const advancedQuotaFreshness =
      observed !== null &&
      (cacheUpdate.subscriptionUsageCachedAt?.getTime() ?? null) !==
        (account.subscriptionUsageCachedAt?.getTime() ?? null);
    return {
      status: isAuthRejected ? "auth_rejected" : "published",
      nextCheckAtMs: nextCheckFromAccount(
        updated,
        nowMs,
        isAuthRejected || advancedQuotaFreshness
          ? MIN_NEXT_CHECK_DELAY_MS
          : RETRY_DELAY_MS,
      ),
    };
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
    const retryLaterMs = nowMs + RETRY_DELAY_MS;
    const parsed = parseObservationPayload(args.body, nowMs);
    if (!parsed) {
      return { status: "ignored", nextCheckAtMs: retryLaterMs };
    }

    const scope = await set(
      loadEligibleRunScope$,
      {
        runId: args.runId,
        expectedAccountId: args.body.accountId,
      },
      signal,
    );
    if (!scope) {
      return { status: "ignored", nextCheckAtMs: retryLaterMs };
    }

    const featureSwitchContext = await get(
      userFeatureSwitchContext(scope.orgId, scope.userId),
    );
    signal.throwIfAborted();
    if (
      !isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        featureSwitchContext,
      )
    ) {
      return { status: "ignored", nextCheckAtMs: retryLaterMs };
    }

    const account = await set(loadConnectedCodexAccount$, scope, signal);
    if (!account || account.needsReconnect) {
      return { status: "ignored", nextCheckAtMs: retryLaterMs };
    }
    if (
      shouldIgnoreObservation(
        account,
        args.body.httpStatus,
        parsed.effectiveObservedAtMs,
        nowMs,
      )
    ) {
      return {
        status: "ignored",
        nextCheckAtMs: nextCheckFromAccount(account, nowMs),
      };
    }

    const result = await set(
      commitObservedAccountUsage$,
      {
        scope,
        account,
        parsed,
        nowMs,
      },
      signal,
    );
    return result ?? { status: "ignored", nextCheckAtMs: retryLaterMs };
  },
);
