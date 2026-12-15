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
import { userFeatureSwitchContext } from "./feature-switches.service";
import type { SubscriptionUsageMetadata } from "./model-provider-subscription-usage.types";
import {
  storedSubscription,
  subscriptionCacheUpdate,
  usageAuthRetryAfterMs,
  type ObservedSubscription,
} from "./subscription-usage-cache";

const L = logger("runner-subscription-usage.service");

const CODEX_PROVIDER_TYPE = "codex-oauth-token";
const ANTIGRAVITY_PROVIDER_TYPE = "antigravity";
const CLAUDE_CODE_PROVIDER_TYPE = "claude-code-oauth-token";
const MAX_OBSERVATION_AGE_MS = 5 * 60 * 1000;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;
// Bounded retry handles concurrent startup webhooks (e.g. repeated
// loadCodeAssist and retrieveUserQuotaSummary arriving milliseconds apart).
const MAX_CAS_ATTEMPTS = 3;

type SupportedWebhookProviderType =
  | typeof CODEX_PROVIDER_TYPE
  | typeof ANTIGRAVITY_PROVIDER_TYPE
  | typeof CLAUDE_CODE_PROVIDER_TYPE;
type AccountRow = typeof modelProviderAccounts.$inferSelect;

interface EligibleRunScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly providerType: SupportedWebhookProviderType;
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

function resolveEndpointProviderType(
  endpoint: WebhookSubscriptionUsageRequest["endpoint"],
): SupportedWebhookProviderType {
  switch (endpoint) {
    case "usage": {
      return CODEX_PROVIDER_TYPE;
    }
    case "claude_usage": {
      return CLAUDE_CODE_PROVIDER_TYPE;
    }
    case "load_code_assist":
    case "quota_summary": {
      return ANTIGRAVITY_PROVIDER_TYPE;
    }
  }
}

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
    case "usage": {
      return parseCodexUsageWebhook(body, effectiveObservedAtMs, nowMs);
    }
    case "claude_usage": {
      return parseClaudeUsageWebhook(body, effectiveObservedAtMs, nowMs);
    }
    case "load_code_assist": {
      return parseAntigravityLoadCodeAssistWebhook(body, effectiveObservedAtMs);
    }
    case "quota_summary": {
      return parseAntigravityQuotaSummaryWebhook(
        body,
        effectiveObservedAtMs,
        nowMs,
      );
    }
  }
}

const loadEligibleRunScope$ = command(
  async (
    { get },
    args: {
      readonly firewallAuth: FirewallAuth;
      readonly expectedProviderType: SupportedWebhookProviderType;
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
      run.modelProvider !== args.expectedProviderType ||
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
      providerType: args.expectedProviderType,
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
      readonly parsed: ParsedUsageObservation;
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<WebhookSubscriptionUsageResponse> => {
    const { scope, parsed, nowMs } = args;
    const isCodexAuthRejected = parsed.kind === "codex_auth_rejected";
    const isAuthRejected =
      isCodexAuthRejected ||
      parsed.kind === "antigravity_forbidden" ||
      parsed.kind === "claude_auth_rejected";
    const observed = buildObservedSubscription(parsed);
    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;

    for (let attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt += 1) {
      const account = await set(loadConnectedProviderAccount$, scope, signal);
      if (
        !account ||
        account.needsReconnect ||
        shouldIgnoreRunObservation(account, parsed, nowMs)
      ) {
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

    const expectedProviderType = resolveEndpointProviderType(
      args.body.endpoint,
    );
    const scope = await set(
      loadEligibleRunScope$,
      {
        firewallAuth: args.auth,
        expectedProviderType,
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

    const parsed = parseUsageWebhookPayload(
      args.body,
      effectiveObservedAtMs,
      nowMs,
    );
    if (!parsed) {
      return { status: "ignored" };
    }

    return await set(
      persistUsageObservation$,
      { scope, parsed, nowMs },
      signal,
    );
  },
);
