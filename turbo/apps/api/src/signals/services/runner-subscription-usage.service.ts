import type {
  WebhookSubscriptionUsageRequest,
  WebhookSubscriptionUsageResponse,
} from "@okouai/api-contracts/contracts/webhooks";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { modelProviderAccounts } from "@okouai/db/runtime/model-provider-account";
import { modelProviderSubscriptionUsage as usage } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import {
  and,
  eq,
  exists,
  getTableColumns,
  notExists,
  inArray,
  isNull,
  lte,
  or,
  sql,
} from "drizzle-orm";

import { initialUsage, usageForBinding } from "./subscription-usage-storage";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import type { FirewallAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import {
  parseAntigravityCloudCodeForbiddenReason,
  parseAntigravityLoadCodeAssistJson,
  parseAntigravityQuotaSummaryJson,
} from "./antigravity-usage.service";
import { parseClaudeCodeUsageResponseJson } from "./claude-code-usage.service";
import { parseCodexResetCreditExpiry } from "./codex-reset-credit-expiry.service";
import { parseCodexUsageResponseJson } from "./codex-usage.service";
import {
  activeUsageBackoff,
  usageAuthRetryAfterMs,
  usageRateLimitRetryAfterMs,
} from "./subscription-usage-backoff";
import { connectedPersonalAccounts } from "./model-provider-account.service";
import {
  subscriptionCacheUpdate,
  type ObservedSubscription,
  type SubscriptionAccount,
} from "./subscription-usage-cache";

const L = logger("runner-subscription-usage.service");

const GUEST_REFRESH_INTERVAL_MS = 5 * 60 * 1000;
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
  codex_reset_credits: "codex-oauth-token",
  antigravity_load_code_assist: "antigravity",
  antigravity_quota_summary: "antigravity",
};

// Date is sufficient for observation times, but the write guard must also
// distinguish account updates within the same millisecond.
const accountFields = Object.freeze({
  ...getTableColumns(modelProviderAccounts),
  subscriptionResetPeriod: usage.subscriptionResetPeriod,
  subscriptionNextResetAt: usage.subscriptionNextResetAt,
  usageId: usage.id,
  invalidatedAt: usage.invalidatedAt,
  sharedUsageCache: usage.subscriptionUsageCache,
  subscriptionUsageCachedAt: usage.subscriptionUsageCachedAt,
  updatedAtText: sql`${modelProviderAccounts.updatedAt}::text`.mapWith(
    pgTextDecoder,
  ),
});

type AccountRow = SubscriptionAccount & {
  readonly usageId: string | null;
  readonly invalidatedAt: Date | null;
  readonly updatedAtText: string;
};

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
    const cache = usage.subscriptionUsageCache;
    const cachedAt = usage.subscriptionUsageCachedAt;
    const cutoff = nowMs - GUEST_REFRESH_INTERVAL_MS;
    const eligible = db.$with("eligible_binding").as(
      db
        .select({
          id: modelProviderAccounts.id,
          type: modelProviderAccounts.type,
          externalAccountId: modelProviderAccounts.externalAccountId,
        })
        .from(modelProviderAccounts)
        .where(
          and(
            connectedPersonalAccounts(scope, scope.accountId),
            eq(modelProviderAccounts.type, scope.providerType),
            eq(modelProviderAccounts.needsReconnect, false),
            sql`coalesce((${modelProviderAccounts.subscriptionUsageCache}->>'usageAuthRetryAfterMs')::bigint, 0) <= ${nowMs}`,
          ),
        )
        .for("no key update", { skipLocked: true }),
    );
    const due = db
      .select({ id: usage.id })
      .from(usage)
      .innerJoin(eligible, usageForBinding(eligible))
      .where(
        and(
          or(isNull(cachedAt), lte(cachedAt, new Date(cutoff))),
          sql`coalesce((${cache}->>'lastUsageRequestAtMs')::bigint, 0) <= ${cutoff}`,
          sql`coalesce((${cache}->>'usageRetryAfterMs')::bigint, 0) <= ${nowMs}`,
        ),
      )
      .for("no key update", { of: usage, skipLocked: true });
    const grant = { lastUsageRequestAtMs: nowMs };
    const reserved = db.$with("reserved_usage").as(
      db
        .update(usage)
        .set({
          subscriptionUsageCache: sql`${cache} || ${sql.param(grant, cache)}::jsonb`,
        })
        .where(inArray(usage.id, due))
        .returning({ id: usage.id }),
    );
    // The unique index arbitrates concurrent first heartbeats. A skipped
    // busy row still exists, so it must not attempt a competing insert.
    const missing = notExists(
      db.select({ id: usage.id }).from(usage).where(usageForBinding(eligible)),
    );
    const created = db.$with("first_usage").as(
      db
        .insert(usage)
        .select(
          db
            .select(initialUsage(eligible, { subscriptionUsageCache: grant }))
            .from(eligible)
            .where(missing),
        )
        .onConflictDoNothing()
        .returning({ id: usage.id }),
    );
    const [claimed] = await db
      .with(eligible, reserved, created)
      .select({ id: eligible.id })
      .from(eligible)
      .where(
        or(
          exists(db.select().from(reserved)),
          exists(db.select().from(created)),
        ),
      );
    signal.throwIfAborted();
    return claimed !== undefined;
  },
);

type ParsedUsageObservation =
  | {
      readonly kind: "published";
      readonly effectiveObservedAtMs: number;
      readonly observed: ObservedSubscription;
    }
  | {
      readonly kind: "rate_limited";
      readonly retryAfterMs: number;
    }
  | {
      readonly kind: "auth_rejected";
      readonly effectiveObservedAtMs: number;
      readonly checkMetadata: boolean;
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
    case "codex_reset_credits":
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
        checkMetadata: true,
        clearTokenExpiresAt: true,
      };
    }
    case "antigravity_load_code_assist":
    case "antigravity_quota_summary": {
      if (body.httpStatus !== 403) {
        return null;
      }
      const isLoadCodeAssist = body.endpoint === "antigravity_load_code_assist";
      return {
        kind: "auth_rejected",
        effectiveObservedAtMs,
        checkMetadata: isLoadCodeAssist,
        warnLog: {
          message: "antigravity cloud code returned 403 during sandbox run",
          fields: {
            upstreamStatus: 403,
            upstreamMethod: isLoadCodeAssist
              ? "loadCodeAssist"
              : "retrieveUserQuotaSummary",
            upstreamReason: parseAntigravityCloudCodeForbiddenReason(
              body.responseBody,
            ),
          },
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
        observed: {
          snapshot: {},
          usage,
          startedAtMs: effectiveObservedAtMs,
        },
      };
    }
    case "codex_reset_credits": {
      const expiry = parseCodexResetCreditExpiry(
        responseBody,
        effectiveObservedAtMs,
      );
      if (expiry === undefined) {
        return null;
      }
      return {
        kind: "published",
        effectiveObservedAtMs,
        observed: {
          snapshot: {
            subscriptionResetCreditsNextExpiresAt: expiry,
          },
          usage: undefined,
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
    const [account] = await get(db$)
      .select(accountFields)
      .from(activeAgentRuns)
      .innerJoin(
        modelProviderAccounts,
        eq(modelProviderAccounts.id, activeAgentRuns.modelProviderId),
      )
      .leftJoin(usage, usageForBinding())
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
    if (!account) {
      return undefined;
    }
    return {
      scope: {
        orgId: args.firewallAuth.orgId,
        userId: args.firewallAuth.userId,
        accountId: account.id,
        providerType: args.providerType,
      },
      account,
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
      .select(accountFields)
      .from(modelProviderAccounts)
      .leftJoin(usage, usageForBinding())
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

function shouldIgnoreRunObservation(
  account: AccountRow,
  parsed: ParsedUsageObservation,
  nowMs: number,
  backoff: ReturnType<typeof activeUsageBackoff>,
): boolean {
  // Retry-After belongs to the bound account. A reset or token rotation can
  // invalidate older measurements and credentials while the 429 is in flight.
  if (parsed.kind === "rate_limited") {
    return parsed.retryAfterMs <= (backoff.usageRetryAfterMs ?? nowMs);
  }
  if (parsed.effectiveObservedAtMs < account.updatedAt.getTime()) {
    return true;
  }
  if (parsed.kind === "published") {
    // Each part of a partial report competes only with its own observation.
    return (
      parsed.effectiveObservedAtMs < (account.invalidatedAt?.getTime() ?? 0)
    );
  }
  // A profile-only Codex usage response also confirms the credential worked.
  const metadata = parsed.checkMetadata ? account.subscriptionUsageCache : null;
  const lastSuccess = Math.max(
    account.subscriptionUsageCache?.quotaObservedAtMs ?? 0,
    metadata?.creditObservedAtMs ?? 0,
    metadata?.profileObservedAtMs ?? 0,
  );
  return (
    backoff.usageAuthRetryAfterMs !== undefined ||
    parsed.effectiveObservedAtMs <= lastSuccess
  );
}

function notifyPersistedUsageObservation(args: {
  readonly scope: EligibleRunScope;
  readonly parsed: ParsedUsageObservation;
  readonly accountId: string;
}): void {
  const { scope, parsed, accountId } = args;
  if (parsed.kind === "auth_rejected" && parsed.warnLog) {
    L.warn(parsed.warnLog.message, {
      ...parsed.warnLog.fields,
      modelProviderAccountId: accountId,
      orgId: scope.orgId,
      providerType: scope.providerType,
      userId: scope.userId,
    });
  }
}

function unchangedBinding(scope: EligibleRunScope, account: AccountRow) {
  return and(
    connectedPersonalAccounts(scope, account.id),
    eq(modelProviderAccounts.type, scope.providerType),
    eq(modelProviderAccounts.needsReconnect, false),
    eq(accountFields.updatedAtText, account.updatedAtText),
    account.subscriptionUsageCache
      ? eq(
          modelProviderAccounts.subscriptionUsageCache,
          account.subscriptionUsageCache,
        )
      : isNull(modelProviderAccounts.subscriptionUsageCache),
  );
}

function unchangedUsageTimes(account: AccountRow) {
  return and(
    account.subscriptionUsageCachedAt
      ? eq(usage.subscriptionUsageCachedAt, account.subscriptionUsageCachedAt)
      : isNull(usage.subscriptionUsageCachedAt),
    account.invalidatedAt
      ? eq(usage.invalidatedAt, account.invalidatedAt)
      : isNull(usage.invalidatedAt),
  );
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
    const db = set(writeDb$);

    for (let attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt += 1) {
      const account =
        attempt === 0
          ? initialAccount
          : await set(loadConnectedProviderAccount$, scope, signal);
      if (
        !account ||
        account.externalAccountId !== initialAccount.externalAccountId
      ) {
        return { status: "ignored" };
      }
      const backoff = activeUsageBackoff(
        account.sharedUsageCache,
        account.subscriptionUsageCache,
        nowMs,
      );
      if (shouldIgnoreRunObservation(account, parsed, nowMs, backoff)) {
        return { status: "ignored" };
      }
      if (parsed.kind === "rate_limited") {
        backoff.usageRetryAfterMs = parsed.retryAfterMs;
      } else if (parsed.kind === "auth_rejected") {
        backoff.usageAuthRetryAfterMs = usageAuthRetryAfterMs(nowMs);
      }
      const cacheUpdate = subscriptionCacheUpdate({
        account,
        nowMs,
        observed: parsed.kind === "published" ? parsed.observed : undefined,
        backoff,
      });

      if (!cacheUpdate) {
        return { status: "ignored" };
      }
      const bindingMatches = unchangedBinding(scope, account);
      // A rejected token only affects this binding. Do not contend with
      // another member's observation or let its success mask the failure.
      if (parsed.kind === "auth_rejected") {
        const [rejected] = await db
          .update(modelProviderAccounts)
          .set({
            ...cacheUpdate.binding,
            ...(clearTokenExpiresAt && { tokenExpiresAt: null }),
          })
          .where(bindingMatches)
          .returning({ id: modelProviderAccounts.id });
        signal.throwIfAborted();
        if (!rejected) {
          continue;
        }
        notifyPersistedUsageObservation({
          scope,
          parsed,
          accountId: account.id,
        });
        return { status: "auth_rejected" };
      }

      // Lock in binding -> quota order. Recheck both snapshots inside one
      // statement, publishing local state only if the quota write wins.
      const binding = db.$with("reporting_binding").as(
        db
          .select({
            id: modelProviderAccounts.id,
            type: modelProviderAccounts.type,
            externalAccountId: modelProviderAccounts.externalAccountId,
          })
          .from(modelProviderAccounts)
          .where(bindingMatches)
          .for("no key update"),
      );
      const shared = cacheUpdate.shared;
      const published = db.$with("published_usage").as(
        account.usageId && account.sharedUsageCache
          ? db
              .update(usage)
              .set(shared)
              .where(
                and(
                  exists(db.select().from(binding)),
                  eq(usage.id, account.usageId),
                  eq(usage.subscriptionUsageCache, account.sharedUsageCache),
                  unchangedUsageTimes(account),
                ),
              )
              .returning({ id: usage.id })
          : db
              .insert(usage)
              .select(db.select(initialUsage(binding, shared)).from(binding))
              .onConflictDoNothing()
              .returning({ id: usage.id }),
      );
      const [updated] = await db
        .with(binding, published)
        .update(modelProviderAccounts)
        .set(cacheUpdate.binding)
        .where(
          and(
            eq(modelProviderAccounts.id, account.id),
            exists(db.select().from(published)),
          ),
        )
        .returning({ id: modelProviderAccounts.id });
      signal.throwIfAborted();
      if (!updated) {
        continue;
      }

      return { status: "published" };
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
