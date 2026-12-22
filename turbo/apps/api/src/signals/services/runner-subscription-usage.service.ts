import { randomUUID } from "node:crypto";
import type {
  WebhookSubscriptionUsageRequest,
  WebhookSubscriptionUsageResponse,
} from "@okouai/api-contracts/contracts/webhooks";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq, inArray, isNull, lte, or, sql } from "drizzle-orm";

import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import type { FirewallAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import {
  AntigravityCloudCodeForbiddenError,
  parseAntigravityCloudCodeForbiddenReason,
  parseAntigravityLoadCodeAssistJson,
  parseAntigravityQuotaSummaryJson,
} from "./antigravity-usage.service";
import { parseClaudeCodeUsageResponseJson } from "./claude-code-usage.service";
import { invalidateCodexResetCreditExpiry } from "./codex-reset-credit-expiry.service";
import { parseCodexUsageResponseJson } from "./codex-usage.service";
import {
  usageAuthRetryAfterMs,
  usageRateLimitRetryAfterMs,
} from "./subscription-usage-backoff";
import { connectedPersonalAccounts } from "./model-provider-account.service";
import {
  SUBSCRIPTION_USAGE_CACHE_TTL_MS,
  readInProgress,
  storedSubscription,
  subscriptionCacheUpdate,
  type ObservedSubscription,
} from "./subscription-usage-cache";

const L = logger("runner-subscription-usage.service");

const MAX_OBSERVATION_AGE_MS = 5 * 60 * 1000;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;
// Bounded retry handles concurrent startup webhooks (e.g. repeated
// loadCodeAssist and retrieveUserQuotaSummary arriving milliseconds apart).
const MAX_CAS_ATTEMPTS = 3;

type SupportedWebhookProviderType =
  "claude-code-oauth-token" | "codex-oauth-token" | "antigravity";

const ENDPOINT_PROVIDER_TYPES: Readonly<
  Record<
    WebhookSubscriptionUsageRequest["endpoint"],
    SupportedWebhookProviderType
  >
> = {
  claude_code_usage: "claude-code-oauth-token",
  codex_usage: "codex-oauth-token",
  antigravity_load_code_assist: "antigravity",
  antigravity_quota_summary: "antigravity",
};

type AccountRow = typeof modelProviderAccounts.$inferSelect;
type FreshnessScope = "quota" | "metadata" | "both";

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

// One statement per eligible heartbeat. Skip a busy account rather than
// waiting for a credential rotation or another refresh on the liveness path.
export const claimRunSubscriptionUsage$ = command(
  async (
    { set },
    scope: EligibleRunScope,
    nowMs: number,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
    const cutoff = nowMs - SUBSCRIPTION_USAGE_CACHE_TTL_MS;
    const due = db
      .select({ id: modelProviderAccounts.id })
      .from(modelProviderAccounts)
      .where(
        and(
          connectedPersonalAccounts(scope, scope.accountId),
          eq(modelProviderAccounts.type, scope.providerType),
          eq(modelProviderAccounts.needsReconnect, false),
          or(isNull(cachedAt), lte(cachedAt, new Date(cutoff))),
          sql`coalesce((${cache}->>'lastUsageRequestAtMs')::bigint, 0) <= ${cutoff}`,
          sql`coalesce((${cache}->>'usageRetryAfterMs')::bigint, 0) <= ${nowMs}`,
          sql`coalesce((${cache}->'pendingRead'->>'expiresAtMs')::bigint, 0) <= ${nowMs}`,
        ),
      )
      .for("no key update", { skipLocked: true });
    const [claimed] = await db
      .update(modelProviderAccounts)
      .set({
        subscriptionUsageCache: sql`coalesce(${cache}, '{}'::jsonb) || ${sql.param({ lastUsageRequestAtMs: nowMs }, cache)}::jsonb`,
      })
      .where(inArray(modelProviderAccounts.id, due))
      .returning({ id: modelProviderAccounts.id });
    signal.throwIfAborted();
    return claimed !== undefined;
  },
);

type ParsedUsageObservation =
  | {
      readonly kind: "published";
      readonly effectiveObservedAtMs: number;
      readonly freshnessScope: FreshnessScope;
      readonly observed: ObservedSubscription;
      readonly invalidateResetCreditExpiryOnZero?: boolean;
    }
  | {
      readonly kind: "rate_limited";
      readonly effectiveObservedAtMs: number;
      readonly freshnessScope: FreshnessScope;
      readonly retryAfterMs: number;
    }
  | {
      readonly kind: "auth_rejected";
      readonly effectiveObservedAtMs: number;
      readonly freshnessScope: FreshnessScope;
      readonly clearTokenExpiresAt?: boolean;
      readonly warnLog?: {
        readonly message: string;
        readonly fields: Readonly<Record<string, unknown>>;
      };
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

function parseAuthRejectedWebhook(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
): ParsedUsageObservation | null {
  switch (body.endpoint) {
    case "claude_code_usage": {
      return null;
    }
    case "codex_usage": {
      if (body.httpStatus !== 401) {
        return null;
      }
      return {
        kind: "auth_rejected",
        effectiveObservedAtMs,
        freshnessScope: "both",
        clearTokenExpiresAt: true,
      };
    }
    case "antigravity_load_code_assist":
    case "antigravity_quota_summary": {
      if (body.httpStatus !== 403) {
        return null;
      }
      const isLoadCodeAssist = body.endpoint === "antigravity_load_code_assist";
      const forbidden = new AntigravityCloudCodeForbiddenError(
        isLoadCodeAssist ? "loadCodeAssist" : "retrieveUserQuotaSummary",
        parseAntigravityCloudCodeForbiddenReason(body.responseBody),
      );
      return {
        kind: "auth_rejected",
        effectiveObservedAtMs,
        freshnessScope: isLoadCodeAssist ? "both" : "quota",
        warnLog: {
          message: "antigravity cloud code returned 403 during sandbox run",
          fields: forbidden.logFields,
        },
      };
    }
  }
}

function parsePublishedWebhook(
  endpoint: WebhookSubscriptionUsageRequest["endpoint"],
  responseBody: string,
  effectiveObservedAtMs: number,
  nowMs: number,
): ParsedUsageObservation | null {
  switch (endpoint) {
    case "claude_code_usage": {
      const usage = parseClaudeCodeUsageResponseJson(responseBody, nowMs);
      if (!usage) {
        return null;
      }
      return {
        kind: "published",
        effectiveObservedAtMs,
        freshnessScope: "quota",
        observed: {
          snapshot: {},
          usage,
          startedAtMs: effectiveObservedAtMs,
        },
      };
    }
    case "codex_usage": {
      const parsed = parseCodexUsageResponseJson(
        responseBody,
        effectiveObservedAtMs,
        nowMs,
      );
      if (!parsed) {
        return null;
      }
      return {
        kind: "published",
        effectiveObservedAtMs,
        freshnessScope: "both",
        observed: {
          snapshot: {
            planType: parsed.planType,
            workspaceName: parsed.workspaceName,
            subscriptionCredits: parsed.subscriptionCredits,
            subscriptionResetCredits: parsed.subscriptionResetCredits,
          },
          usage: parsed.subscriptionUsage,
          startedAtMs: effectiveObservedAtMs,
        },
        invalidateResetCreditExpiryOnZero: true,
      };
    }
    case "antigravity_load_code_assist": {
      const parsed = parseAntigravityLoadCodeAssistJson(responseBody);
      if (!parsed.ok || parsed.planType === null) {
        return null;
      }
      return {
        kind: "published",
        effectiveObservedAtMs,
        freshnessScope: "metadata",
        observed: {
          snapshot: {
            planType: parsed.planType,
          },
          usage: undefined,
          startedAtMs: effectiveObservedAtMs,
        },
      };
    }
    case "antigravity_quota_summary": {
      const parsed = parseAntigravityQuotaSummaryJson(responseBody, nowMs);
      if (!parsed.ok || parsed.subscriptionUsage === null) {
        return null;
      }
      return {
        kind: "published",
        effectiveObservedAtMs,
        freshnessScope: "quota",
        observed: {
          snapshot: {},
          usage: parsed.subscriptionUsage,
          startedAtMs: effectiveObservedAtMs,
        },
      };
    }
  }
}

function parseUsageWebhook(
  body: WebhookSubscriptionUsageRequest,
  effectiveObservedAtMs: number,
  nowMs: number,
  retryAfter: string | undefined,
): ParsedUsageObservation | null {
  if (body.httpStatus === 429 && retryAfter) {
    return {
      kind: "rate_limited",
      effectiveObservedAtMs,
      freshnessScope:
        body.endpoint === "antigravity_load_code_assist" ||
        body.endpoint === "codex_usage"
          ? "both"
          : "quota",
      retryAfterMs: usageRateLimitRetryAfterMs(
        retryAfter,
        effectiveObservedAtMs,
      ),
    };
  }
  if (body.httpStatus !== 200) {
    return parseAuthRejectedWebhook(body, effectiveObservedAtMs);
  }
  if (body.responseBody === undefined) {
    return null;
  }
  return parsePublishedWebhook(
    body.endpoint,
    body.responseBody,
    effectiveObservedAtMs,
    nowMs,
  );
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

function freshnessWatermarkMs(
  scope: FreshnessScope,
  quotaCachedAtMs: number,
  metadataObservedAtMs: number,
): number {
  switch (scope) {
    case "quota": {
      return quotaCachedAtMs;
    }
    case "metadata": {
      return metadataObservedAtMs;
    }
    case "both": {
      return Math.max(quotaCachedAtMs, metadataObservedAtMs);
    }
  }
}

function shouldIgnoreRunObservation(
  account: AccountRow,
  parsed: ParsedUsageObservation,
  nowMs: number,
): boolean {
  // A rate limit only extends the deadline. It leaves the active reader
  // in charge of the quota and credentials.
  if (parsed.kind !== "rate_limited" && readInProgress(account, nowMs)) {
    return true;
  }
  // Ignore observations captured before the latest account mutation
  // (reconnect, token rotation, Reset Credit invalidation, disconnect).
  if (parsed.effectiveObservedAtMs < account.updatedAt.getTime()) {
    return true;
  }
  const stored = storedSubscription(account);
  const retryAfterMs = stored.snapshot?.usageRetryAfterMs ?? 0;
  // A 429 does not expire the Codex token. Process the first 401 so the
  // refresh cron can replace that credential even during a rate limit.
  if (
    parsed.kind === "auth_rejected" &&
    retryAfterMs > nowMs &&
    !(parsed.clearTokenExpiresAt && account.tokenExpiresAt !== null)
  ) {
    return true;
  }
  if (
    parsed.kind === "rate_limited" &&
    parsed.retryAfterMs <= Math.max(nowMs, retryAfterMs)
  ) {
    return true;
  }
  const watermarkMs = freshnessWatermarkMs(
    parsed.freshnessScope,
    account.subscriptionUsageCachedAt?.getTime() ?? 0,
    stored.snapshot?.metadataObservedAtMs ?? 0,
  );
  return watermarkMs > 0 && parsed.effectiveObservedAtMs <= watermarkMs;
}

function notifyPersistedUsageObservation(args: {
  readonly scope: EligibleRunScope;
  readonly parsed: ParsedUsageObservation;
  readonly accountId: string;
  readonly updated: AccountRow;
}): void {
  const { scope, parsed, accountId, updated } = args;
  if (parsed.kind === "auth_rejected") {
    if (parsed.warnLog) {
      L.warn(parsed.warnLog.message, {
        ...parsed.warnLog.fields,
        modelProviderAccountId: accountId,
        orgId: scope.orgId,
        providerType: scope.providerType,
        userId: scope.userId,
      });
    }
    return;
  }
  if (
    parsed.kind === "published" &&
    parsed.invalidateResetCreditExpiryOnZero &&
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
    const clearTokenExpiresAt =
      parsed.kind === "auth_rejected" && parsed.clearTokenExpiresAt === true;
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

      const cacheUpdate =
        parsed.kind === "rate_limited"
          ? {
              subscriptionUsageCache: {
                ...account.subscriptionUsageCache,
                usageRetryAfterMs: parsed.retryAfterMs,
              },
            }
          : subscriptionCacheUpdate({
              account,
              readId: randomUUID(),
              nowMs,
              observed:
                parsed.kind === "published" ? parsed.observed : undefined,
              // Delayed quota reports cannot lift a provider cooldown.
              usageRetryAfterMs:
                parsed.kind === "auth_rejected"
                  ? usageAuthRetryAfterMs(nowMs)
                  : account.subscriptionUsageCache?.usageRetryAfterMs,
            });

      const [updated] = await set(writeDb$)
        .update(modelProviderAccounts)
        .set(
          clearTokenExpiresAt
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
            account.subscriptionUsageCache !== null
              ? eq(cache, account.subscriptionUsageCache)
              : isNull(cache),
            account.subscriptionUsageCachedAt !== null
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
        status: parsed.kind === "auth_rejected" ? "auth_rejected" : "published",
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
      readonly retryAfter: string | undefined;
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

    const parsed = parseUsageWebhook(
      args.body,
      effectiveObservedAtMs,
      nowMs,
      args.retryAfter,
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
    if (!eligible) {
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
