import {
  grokBillingResponseSchema,
  grokSettingsResponseSchema,
  type GrokUsageReport,
} from "@okouai/api-contracts/contracts/grok-usage";
import { whisper } from "@okouai/api-contracts/contracts/inner-voice";
import type {
  WebhookSubscriptionUsageRequest,
  WebhookSubscriptionUsageResponse,
} from "@okouai/api-contracts/contracts/webhooks";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  modelProviderAccounts,
  modelProviderSubscriptionUsage as usage,
} from "@okouai/db/schema/model-provider-account";
import { command, computed, type Computed } from "ccstate";
import {
  and,
  eq,
  exists,
  notExists,
  inArray,
  isNull,
  lte,
  or,
  sql,
} from "drizzle-orm";

import { object, string } from "zod";

import {
  initialUsage,
  matchesCodexMemberDigest,
  unchangedCodexMember,
  usageColumns,
  usageForBinding,
  visibleUsage,
  type AccountRow,
  type CodexMemberIdentity,
} from "./subscription-usage-storage";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
  zodDriverValueDecoder,
} from "../../lib/db-structured-result";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import type { FirewallAuth } from "../../types/auth";
import { db$, writeDb$ } from "../external/db";
import { safeJsonParse } from "../utils";
import {
  parseAntigravityCloudCodeForbiddenReason,
  parseAntigravityLoadCodeAssistJson,
  parseAntigravityQuotaSummaryJson,
} from "./antigravity-usage.service";
import { parseClaudeCodeUsageResponseJson } from "./claude-code-usage.service";
import { parseCodexResetCreditExpiry } from "./codex-reset-credit-expiry.service";
import { parseCodexUsageResponseJson } from "./codex-usage.service";
import {
  usageAuthRetryAfterMs,
  usageRateLimitRetryAfterMs,
} from "./subscription-usage-backoff";
import { connectedPersonalAccounts } from "./model-provider-account.service";
import type { ObservedSubscription } from "./model-provider-subscription-usage.types";
import {
  applySubscriptionObservation,
  isSubscriptionQuotaLow,
} from "./subscription-usage-snapshot";

const L = logger("runner-subscription-usage.service");

const grokObservationSchema = grokBillingResponseSchema.or(
  grokSettingsResponseSchema,
);
const GUEST_REFRESH_INTERVAL_MS = 5 * 60 * 1000;
const MAX_OBSERVATION_AGE_MS = 5 * 60 * 1000;
const MAX_FUTURE_CLOCK_SKEW_MS = 60_000;
// Bounded retry handles concurrent startup webhooks (e.g. repeated
// loadCodeAssist and retrieveUserQuotaSummary arriving milliseconds apart).
const MAX_CAS_ATTEMPTS = 3;

type SupportedWebhookProviderType =
  "claude-code-oauth-token" | "codex-oauth-token" | "antigravity" | "grok";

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
  grok_usage: "grok",
};

const bindingIdentity = Object.freeze({
  type: modelProviderAccounts.type,
  externalAccountId: modelProviderAccounts.externalAccountId,
  accountEmail: modelProviderAccounts.accountEmail,
});

// Date is sufficient for observation times, but the write guard must also
// distinguish account updates within the same millisecond.
const reportFields = Object.freeze({
  binding: {
    ...bindingIdentity,
    subscriptionUsageCache: modelProviderAccounts.subscriptionUsageCache,
    updatedAt: modelProviderAccounts.updatedAt,
  },
  shared: {
    id: usage.id,
    ...usageColumns(),
    invalidatedAt: usage.invalidatedAt,
  },
  updatedAtText: sql`${modelProviderAccounts.updatedAt}::text`.mapWith(
    pgTextDecoder,
  ),
});

interface ReportState {
  readonly binding: Pick<AccountRow, keyof typeof reportFields.binding>;
  readonly shared: Pick<
    typeof usage.$inferSelect,
    keyof typeof reportFields.shared
  > | null;
  readonly updatedAtText: string;
}

const codexMemberDigestColumn =
  sql`${activeAgentRuns.launchSnapshot}->>'codexMemberDigest'`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );

const codexBindingIdentitySchema = object({
  externalAccountId: string().nullable(),
  accountEmail: string().nullable(),
});

function qualifiedColumn(
  table: typeof activeAgentRuns | typeof modelProviderAccounts,
  column: { readonly name: string },
) {
  return sql`${table}.${sql.identifier(column.name)}`;
}

// Projected onto the heartbeat UPDATE only when checkSubscriptionUsage is true.
// Explicitly table-qualify columns because Drizzle omits table prefixes inside
// UPDATE ... RETURNING, and both tables define `model_provider_id`/`org_id`/`user_id`.
export function heartbeatSubscriptionMemberColumns() {
  return {
    codexMemberDigest: codexMemberDigestColumn,
    codexBindingIdentity: sql`CASE
      WHEN ${qualifiedColumn(activeAgentRuns, activeAgentRuns.status)} = 'running'
        AND ${qualifiedColumn(activeAgentRuns, activeAgentRuns.modelProvider)} = 'codex-oauth-token'
        AND ${qualifiedColumn(activeAgentRuns, activeAgentRuns.modelProviderCredentialScope)} = 'member'
        AND ${qualifiedColumn(activeAgentRuns, activeAgentRuns.modelProviderId)} IS NOT NULL
      THEN (
        SELECT jsonb_build_object(
          'externalAccountId', ${qualifiedColumn(modelProviderAccounts, modelProviderAccounts.externalAccountId)},
          'accountEmail', ${qualifiedColumn(modelProviderAccounts, modelProviderAccounts.accountEmail)}
        )
        FROM ${modelProviderAccounts}
        WHERE ${qualifiedColumn(modelProviderAccounts, modelProviderAccounts.id)} = ${qualifiedColumn(activeAgentRuns, activeAgentRuns.modelProviderId)}
          AND ${qualifiedColumn(modelProviderAccounts, modelProviderAccounts.orgId)} = ${qualifiedColumn(activeAgentRuns, activeAgentRuns.orgId)}
          AND ${qualifiedColumn(modelProviderAccounts, modelProviderAccounts.userId)} = ${qualifiedColumn(activeAgentRuns, activeAgentRuns.userId)}
          AND ${qualifiedColumn(modelProviderAccounts, modelProviderAccounts.type)} = 'codex-oauth-token'
          AND ${qualifiedColumn(modelProviderAccounts, modelProviderAccounts.disconnectedAt)} IS NULL
      )
    END`.mapWith(
      nullableDriverValueDecoder(
        zodDriverValueDecoder(codexBindingIdentitySchema.nullable()),
      ),
    ),
  };
}

interface EligibleRunScope {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId: string;
  readonly providerType: SupportedWebhookProviderType;
}

interface HeartbeatClaimScope extends EligibleRunScope {
  readonly codexMemberDigest?: string | null;
  readonly codexBindingIdentity?: CodexMemberIdentity | null;
}

// One statement per eligible heartbeat. Skip a busy account rather than
// waiting for a credential rotation or another refresh on the liveness path.
export const claimRunSubscriptionUsage$ = command(
  async (
    { set },
    scope: HeartbeatClaimScope,
    nowMs: number,
    signal: AbortSignal,
  ) => {
    let codexMember: CodexMemberIdentity | null = null;
    if (scope.providerType === "codex-oauth-token") {
      if (
        !scope.codexBindingIdentity ||
        !matchesCodexMemberDigest(
          scope.codexBindingIdentity,
          scope.codexMemberDigest,
        )
      ) {
        return false;
      }
      codexMember = scope.codexBindingIdentity;
    }
    const db = set(writeDb$);
    const cache = usage.subscriptionUsageCache;
    const cachedAt = usage.subscriptionUsageCachedAt;
    const cutoff = nowMs - GUEST_REFRESH_INTERVAL_MS;
    const eligible = db.$with("eligible_binding").as(
      db
        .select({
          id: modelProviderAccounts.id,
          ...bindingIdentity,
        })
        .from(modelProviderAccounts)
        .where(
          and(
            reportingAccount(scope),
            codexMember
              ? unchangedCodexMember({
                  type: scope.providerType,
                  ...codexMember,
                })
              : undefined,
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
  | ({ readonly kind: "published" } & ObservedSubscription)
  | {
      readonly kind: "rate_limited";
      readonly retryAfterMs: number;
    }
  | {
      readonly kind: "auth_rejected";
      readonly observedAtMs: number;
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
  observedAtMs: number,
): ParsedUsageObservation | null {
  switch (body.endpoint) {
    case "grok_usage":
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
        observedAtMs,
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
        observedAtMs,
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
  observedAtMs: number,
  nowMs: number,
): ParsedUsageObservation | null {
  switch (endpoint) {
    case "grok_usage": {
      const grokUsage = grokObservationSchema.safeParse(
        safeJsonParse(responseBody),
      ).data;
      return grokUsage ? { kind: "published", observedAtMs, grokUsage } : null;
    }
    case "claude_code_usage": {
      const usage = parseClaudeCodeUsageResponseJson(responseBody, nowMs);
      if (!usage) {
        return null;
      }
      return { kind: "published", observedAtMs, subscriptionUsage: usage };
    }
    case "codex_reset_credits": {
      const expiry = parseCodexResetCreditExpiry(responseBody, observedAtMs);
      if (expiry === undefined) {
        return null;
      }
      return {
        kind: "published",
        observedAtMs,
        subscriptionResetCreditsNextExpiresAt: expiry,
      };
    }
    case "codex_usage": {
      const parsed = parseCodexUsageResponseJson(
        responseBody,
        observedAtMs,
        nowMs,
      );
      if (!parsed) {
        return null;
      }
      return { kind: "published", observedAtMs, ...parsed };
    }
    case "antigravity_load_code_assist": {
      const parsed = parseAntigravityLoadCodeAssistJson(responseBody);
      if (!parsed.ok || parsed.planType === null) {
        return null;
      }
      return { kind: "published", observedAtMs, planType: parsed.planType };
    }
    case "antigravity_quota_summary": {
      const parsed = parseAntigravityQuotaSummaryJson(responseBody, nowMs);
      if (!parsed.ok || parsed.subscriptionUsage === null) {
        return null;
      }
      return {
        kind: "published",
        observedAtMs,
        subscriptionUsage: parsed.subscriptionUsage,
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

interface RunOwner {
  readonly runId: string;
  readonly orgId: string;
  readonly userId: string;
}

// The Run pins the binding. Changing the member's default during execution
// must not redirect either usage reports or a reminder to a different account.
function runningSubscription(owner: RunOwner) {
  return and(
    eq(activeAgentRuns.runId, owner.runId),
    eq(activeAgentRuns.status, "running"),
    eq(activeAgentRuns.orgId, owner.orgId),
    eq(activeAgentRuns.userId, owner.userId),
    eq(activeAgentRuns.modelProviderCredentialScope, "member"),
    eq(modelProviderAccounts.type, activeAgentRuns.modelProvider),
    connectedPersonalAccounts(owner),
  );
}

export function createSubscriptionUsageWhisper(owner$: Computed<RunOwner>) {
  return computed(async (get) => {
    const owner = get(owner$);
    const [row] = await get(db$)
      .select({
        binding: bindingIdentity,
        codexMemberDigest: codexMemberDigestColumn,
        cache: usage.subscriptionUsageCache,
      })
      .from(activeAgentRuns)
      .innerJoin(
        modelProviderAccounts,
        eq(modelProviderAccounts.id, activeAgentRuns.modelProviderId),
      )
      .innerJoin(usage, visibleUsage())
      .where(runningSubscription(owner))
      .limit(1);
    if (
      !row ||
      (row.binding.type === "codex-oauth-token" &&
        !matchesCodexMemberDigest(row.binding, row.codexMemberDigest)) ||
      !isSubscriptionQuotaLow(row.cache, now())
    ) {
      return null;
    }
    return whisper(
      "The current subscription is nearly out of quota. Wrap up now. Do not start new work. Save progress safely, summarize what you completed and verified, and note any unfinished work or blockers. Finish this turn normally.",
    ).prompt;
  });
}

const loadRunSubscription$ = command(
  async (
    { get },
    scope: EligibleRunScope & { readonly runId: string },
    signal: AbortSignal,
  ): Promise<
    (ReportState & { readonly codexMemberDigest: string | null }) | undefined
  > => {
    const [state] = await get(db$)
      .select({ ...reportFields, codexMemberDigest: codexMemberDigestColumn })
      .from(activeAgentRuns)
      .innerJoin(
        modelProviderAccounts,
        eq(modelProviderAccounts.id, activeAgentRuns.modelProviderId),
      )
      .leftJoin(usage, usageForBinding())
      .where(
        and(
          runningSubscription(scope),
          eq(activeAgentRuns.modelProvider, scope.providerType),
          eq(activeAgentRuns.modelProviderId, scope.accountId),
          eq(modelProviderAccounts.needsReconnect, false),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return state;
  },
);

function reportingAccount(scope: EligibleRunScope) {
  return and(
    connectedPersonalAccounts(scope, scope.accountId),
    eq(modelProviderAccounts.type, scope.providerType),
    eq(modelProviderAccounts.needsReconnect, false),
  );
}

const reloadSubscription$ = command(
  async (
    { get },
    scope: EligibleRunScope,
    signal: AbortSignal,
  ): Promise<ReportState | undefined> => {
    const [state] = await get(db$)
      .select(reportFields)
      .from(modelProviderAccounts)
      .leftJoin(usage, usageForBinding())
      .where(reportingAccount(scope))
      .limit(1);
    signal.throwIfAborted();
    return state;
  },
);

function shouldIgnoreRunObservation(
  { binding, shared }: ReportState,
  parsed: ParsedUsageObservation,
  nowMs: number,
): boolean {
  // A rate limit applies to the whole subscription even across a token rotation.
  if (parsed.kind === "rate_limited") {
    return (
      parsed.retryAfterMs <=
      Math.max(nowMs, shared?.subscriptionUsageCache.usageRetryAfterMs ?? 0)
    );
  }
  if (parsed.observedAtMs < binding.updatedAt.getTime()) {
    return true;
  }
  if (parsed.kind === "published") {
    // Each part of a partial report competes only with its own observation.
    return parsed.observedAtMs < (shared?.invalidatedAt?.getTime() ?? 0);
  }
  // A profile-only Codex usage response also confirms the credential worked.
  const cache = binding.subscriptionUsageCache;
  const metadata = parsed.checkMetadata ? cache : null;
  const lastSuccess = Math.max(
    cache?.quotaObservedAtMs ?? 0,
    metadata?.creditObservedAtMs ?? 0,
    metadata?.profileObservedAtMs ?? 0,
  );
  return (
    (cache?.usageAuthRetryAfterMs ?? 0) > nowMs ||
    parsed.observedAtMs <= lastSuccess
  );
}

function unchangedBinding(
  scope: EligibleRunScope,
  { binding, updatedAtText }: ReportState,
) {
  return and(
    reportingAccount(scope),
    eq(reportFields.updatedAtText, updatedAtText),
    unchangedCodexMember(binding),
    binding.subscriptionUsageCache
      ? eq(
          modelProviderAccounts.subscriptionUsageCache,
          binding.subscriptionUsageCache,
        )
      : isNull(modelProviderAccounts.subscriptionUsageCache),
  );
}

function unchangedUsage(shared: NonNullable<ReportState["shared"]>) {
  return and(
    eq(usage.id, shared.id),
    eq(usage.subscriptionUsageCache, shared.subscriptionUsageCache),
    shared.subscriptionUsageCachedAt
      ? eq(usage.subscriptionUsageCachedAt, shared.subscriptionUsageCachedAt)
      : isNull(usage.subscriptionUsageCachedAt),
    shared.invalidatedAt
      ? eq(usage.invalidatedAt, shared.invalidatedAt)
      : isNull(usage.invalidatedAt),
  );
}

const persistUsageObservation$ = command(
  async (
    { set },
    args: {
      readonly scope: EligibleRunScope;
      readonly initial: ReportState;
      readonly parsed: ParsedUsageObservation;
      readonly nowMs: number;
    },
    signal: AbortSignal,
  ): Promise<WebhookSubscriptionUsageResponse> => {
    const { scope, initial, parsed, nowMs } = args;
    const db = set(writeDb$);

    for (let attempt = 0; attempt < MAX_CAS_ATTEMPTS; attempt += 1) {
      const state =
        attempt === 0 ? initial : await set(reloadSubscription$, scope, signal);
      if (
        !state ||
        state.binding.externalAccountId !== initial.binding.externalAccountId ||
        (scope.providerType === "codex-oauth-token" &&
          state.binding.accountEmail !== initial.binding.accountEmail) ||
        shouldIgnoreRunObservation(state, parsed, nowMs)
      ) {
        return { status: "ignored" };
      }
      const { binding: account, shared } = state;
      const bindingMatches = unchangedBinding(scope, state);
      // A rejected token only affects this binding. Do not contend with
      // another member's observation or let its success mask the failure.
      if (parsed.kind === "auth_rejected") {
        const [rejected] = await db
          .update(modelProviderAccounts)
          .set({
            subscriptionUsageCache: {
              ...account.subscriptionUsageCache,
              usageAuthRetryAfterMs: usageAuthRetryAfterMs(nowMs),
            },
            ...(parsed.clearTokenExpiresAt && { tokenExpiresAt: null }),
          })
          .where(bindingMatches)
          .returning({ id: modelProviderAccounts.id });
        signal.throwIfAborted();
        if (!rejected) {
          continue;
        }
        if (parsed.warnLog) {
          L.warn(parsed.warnLog.message, {
            ...parsed.warnLog.fields,
            modelProviderAccountId: scope.accountId,
            orgId: scope.orgId,
            providerType: scope.providerType,
            userId: scope.userId,
          });
        }
        return { status: "auth_rejected" };
      }

      const update =
        parsed.kind === "rate_limited"
          ? {
              binding: null,
              shared: {
                subscriptionUsageCache: {
                  ...shared?.subscriptionUsageCache,
                  usageRetryAfterMs: parsed.retryAfterMs,
                },
              },
            }
          : applySubscriptionObservation(account, shared, parsed, nowMs);
      if (!update) {
        return { status: "ignored" };
      }

      // Lock in binding -> quota order. Recheck both snapshots inside one
      // statement, publishing local state only if the quota write wins.
      const binding = db.$with("reporting_binding").as(
        db
          .select({
            id: modelProviderAccounts.id,
            ...bindingIdentity,
          })
          .from(modelProviderAccounts)
          .where(bindingMatches)
          .for("no key update"),
      );
      const published = db.$with("published_usage").as(
        shared
          ? db
              .update(usage)
              .set(update.shared)
              .where(
                and(exists(db.select().from(binding)), unchangedUsage(shared)),
              )
              .returning({ id: usage.id })
          : db
              .insert(usage)
              .select(
                db.select(initialUsage(binding, update.shared)).from(binding),
              )
              .onConflictDoNothing()
              .returning({ id: usage.id }),
      );
      const write = db.with(binding, published);
      const [updated] = update.binding
        ? await write
            .update(modelProviderAccounts)
            .set(update.binding)
            .where(
              and(
                eq(modelProviderAccounts.id, scope.accountId),
                exists(db.select().from(published)),
              ),
            )
            .returning({ id: modelProviderAccounts.id })
        : await write.select({ id: published.id }).from(published);
      signal.throwIfAborted();
      if (!updated) {
        continue;
      }

      return { status: "published" };
    }

    return { status: "ignored" };
  },
);

export const publishGrokSignInPlan$ = command(
  async (
    { set },
    account: AccountRow,
    grokUsage: GrokUsageReport,
    signal: AbortSignal,
  ) => {
    const scope = {
      orgId: account.orgId,
      userId: account.userId,
      accountId: account.id,
      providerType: "grok",
    } as const;
    const initial = await set(reloadSubscription$, scope, signal);
    if (
      !initial ||
      initial.binding.externalAccountId !== account.externalAccountId
    ) {
      return;
    }
    // Bind this observation to the sign-in that supplied the token. A slow
    // settings response cannot supersede a later reconnect or Run report.
    const observedAtMs = account.updatedAt.getTime();
    await set(
      persistUsageObservation$,
      {
        scope,
        initial,
        parsed: { kind: "published", grokUsage, observedAtMs },
        nowMs: now(),
      },
      signal,
    );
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

    const scope = {
      runId: args.auth.runId,
      orgId: args.auth.orgId,
      userId: args.auth.userId,
      providerType: ENDPOINT_PROVIDER_TYPES[args.body.endpoint],
      accountId: args.body.accountId,
    };
    const initial = await set(loadRunSubscription$, scope, signal);
    if (
      !initial ||
      (scope.providerType === "grok" && !initial.binding.externalAccountId) ||
      (scope.providerType === "codex-oauth-token" &&
        !matchesCodexMemberDigest(initial.binding, initial.codexMemberDigest))
    ) {
      return { status: "ignored" };
    }

    return await set(
      persistUsageObservation$,
      { scope, initial, parsed, nowMs },
      signal,
    );
  },
);
