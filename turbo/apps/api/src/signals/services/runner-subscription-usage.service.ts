import { randomUUID } from "node:crypto";
import type {
  WebhookSubscriptionUsageRequest,
  WebhookSubscriptionUsageResponse,
} from "@okouai/api-contracts/contracts/webhooks";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq, isNull } from "drizzle-orm";

import { now } from "../../lib/time";
import type { FirewallAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import { invalidateCodexResetCreditExpiry } from "./codex-reset-credit-expiry.service";
import {
  parseCodexUsageResponseJson,
  type ParsedCodexUsageResponse,
} from "./codex-usage.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import {
  storedSubscription,
  subscriptionCacheUpdate,
  usageAuthRetryAfterMs,
} from "./subscription-usage-cache";

const CODEX_PROVIDER_TYPE = "codex-oauth-token";
const MAX_OBSERVATION_AGE_MS = 5 * 60 * 1000;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;

type AccountRow = typeof modelProviderAccounts.$inferSelect;

interface EligibleRunScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
}

type ParsedUsageObservation =
  | { readonly kind: "auth_rejected"; readonly effectiveObservedAtMs: number }
  | {
      readonly kind: "success";
      readonly usage: ParsedCodexUsageResponse;
      readonly effectiveObservedAtMs: number;
    };

function resolveEffectiveObservedAtMs(
  observedAtMs: number,
  nowMs: number,
): number | null {
  if (
    observedAtMs < nowMs - MAX_OBSERVATION_AGE_MS ||
    observedAtMs > nowMs + MAX_FUTURE_CLOCK_SKEW_MS
  ) {
    return null;
  }
  return Math.min(observedAtMs, nowMs);
}

function parseUsageWebhookPayload(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
  nowMs: number,
): ParsedUsageObservation | null {
  if (body.httpStatus === 401) {
    return { kind: "auth_rejected", effectiveObservedAtMs };
  }
  if (body.httpStatus === 200 && body.responseBody !== undefined) {
    const parsed = parseCodexUsageResponseJson(
      body.responseBody,
      effectiveObservedAtMs,
      nowMs,
    );
    if (parsed) {
      return { kind: "success", usage: parsed, effectiveObservedAtMs };
    }
  }
  return null;
}

const loadEligibleRunScope$ = command(
  async (
    { get },
    args: {
      readonly firewallAuth: FirewallAuth;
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
      .where(eq(activeAgentRuns.runId, args.firewallAuth.runId))
      .limit(1);
    signal.throwIfAborted();
    if (
      !run ||
      run.status !== "running" ||
      run.orgId !== args.firewallAuth.orgId ||
      run.userId !== args.firewallAuth.userId ||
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

function shouldIgnoreRunObservation(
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

export const publishSubscriptionUsageWebhook$ = command(
  async (
    { get, set },
    args: {
      readonly auth: FirewallAuth;
      readonly body: WebhookSubscriptionUsageRequest;
    },
    signal: AbortSignal,
  ): Promise<WebhookSubscriptionUsageResponse> => {
    const nowMs = now();
    const effectiveObservedAtMs = resolveEffectiveObservedAtMs(
      args.body.observedAtMs,
      nowMs,
    );
    if (effectiveObservedAtMs === null) {
      return { status: "ignored" };
    }

    const parsed = parseUsageWebhookPayload(
      args.body,
      effectiveObservedAtMs,
      nowMs,
    );
    if (!parsed) {
      return { status: "ignored" };
    }

    const scope = await set(
      loadEligibleRunScope$,
      {
        firewallAuth: args.auth,
        expectedAccountId: args.body.accountId,
      },
      signal,
    );
    if (!scope) {
      return { status: "ignored" };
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
      return { status: "ignored" };
    }

    const account = await set(loadConnectedCodexAccount$, scope, signal);
    if (!account || account.needsReconnect) {
      return { status: "ignored" };
    }
    if (
      shouldIgnoreRunObservation(
        account,
        args.body.httpStatus,
        parsed.effectiveObservedAtMs,
        nowMs,
      )
    ) {
      return { status: "ignored" };
    }

    const isAuthRejected = parsed.kind === "auth_rejected";
    const usage = parsed.kind === "success" ? parsed.usage : null;
    const cacheUpdate = subscriptionCacheUpdate({
      account,
      readId: randomUUID(),
      nowMs,
      observed: usage
        ? {
            snapshot: {
              planType: usage.planType,
              workspaceName: usage.workspaceName,
              subscriptionCredits: usage.subscriptionCredits,
              subscriptionResetCredits: usage.subscriptionResetCredits,
            },
            usage: usage.subscriptionUsage,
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
      return { status: "ignored" };
    }

    if (
      usage !== null &&
      (updated.subscriptionUsageCache?.subscriptionResetCredits ?? 0) <= 0
    ) {
      invalidateCodexResetCreditExpiry(
        { orgId: scope.orgId, userId: scope.userId },
        { binding: account.id },
      );
    }
    return {
      status: isAuthRejected ? "auth_rejected" : "published",
    };
  },
);
