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

import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import type { FirewallAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import {
  AntigravityCloudCodeForbiddenError,
  parseAntigravityCloudCodeForbiddenReason,
  parseAntigravityLoadCodeAssistJson,
  parseAntigravityQuotaSummaryJson,
  type CloudCodeMethod,
  type CloudCodeReason,
} from "./antigravity-usage.service";
import { invalidateCodexResetCreditExpiry } from "./codex-reset-credit-expiry.service";
import {
  parseClaudeCodeUsageResponseJson,
  type ParsedClaudeCodeUsageResponse,
} from "./claude-code-usage.service";
import {
  parseCodexUsageResponseJson,
  type ParsedCodexUsageResponse,
} from "./codex-usage.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import type { SubscriptionUsageMetadata } from "./model-provider-subscription-usage.types";
import {
  storedSubscription,
  subscriptionCacheUpdate,
  usageAuthRetryAfterMs,
  type ObservedSubscription,
} from "./subscription-usage-cache";

const L = logger("runner-subscription-usage.service");

const MAX_OBSERVATION_AGE_MS = 5 * 60 * 1000;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;
// Bounded retry handles concurrent startup webhooks (e.g. repeated
// loadCodeAssist and retrieveUserQuotaSummary arriving milliseconds apart).
const MAX_CAS_ATTEMPTS = 3;

type SupportedWebhookProviderType =
  "codex-oauth-token" | "antigravity" | "claude-code-oauth-token";

const ENDPOINT_PROVIDER_TYPES: Readonly<
  Record<
    WebhookSubscriptionUsageRequest["endpoint"],
    SupportedWebhookProviderType
  >
> = {
  codex_usage: "codex-oauth-token",
  antigravity_load_code_assist: "antigravity",
  antigravity_quota_summary: "antigravity",
  claude_code_usage: "claude-code-oauth-token",
};

type AccountRow = typeof modelProviderAccounts.$inferSelect;

interface EligibleRunScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly providerType: SupportedWebhookProviderType;
}

interface EligibleRunAccount {
  readonly scope: EligibleRunScope;
  readonly account: AccountRow;
}

type ParsedUsageObservation =
  | {
      readonly kind: "codex_auth_rejected";
      readonly effectiveObservedAtMs: number;
    }
  | {
      readonly kind: "codex_success";
      readonly usage: ParsedCodexUsageResponse;
      readonly effectiveObservedAtMs: number;
    }
  | {
      readonly kind: "antigravity_load_code_assist";
      readonly planType: string;
      readonly effectiveObservedAtMs: number;
    }
  | {
      readonly kind: "antigravity_quota_summary";
      readonly subscriptionUsage: SubscriptionUsageMetadata;
      readonly effectiveObservedAtMs: number;
    }
  | {
      readonly kind: "antigravity_forbidden";
      readonly method: CloudCodeMethod;
      readonly reason: CloudCodeReason | undefined;
      readonly effectiveObservedAtMs: number;
    }
  | {
      readonly kind: "claude_success";
      readonly usage: ParsedClaudeCodeUsageResponse;
      readonly effectiveObservedAtMs: number;
    }
  | {
      readonly kind: "claude_auth_rejected";
      readonly httpStatus: 401 | 403;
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

function parseCodexUsageWebhook(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
  nowMs: number,
): ParsedUsageObservation | null {
  if (body.httpStatus === 401) {
    return { kind: "codex_auth_rejected", effectiveObservedAtMs };
  }
  if (body.httpStatus === 200 && body.responseBody !== undefined) {
    const parsed = parseCodexUsageResponseJson(
      body.responseBody,
      effectiveObservedAtMs,
      nowMs,
    );
    if (parsed) {
      return { kind: "codex_success", usage: parsed, effectiveObservedAtMs };
    }
  }
  return null;
}

function parseClaudeUsageWebhook(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
  nowMs: number,
): ParsedUsageObservation | null {
  if (body.httpStatus === 401 || body.httpStatus === 403) {
    return {
      kind: "claude_auth_rejected",
      httpStatus: body.httpStatus,
      effectiveObservedAtMs,
    };
  }
  if (body.httpStatus === 200 && body.responseBody !== undefined) {
    const parsed = parseClaudeCodeUsageResponseJson(body.responseBody, nowMs);
    if (parsed) {
      return { kind: "claude_success", usage: parsed, effectiveObservedAtMs };
    }
  }
  return null;
}

function parseAntigravityLoadCodeAssistWebhook(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
): ParsedUsageObservation | null {
  if (body.httpStatus === 403) {
    return {
      kind: "antigravity_forbidden",
      method: "loadCodeAssist",
      reason: parseAntigravityCloudCodeForbiddenReason(body.responseBody),
      effectiveObservedAtMs,
    };
  }
  if (body.httpStatus === 200 && body.responseBody !== undefined) {
    const parsed = parseAntigravityLoadCodeAssistJson(body.responseBody);
    if (parsed.ok && parsed.planType !== null) {
      return {
        kind: "antigravity_load_code_assist",
        planType: parsed.planType,
        effectiveObservedAtMs,
      };
    }
  }
  return null;
}

function parseAntigravityQuotaSummaryWebhook(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
  nowMs: number,
): ParsedUsageObservation | null {
  if (body.httpStatus === 403) {
    return {
      kind: "antigravity_forbidden",
      method: "retrieveUserQuotaSummary",
      reason: parseAntigravityCloudCodeForbiddenReason(body.responseBody),
      effectiveObservedAtMs,
    };
  }
  if (body.httpStatus === 200 && body.responseBody !== undefined) {
    const parsed = parseAntigravityQuotaSummaryJson(body.responseBody, nowMs);
    if (parsed.ok && parsed.subscriptionUsage !== null) {
      return {
        kind: "antigravity_quota_summary",
        subscriptionUsage: parsed.subscriptionUsage,
        effectiveObservedAtMs,
      };
    }
  }
  return null;
}

function parseUsageWebhookPayload(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
  nowMs: number,
): ParsedUsageObservation | null {
  switch (body.endpoint) {
    case "codex_usage": {
      return parseCodexUsageWebhook(body, effectiveObservedAtMs, nowMs);
    }
    case "antigravity_load_code_assist": {
      return parseAntigravityLoadCodeAssistWebhook(body, effectiveObservedAtMs);
    }
    case "antigravity_quota_summary": {
      return parseAntigravityQuotaSummaryWebhook(
        body,
        effectiveObservedAtMs,
        nowMs,
      );
    }
    case "claude_code_usage": {
      return parseClaudeUsageWebhook(body, effectiveObservedAtMs, nowMs);
    }
  }
}

const loadEligibleRunAccount$ = command(
  async (
    { get },
    args: {
      readonly firewallAuth: FirewallAuth;
      readonly providerType: SupportedWebhookProviderType;
      readonly accountId: string;
    },
    signal: AbortSignal,
  ): Promise<EligibleRunAccount | undefined> => {
    const [row] = await get(db$)
      .select({
        account: modelProviderAccounts,
      })
      .from(activeAgentRuns)
      .innerJoin(
        modelProviderAccounts,
        eq(modelProviderAccounts.id, activeAgentRuns.modelProviderId),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.firewallAuth.runId),
          eq(activeAgentRuns.status, "running"),
          eq(activeAgentRuns.orgId, args.firewallAuth.orgId),
          eq(activeAgentRuns.userId, args.firewallAuth.userId),
          eq(activeAgentRuns.modelProvider, args.providerType),
          eq(activeAgentRuns.modelProviderCredentialScope, "member"),
          eq(activeAgentRuns.modelProviderId, args.accountId),
          eq(modelProviderAccounts.orgId, args.firewallAuth.orgId),
          eq(modelProviderAccounts.userId, args.firewallAuth.userId),
          eq(modelProviderAccounts.type, args.providerType),
          isNull(modelProviderAccounts.disconnectedAt),
          eq(modelProviderAccounts.needsReconnect, false),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return undefined;
    }
    return {
      scope: {
        orgId: args.firewallAuth.orgId,
        userId: args.firewallAuth.userId,
        accountId: row.account.id,
        providerType: args.providerType,
      },
      account: row.account,
    };
  },
);

const loadConnectedProviderAccount$ = command(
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
          eq(modelProviderAccounts.type, scope.providerType),
          isNull(modelProviderAccounts.disconnectedAt),
          eq(modelProviderAccounts.needsReconnect, false),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return account;
  },
);

function isRetryCooldownActive(
  stored: ReturnType<typeof storedSubscription>,
  nowMs: number,
): boolean {
  return (stored.snapshot?.usageRetryAfterMs ?? 0) > nowMs;
}

function isStaleObservation(
  observedAtMs: number,
  watermarkMs: number,
): boolean {
  return watermarkMs > 0 && observedAtMs <= watermarkMs;
}

function observationFreshnessWatermarkMs(
  parsed: ParsedUsageObservation,
  quotaCachedAtMs: number,
  metadataObservedAtMs: number,
): number {
  switch (parsed.kind) {
    case "antigravity_load_code_assist": {
      return metadataObservedAtMs;
    }
    case "antigravity_quota_summary":
    case "claude_auth_rejected":
    case "claude_success": {
      return quotaCachedAtMs;
    }
    case "antigravity_forbidden": {
      return parsed.method === "loadCodeAssist"
        ? Math.max(quotaCachedAtMs, metadataObservedAtMs)
        : quotaCachedAtMs;
    }
    case "codex_auth_rejected":
    case "codex_success": {
      return Math.max(quotaCachedAtMs, metadataObservedAtMs);
    }
  }
}

function isAuthRejectedObservation(parsed: ParsedUsageObservation): boolean {
  return (
    parsed.kind === "antigravity_forbidden" ||
    parsed.kind === "codex_auth_rejected" ||
    parsed.kind === "claude_auth_rejected"
  );
}

function shouldIgnoreRunObservation(
  account: AccountRow,
  parsed: ParsedUsageObservation,
  nowMs: number,
): boolean {
  const pendingExpiresAtMs =
    account.subscriptionUsageCache?.pendingRead?.expiresAtMs;
  if (pendingExpiresAtMs !== undefined && pendingExpiresAtMs > nowMs) {
    return true;
  }
  // Ignore observations captured before the latest account mutation
  // (reconnect, token rotation, Reset Credit invalidation, disconnect).
  if (parsed.effectiveObservedAtMs < account.updatedAt.getTime()) {
    return true;
  }
  const stored = storedSubscription(account);
  if (
    isAuthRejectedObservation(parsed) &&
    isRetryCooldownActive(stored, nowMs)
  ) {
    return true;
  }
  const watermarkMs = observationFreshnessWatermarkMs(
    parsed,
    account.subscriptionUsageCachedAt?.getTime() ?? 0,
    stored.snapshot?.metadataObservedAtMs ?? 0,
  );
  return isStaleObservation(parsed.effectiveObservedAtMs, watermarkMs);
}

function buildObservedSubscription(
  parsed: ParsedUsageObservation,
): ObservedSubscription | undefined {
  if (parsed.kind === "codex_success") {
    return {
      snapshot: {
        planType: parsed.usage.planType,
        workspaceName: parsed.usage.workspaceName,
        subscriptionCredits: parsed.usage.subscriptionCredits,
        subscriptionResetCredits: parsed.usage.subscriptionResetCredits,
      },
      usage: parsed.usage.subscriptionUsage,
      startedAtMs: parsed.effectiveObservedAtMs,
    };
  }
  if (parsed.kind === "antigravity_load_code_assist") {
    return {
      snapshot: {
        planType: parsed.planType,
      },
      usage: undefined,
      startedAtMs: parsed.effectiveObservedAtMs,
      preserveUsageRetryAfter: true,
    };
  }
  if (parsed.kind === "antigravity_quota_summary") {
    return {
      snapshot: {},
      usage: parsed.subscriptionUsage,
      startedAtMs: parsed.effectiveObservedAtMs,
    };
  }
  if (parsed.kind === "claude_success") {
    return {
      snapshot: {},
      usage: parsed.usage.subscriptionUsage,
      startedAtMs: parsed.effectiveObservedAtMs,
    };
  }
  return undefined;
}

function notifyPersistedUsageObservation(args: {
  readonly scope: EligibleRunScope;
  readonly parsed: ParsedUsageObservation;
  readonly accountId: string;
  readonly updated: AccountRow;
}): void {
  const { scope, parsed, accountId, updated } = args;
  if (parsed.kind === "antigravity_forbidden") {
    const forbidden = new AntigravityCloudCodeForbiddenError(
      parsed.method,
      parsed.reason,
    );
    L.warn("antigravity cloud code returned 403 during sandbox run", {
      ...forbidden.logFields,
      modelProviderAccountId: accountId,
      orgId: scope.orgId,
      providerType: scope.providerType,
      userId: scope.userId,
    });
    return;
  }
  if (parsed.kind === "claude_auth_rejected") {
    L.warn("claude code oauth usage returned auth error during sandbox run", {
      upstreamStatus: parsed.httpStatus,
      modelProviderAccountId: accountId,
      orgId: scope.orgId,
      providerType: scope.providerType,
      userId: scope.userId,
    });
    return;
  }
  if (
    parsed.kind === "codex_success" &&
    (updated.subscriptionUsageCache?.subscriptionResetCredits ?? 0) <= 0
  ) {
    invalidateCodexResetCreditExpiry(
      { orgId: scope.orgId, userId: scope.userId },
      { binding: accountId },
    );
  }
}

const persistUsageObservation$ = command(
  async (
    { set },
    args: {
      readonly scope: EligibleRunScope;
      readonly initialAccount: AccountRow;
      readonly parsed: ParsedUsageObservation;
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<WebhookSubscriptionUsageResponse> => {
    const { scope, initialAccount, parsed, nowMs } = args;
    const isCodexAuthRejected = parsed.kind === "codex_auth_rejected";
    const isAuthRejected =
      isCodexAuthRejected ||
      parsed.kind === "antigravity_forbidden" ||
      parsed.kind === "claude_auth_rejected";
    const observed = buildObservedSubscription(parsed);
    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;

    for (let attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt += 1) {
      const account =
        attempt === 0
          ? initialAccount
          : await set(loadConnectedProviderAccount$, scope, signal);
      if (!account || shouldIgnoreRunObservation(account, parsed, nowMs)) {
        return { status: "ignored" };
      }

      const cacheUpdate = subscriptionCacheUpdate({
        account,
        readId: randomUUID(),
        nowMs,
        observed,
        usageRetryAfterMs: isAuthRejected
          ? usageAuthRetryAfterMs(nowMs)
          : undefined,
      });

      const [updated] = await set(writeDb$)
        .update(modelProviderAccounts)
        .set(
          isCodexAuthRejected
            ? { ...cacheUpdate, tokenExpiresAt: null }
            : cacheUpdate,
        )
        .where(
          and(
            eq(modelProviderAccounts.id, account.id),
            eq(modelProviderAccounts.orgId, scope.orgId),
            eq(modelProviderAccounts.userId, scope.userId),
            eq(modelProviderAccounts.type, scope.providerType),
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
        continue;
      }

      notifyPersistedUsageObservation({
        scope,
        parsed,
        accountId: account.id,
        updated,
      });
      return {
        status: isAuthRejected ? "auth_rejected" : "published",
      };
    }

    return { status: "ignored" };
  },
);

export const publishSubscriptionUsageWebhook$ = command(
  async (
    { set },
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

    const providerType = ENDPOINT_PROVIDER_TYPES[args.body.endpoint];
    const eligible = await set(
      loadEligibleRunAccount$,
      {
        firewallAuth: args.auth,
        providerType,
        accountId: args.body.accountId,
      },
      signal,
    );
    if (
      !eligible ||
      shouldIgnoreRunObservation(eligible.account, parsed, nowMs)
    ) {
      return { status: "ignored" };
    }

    const featureSwitchContext = await set(
      loadUserFeatureSwitchContext$,
      eligible.scope.orgId,
      eligible.scope.userId,
      signal,
    );
    if (
      !isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        featureSwitchContext,
      )
    ) {
      return { status: "ignored" };
    }

    return await set(
      persistUsageObservation$,
      {
        scope: eligible.scope,
        initialAccount: eligible.account,
        parsed,
        nowMs,
      },
      signal,
    );
  },
);
