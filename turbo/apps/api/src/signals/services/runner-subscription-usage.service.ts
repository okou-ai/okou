import { randomUUID } from "node:crypto";
import type {
  WebhookSubscriptionUsageRequest,
  WebhookSubscriptionUsageResponse,
} from "@okouai/api-contracts/contracts/webhooks";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq, isNull, lt, or, sql, type SQL } from "drizzle-orm";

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
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import {
  storedSubscription,
  subscriptionCacheUpdate,
  usageAuthRetryAfterMs,
  type ObservedSubscription,
} from "./subscription-usage-cache";

const L = logger("runner-subscription-usage.service");

const MAX_OBSERVATION_AGE_MS = 5 * 60 * 1000;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;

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

type ParsedUsageObservation =
  | {
      readonly kind: "published";
      readonly writeMode: "full_cas";
      readonly effectiveObservedAtMs: number;
      readonly freshnessScope: FreshnessScope;
      readonly observed: ObservedSubscription;
      readonly invalidateResetCreditExpiryOnZero?: boolean;
    }
  | {
      readonly kind: "published";
      readonly writeMode: "antigravity_plan";
      readonly effectiveObservedAtMs: number;
      readonly freshnessScope: "metadata";
      readonly planType: string;
    }
  | {
      readonly kind: "published";
      readonly writeMode: "antigravity_quota";
      readonly effectiveObservedAtMs: number;
      readonly freshnessScope: "quota";
      readonly observed: ObservedSubscription;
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
    case "claude_code_usage": {
      if (body.httpStatus !== 401 && body.httpStatus !== 403) {
        return null;
      }
      return {
        kind: "auth_rejected",
        effectiveObservedAtMs,
        freshnessScope: "quota",
        warnLog: {
          message:
            "claude code oauth usage returned auth error during sandbox run",
          fields: { upstreamStatus: body.httpStatus },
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
        writeMode: "full_cas",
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
        writeMode: "antigravity_plan",
        effectiveObservedAtMs,
        freshnessScope: "metadata",
        planType: parsed.planType,
      };
    }
    case "antigravity_quota_summary": {
      const parsed = parseAntigravityQuotaSummaryJson(responseBody, nowMs);
      if (!parsed.ok || parsed.subscriptionUsage === null) {
        return null;
      }
      return {
        kind: "published",
        writeMode: "antigravity_quota",
        effectiveObservedAtMs,
        freshnessScope: "quota",
        observed: {
          snapshot: {},
          usage: parsed.subscriptionUsage,
          startedAtMs: effectiveObservedAtMs,
        },
      };
    }
    case "claude_code_usage": {
      const parsed = parseClaudeCodeUsageResponseJson(responseBody, nowMs);
      if (!parsed) {
        return null;
      }
      return {
        kind: "published",
        writeMode: "full_cas",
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
): ParsedUsageObservation | null {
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
    parsed.kind === "auth_rejected" &&
    (stored.snapshot?.usageRetryAfterMs ?? 0) > nowMs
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

function jsonbEpochMsSql(expr: SQL): SQL {
  return sql`CASE WHEN jsonb_typeof(${expr}) = 'number' THEN (${expr} #>> '{}')::numeric ELSE 0 END`;
}

function freshnessPredicates(
  scope: FreshnessScope,
  observedAtMs: number,
  observedAtDate: Date,
): readonly (SQL | undefined)[] {
  const cache = modelProviderAccounts.subscriptionUsageCache;
  const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
  const quotaFresh = or(isNull(cachedAt), lt(cachedAt, observedAtDate));
  const metadataFresh = sql`${jsonbEpochMsSql(sql`${cache}->'metadataObservedAtMs'`)} < ${String(observedAtMs)}::numeric`;
  switch (scope) {
    case "quota": {
      return [quotaFresh];
    }
    case "metadata": {
      return [metadataFresh];
    }
    case "both": {
      return [quotaFresh, metadataFresh];
    }
  }
}

function mergeCacheSql(
  patch: ModelProviderSubscriptionUsageCache,
  strip: "pending" | "pending_and_retry",
): SQL {
  const cache = modelProviderAccounts.subscriptionUsageCache;
  const stripped =
    strip === "pending"
      ? sql`(coalesce(${cache}, '{}'::jsonb) - 'pendingRead')`
      : sql`(coalesce(${cache}, '{}'::jsonb) - ARRAY['pendingRead', 'usageRetryAfterMs']::text[])`;
  return sql`${stripped} || ${sql.param(patch, cache)}::jsonb`;
}

function buildAntigravityQuotaUpdate(args: {
  readonly account: AccountRow;
  readonly observed: ObservedSubscription;
  readonly readId: string;
  readonly nowMs: number;
  readonly pendingGuard: SQL;
}) {
  const { account, observed, readId, nowMs, pendingGuard } = args;
  const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
  const cacheUpdate = subscriptionCacheUpdate({
    account,
    readId,
    nowMs,
    observed,
  });
  const nextCache = cacheUpdate.subscriptionUsageCache;
  const measuredQuota =
    cacheUpdate.subscriptionUsageCachedAt !== account.subscriptionUsageCachedAt;
  const hasResetColumns = "subscriptionResetPeriod" in cacheUpdate;
  const patch: ModelProviderSubscriptionUsageCache = {
    ...(hasResetColumns
      ? {
          subscriptionResetPeriod: nextCache.subscriptionResetPeriod,
          subscriptionNextResetAt: nextCache.subscriptionNextResetAt,
        }
      : {}),
    ...(measuredQuota
      ? { subscriptionUsage: nextCache.subscriptionUsage }
      : {}),
    subscriptionResetCredits: nextCache.subscriptionResetCredits,
    subscriptionResetCreditsNextExpiresAt:
      nextCache.subscriptionResetCreditsNextExpiresAt,
    lastAttemptId: readId,
  };
  return {
    setValues: {
      ...(hasResetColumns
        ? {
            subscriptionResetPeriod: cacheUpdate.subscriptionResetPeriod,
            subscriptionNextResetAt: cacheUpdate.subscriptionNextResetAt,
          }
        : {}),
      ...(measuredQuota
        ? { subscriptionUsageCachedAt: cacheUpdate.subscriptionUsageCachedAt }
        : {}),
      subscriptionUsageCache: mergeCacheSql(patch, "pending_and_retry"),
    },
    // Guard quota/reset columns with exact CAS so concurrent quota writes
    // cannot clobber each other while disjoint antigravity_plan updates
    // still succeed atomically.
    guardPredicates: [
      pendingGuard,
      account.subscriptionUsageCachedAt !== null
        ? eq(cachedAt, account.subscriptionUsageCachedAt)
        : isNull(cachedAt),
      account.subscriptionResetPeriod !== null
        ? eq(
            modelProviderAccounts.subscriptionResetPeriod,
            account.subscriptionResetPeriod,
          )
        : isNull(modelProviderAccounts.subscriptionResetPeriod),
      account.subscriptionNextResetAt !== null
        ? eq(
            modelProviderAccounts.subscriptionNextResetAt,
            account.subscriptionNextResetAt,
          )
        : isNull(modelProviderAccounts.subscriptionNextResetAt),
    ],
  };
}

function buildPersistenceUpdate(args: {
  readonly account: AccountRow;
  readonly parsed: ParsedUsageObservation;
  readonly nowMs: number;
}) {
  const { account, parsed, nowMs } = args;
  const readId = randomUUID();
  const cache = modelProviderAccounts.subscriptionUsageCache;
  const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
  const observedAtDate = new Date(parsed.effectiveObservedAtMs);
  const pendingGuard = sql`${jsonbEpochMsSql(sql`${cache}->'pendingRead'->'expiresAtMs'`)} <= ${String(nowMs)}::numeric`;

  if (parsed.kind === "auth_rejected") {
    return {
      setValues: {
        subscriptionUsageCache: mergeCacheSql(
          {
            lastAttemptId: readId,
            usageRetryAfterMs: usageAuthRetryAfterMs(nowMs),
          },
          "pending",
        ),
        ...(parsed.clearTokenExpiresAt ? { tokenExpiresAt: null } : {}),
      },
      guardPredicates: [
        pendingGuard,
        sql`${jsonbEpochMsSql(sql`${cache}->'usageRetryAfterMs'`)} <= ${String(nowMs)}::numeric`,
        ...freshnessPredicates(
          parsed.freshnessScope,
          parsed.effectiveObservedAtMs,
          observedAtDate,
        ),
      ],
    };
  }

  switch (parsed.writeMode) {
    case "antigravity_plan": {
      return {
        setValues: {
          planType: parsed.planType,
          subscriptionUsageCache: mergeCacheSql(
            {
              planType: parsed.planType,
              metadataObservedAtMs: parsed.effectiveObservedAtMs,
              lastAttemptId: readId,
            },
            "pending",
          ),
        },
        guardPredicates: [
          pendingGuard,
          ...freshnessPredicates(
            "metadata",
            parsed.effectiveObservedAtMs,
            observedAtDate,
          ),
        ],
      };
    }
    case "antigravity_quota": {
      return buildAntigravityQuotaUpdate({
        account,
        observed: parsed.observed,
        readId,
        nowMs,
        pendingGuard,
      });
    }
    case "full_cas": {
      const cacheUpdate = subscriptionCacheUpdate({
        account,
        readId,
        nowMs,
        observed: parsed.observed,
      });
      return {
        setValues: cacheUpdate,
        // Exact CAS on the loaded snapshot guarantees derived fields (such as
        // preserved Codex reset-credit expiry, credits, and carried exhausted
        // windows) never clobber a concurrent refresh or webhook write.
        guardPredicates: [
          account.subscriptionUsageCache !== null
            ? eq(cache, account.subscriptionUsageCache)
            : isNull(cache),
          account.subscriptionUsageCachedAt !== null
            ? eq(cachedAt, account.subscriptionUsageCachedAt)
            : isNull(cachedAt),
        ],
      };
    }
  }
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
    parsed.writeMode === "full_cas" &&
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
      readonly account: AccountRow;
      readonly parsed: ParsedUsageObservation;
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<WebhookSubscriptionUsageResponse> => {
    const { scope, account, parsed, nowMs } = args;
    const { setValues, guardPredicates } = buildPersistenceUpdate({
      account,
      parsed,
      nowMs,
    });

    const [updated] = await set(writeDb$)
      .update(modelProviderAccounts)
      .set(setValues)
      .where(
        and(
          eq(modelProviderAccounts.id, account.id),
          eq(modelProviderAccounts.orgId, scope.orgId),
          eq(modelProviderAccounts.userId, scope.userId),
          eq(modelProviderAccounts.type, scope.providerType),
          isNull(modelProviderAccounts.disconnectedAt),
          eq(modelProviderAccounts.needsReconnect, false),
          eq(modelProviderAccounts.updatedAt, account.updatedAt),
          ...guardPredicates,
        ),
      )
      .returning();
    signal.throwIfAborted();
    if (!updated) {
      return { status: "ignored" };
    }

    notifyPersistedUsageObservation({
      scope,
      parsed,
      accountId: account.id,
      updated,
    });
    return { status: parsed.kind };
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

    const parsed = parseUsageWebhook(args.body, effectiveObservedAtMs, nowMs);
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
        account: eligible.account,
        parsed,
        nowMs,
      },
      signal,
    );
  },
);
