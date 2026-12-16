import { randomUUID } from "node:crypto";
import { HttpStatusError } from "@okouai/connectors/accept";
import { command } from "ccstate";
import type {
  ModelProviderListResponse,
  ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ModelProviderSubscriptionUsageCache } from "@okouai/db/jsonb-contracts/model-provider-account";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { and, eq, isNull, or, sql } from "drizzle-orm";
import { delay } from "signal-timers";

import {
  storedSubscription,
  subscriptionCacheUpdate,
  subscriptionResponse,
  subscriptionUsageDue,
  usageAuthRetryAfterMs,
} from "./subscription-usage-cache";
import {
  invalidateCodexResetCreditExpiry,
  prepareCodexEphemeralResetCreditExpiry,
  prepareCodexResetCreditExpiryRead,
} from "./codex-reset-credit-expiry.service";
import { readCodexEphemeralUsage$ } from "./codex-ephemeral-usage.service";
import { readAntigravityEphemeralUsage$ } from "./antigravity-ephemeral-usage.service";
import { readClaudeCodeEphemeralUsage$ } from "./claude-code-ephemeral-usage.service";
import {
  selectOfficialEphemeralRunnerTargets$,
  type EphemeralUsageMetrics,
} from "./ephemeral-subscription-usage-runner";
import { logger } from "../../lib/log";
import {
  now,
  nowDate,
  nowDateSql,
  timestampWithoutTimeZone,
} from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishPersonalModelProvidersChangedSafely } from "../external/realtime";
import type { RunnerControlTarget } from "../external/runner-control";
import { notFound } from "../../lib/error";
import { joinAll, settle, settleIncludingAbort } from "../utils";
import { resolveCurrentPersonalSubscriptionBundleForApi$ } from "./agent-webhook-firewall-auth.service";
import {
  AntigravityAccountUnavailable,
  refreshAntigravityAccessToken$,
} from "./antigravity-run-credential.service";
import {
  AntigravityCloudCodeForbiddenError,
  fetchAntigravitySubscriptionMetadata,
} from "./antigravity-usage.service";
import {
  fetchClaudeCodeSubscriptionMetadata,
  isClaudeCodeUsageRequestError,
} from "./claude-code-usage.service";
import {
  consumeCodexRateLimitResetCredit,
  fetchCodexUsageMetadata,
  isCodexUsageRequestError,
  type CodexRateLimitResetCreditOutcome,
} from "./codex-usage.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import { runSubscriptionQuery$ } from "./personal-subscription-refresh-persistence.service";
import type {
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  connectedPersonalAccounts,
  isPersonalSubscriptionProviderType,
  personalModelProviderAccountOrder,
  personalSubscriptionAccountsCiphertextsByIdFromRows,
  personalSubscriptionAccountsCiphertextsReadPlan,
  type PersonalSubscriptionAccountCiphertexts,
} from "./model-provider-account.service";

const L = logger("model-provider-subscription-usage.service");

const CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME = "CLAUDE_CODE_OAUTH_TOKEN";

const READ_TIMEOUT_MS = 30_000;
const MAX_CONCURRENT_LIST_MISSES = 2;
const OBSERVATION_DELAYS_MS = Object.freeze([75, 225, 600]);

interface SubscriptionMetadata {
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: Date | null;
  readonly subscriptionUsage?: SubscriptionUsageMetadata | null;
  readonly subscriptionCredits?: ModelProviderResponse["subscriptionCredits"];
  readonly subscriptionResetCredits?: number | null;
  readonly subscriptionResetCreditsNextExpiresAt?: Date | null;
}

function snapshotFields(
  metadata: SubscriptionMetadata,
): ModelProviderSubscriptionUsageCache {
  return {
    accountEmail: metadata.accountEmail ?? null,
    workspaceName: metadata.workspaceName ?? null,
    planType: metadata.planType ?? null,
    subscriptionResetPeriod: metadata.subscriptionResetPeriod ?? null,
    subscriptionNextResetAt:
      metadata.subscriptionNextResetAt?.toISOString() ?? null,
    subscriptionCredits: metadata.subscriptionCredits,
    subscriptionResetCredits: metadata.subscriptionResetCredits ?? null,
    subscriptionResetCreditsNextExpiresAt:
      metadata.subscriptionResetCreditsNextExpiresAt?.toISOString() ?? null,
  };
}

export function buildUsageCacheSnapshot(
  metadata: SubscriptionMetadata,
): ModelProviderSubscriptionUsageCache {
  function serialize(window: SubscriptionUsageWindowMetadata | null) {
    return window
      ? { ...window, resetAt: window.resetAt?.toISOString() ?? null }
      : null;
  }
  const fiveHour = metadata.subscriptionUsage?.fiveHour ?? null;
  const weekly = metadata.subscriptionUsage?.weekly ?? null;
  const modelWindows = (metadata.subscriptionUsage?.modelWindows ?? []).map(
    (window) => {
      return { ...window, resetAt: window.resetAt?.toISOString() ?? null };
    },
  );
  return {
    ...snapshotFields(metadata),
    subscriptionUsage:
      fiveHour || weekly || modelWindows.length > 0
        ? {
            fiveHour: serialize(fiveHour),
            weekly: serialize(weekly),
            ...(modelWindows.length > 0 ? { modelWindows } : {}),
          }
        : null,
  };
}

interface RefreshProviderArgs {
  readonly credentials: PersonalSubscriptionAccountCiphertexts;
  readonly featureSwitchContext: FeatureSwitchContext;
  readonly ephemeralRunnerTargets?: readonly RunnerControlTarget[];
  readonly codexMetrics?: EphemeralUsageMetrics;
  readonly antigravityMetrics?: EphemeralUsageMetrics;
  readonly claudeMetrics?: EphemeralUsageMetrics;
}

const readAntigravityUsage$ = command(
  async ({ set }, args: RefreshProviderArgs, signal: AbortSignal) => {
    const { account } = args.credentials;
    const scope = {
      orgId: account.orgId,
      userId: account.userId,
      accountId: account.id,
      featureSwitchContext: args.featureSwitchContext,
    };
    const useEphemeral = isFeatureEnabled(
      FeatureSwitchKey.SandboxSubscriptionUsage,
      args.featureSwitchContext,
    );
    const fetchMetadata = (accessToken: string) => {
      return useEphemeral
        ? set(
            readAntigravityEphemeralUsage$,
            {
              accessToken,
              runnerTargets: args.ephemeralRunnerTargets,
              metrics: args.antigravityMetrics,
            },
            signal,
          )
        : fetchAntigravitySubscriptionMetadata({ accessToken }, signal);
    };
    const grant = await set(
      refreshAntigravityAccessToken$,
      { ...scope, prefetchedCiphertexts: args.credentials },
      signal,
    );
    const first = await settle(fetchMetadata(grant.accessToken), signal);
    if (first.ok) {
      return first.value;
    }
    if (
      grant.refreshed ||
      !(first.error instanceof HttpStatusError) ||
      first.error.status !== 401
    ) {
      throw first.error;
    }
    // A cached access token can be revoked early. Renew against the current
    // stored grant once, preserving the existing reconnect behavior.
    const renewed = await set(
      refreshAntigravityAccessToken$,
      { ...scope, forceRefresh: true },
      signal,
    );
    return await fetchMetadata(renewed.accessToken);
  },
);

function credentialRequest(args: RefreshProviderArgs, key: string) {
  const { orgId, userId, type, id } = args.credentials.account;
  return {
    orgId,
    userId,
    key,
    providerKey: type,
    metadata: {
      sourceType: "model-provider" as const,
      sourceUserId: userId,
      sourceId: id,
      metadataKey: type,
    },
    featureSwitchContext: args.featureSwitchContext,
    prefetchedCiphertexts: args.credentials,
  };
}

// Provider reads produce observations only. The connected account row owns
// selection and reconnect state, even during token renewal.
const readProviderUsage$ = command(
  async (
    { set },
    args: RefreshProviderArgs,
    signal: AbortSignal,
  ): Promise<SubscriptionMetadata | null> => {
    const { account } = args.credentials;
    if (account.type === "antigravity") {
      const metadata = await set(readAntigravityUsage$, args, signal);
      return metadata ?? null;
    }

    if (account.type === "codex-oauth-token") {
      const owner = { orgId: account.orgId, userId: account.userId };
      const resetCreditRead = isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        args.featureSwitchContext,
      )
        ? {
            ephemeral: true as const,
            expiry: prepareCodexEphemeralResetCreditExpiry(owner, account),
          }
        : {
            ephemeral: false as const,
            readResetCreditExpiry: prepareCodexResetCreditExpiryRead(
              owner,
              account,
            ),
          };
      const bundle = await set(
        resolveCurrentPersonalSubscriptionBundleForApi$,
        credentialRequest(args, "CHATGPT_ACCESS_TOKEN"),
        signal,
      );
      if (bundle.status === "unavailable") {
        return null;
      }
      const accountId = bundle.values.get("CHATGPT_ACCOUNT_ID");
      const accessToken = bundle.values.get("CHATGPT_ACCESS_TOKEN");
      if (!accountId || !accessToken) {
        return null;
      }
      const idToken = bundle.values.get("CHATGPT_ID_TOKEN");
      if (resetCreditRead.ephemeral) {
        return await set(
          readCodexEphemeralUsage$,
          {
            accessToken,
            accountId,
            idToken,
            expiry: resetCreditRead.expiry,
            runnerTargets: args.ephemeralRunnerTargets,
            metrics: args.codexMetrics,
          },
          signal,
        );
      }
      return await fetchCodexUsageMetadata(
        {
          accessToken,
          accountId,
          idToken,
          readResetCreditExpiry: resetCreditRead.readResetCreditExpiry,
        },
        signal,
      );
    }

    if (account.type === "claude-code-oauth-token") {
      const bundle = await set(
        resolveCurrentPersonalSubscriptionBundleForApi$,
        credentialRequest(args, CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME),
        signal,
      );
      const accessToken =
        bundle.status === "available"
          ? bundle.values.get(CLAUDE_CODE_OAUTH_TOKEN_SECRET_NAME)
          : undefined;
      if (!accessToken) {
        return null;
      }
      if (
        isFeatureEnabled(
          FeatureSwitchKey.SandboxSubscriptionUsage,
          args.featureSwitchContext,
        )
      ) {
        return await set(
          readClaudeCodeEphemeralUsage$,
          {
            accessToken,
            runnerTargets: args.ephemeralRunnerTargets,
            metrics: args.claudeMetrics,
          },
          signal,
        );
      }
      const metadata = await fetchClaudeCodeSubscriptionMetadata(
        { accessToken },
        signal,
      );
      return metadata && (metadata.usageResolved || metadata.planType)
        ? metadata
        : null;
    }
    return null;
  },
);

type AccountRow = typeof modelProviderAccounts.$inferSelect;
type PendingRead = NonNullable<
  ModelProviderSubscriptionUsageCache["pendingRead"]
>;

interface SubscriptionRequest {
  readonly orgId: string;
  readonly userId: string;
  readonly accountId?: string;
  readonly forceRefresh: boolean;
  readonly featureSwitchContext?: FeatureSwitchContext;
}

// The same scope applies at admission and after I/O. Detail reads never
// enumerate or substitute another account.
const readSubscriptionAccounts$ = command(
  async ({ get }, request: SubscriptionRequest, signal: AbortSignal) => {
    const rows = await get(db$)
      .select()
      .from(modelProviderAccounts)
      .where(connectedPersonalAccounts(request, request.accountId))
      .orderBy(...personalModelProviderAccountOrder());
    signal.throwIfAborted();
    return rows.filter((row) => {
      return isPersonalSubscriptionProviderType(row.type);
    });
  },
);

function readInProgress(account: AccountRow, nowMs: number) {
  return (
    (account.subscriptionUsageCache?.pendingRead?.expiresAtMs ?? 0) > nowMs
  );
}

function subscriptionReadStatus(
  account: AccountRow,
  previous: AccountRow | undefined,
  nowMs: number,
) {
  if (account.needsReconnect) {
    return "unavailable";
  }
  if (!previous) {
    return "available";
  }
  // Every successful quota publication strictly advances subscriptionUsageCachedAt.
  if (
    account.subscriptionUsageCachedAt !== null &&
    account.subscriptionUsageCachedAt.getTime() !==
      previous.subscriptionUsageCachedAt?.getTime()
  ) {
    return "available";
  }
  const lastAttemptId = account.subscriptionUsageCache?.lastAttemptId;
  if (
    lastAttemptId !== undefined &&
    lastAttemptId !== previous.subscriptionUsageCache?.lastAttemptId
  ) {
    return "unavailable";
  }
  return readInProgress(account, nowMs) ? "pending" : "unavailable";
}

const startSubscriptionReads$ = command(
  async (
    { get, set },
    args: {
      readonly request: SubscriptionRequest;
      readonly candidates: readonly AccountRow[];
      readonly pendingRead: PendingRead;
      readonly featureSwitchContext?: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ) => {
    const { request, candidates, pendingRead } = args;
    const cache = modelProviderAccounts.subscriptionUsageCache;
    const cachedAt = modelProviderAccounts.subscriptionUsageCachedAt;
    const run = get(runSubscriptionQuery$);
    // Compare the exact state used to decide freshness, including an
    // in-progress read on an account without a successful quota observation.
    const started = await run(
      set(writeDb$)
        .update(modelProviderAccounts)
        .set({
          subscriptionUsageCache: sql`coalesce(${cache}, '{}'::jsonb) || ${sql.param({ pendingRead }, cache)}::jsonb`,
        })
        .where(
          and(
            connectedPersonalAccounts(request),
            eq(modelProviderAccounts.needsReconnect, false),
            or(
              ...candidates.map((account) => {
                return and(
                  eq(modelProviderAccounts.id, account.id),
                  eq(modelProviderAccounts.type, account.type),
                  account.subscriptionUsageCache
                    ? eq(cache, account.subscriptionUsageCache)
                    : isNull(cache),
                  account.subscriptionUsageCachedAt
                    ? eq(cachedAt, account.subscriptionUsageCachedAt)
                    : isNull(cachedAt),
                );
              }),
            ),
          ),
        )
        .returning({ id: modelProviderAccounts.id }),
      signal,
    );
    signal.throwIfAborted();
    if (!started.length) {
      return null;
    }

    const plan = personalSubscriptionAccountsCiphertextsReadPlan({
      orgId: request.orgId,
      userId: request.userId,
      accountIds: started.map(({ id }) => {
        return id;
      }),
    });
    const rows = await run(
      get(db$)
        .select(plan.columns)
        .from(plan.from)
        .leftJoin(plan.join.table, plan.join.on)
        .where(plan.where),
      signal,
    );
    signal.throwIfAborted();
    const featureSwitchContext =
      args.featureSwitchContext ??
      (await get(userFeatureSwitchContext(request.orgId, request.userId)));
    signal.throwIfAborted();
    return {
      credentials: personalSubscriptionAccountsCiphertextsByIdFromRows(rows),
      featureSwitchContext,
    };
  },
);

const refreshSubscription$ = command(
  async (
    { get, set },
    args: RefreshProviderArgs & {
      readonly request: SubscriptionRequest;
      readonly pendingRead: PendingRead;
    },
    signal: AbortSignal,
  ) => {
    // Use the snapshot read with this grant. It owns the attempt, including
    // when an empty account was rebound before admission.
    const { pendingRead, credentials, request } = args;
    const { account } = credentials;
    const result = await settle(set(readProviderUsage$, args, signal), signal);
    signal.throwIfAborted();
    if (
      !result.ok &&
      !(result.error instanceof AntigravityAccountUnavailable)
    ) {
      logRefreshProviderError(account, result.error);
    }
    const metadata = result.ok ? result.value : null;
    const nowMs = now();
    const codexAuthRejected =
      !result.ok &&
      account.type === "codex-oauth-token" &&
      isCodexUsageRequestError(result.error) &&
      result.error.status === 401;
    const antigravityForbidden =
      !result.ok && result.error instanceof AntigravityCloudCodeForbiddenError;
    const claudeAuthRejected =
      !result.ok &&
      account.type === "claude-code-oauth-token" &&
      isClaudeCodeUsageRequestError(result.error) &&
      (result.error.status === 401 || result.error.status === 403);
    const usageRetryAfterMs =
      codexAuthRejected || antigravityForbidden || claudeAuthRejected
        ? usageAuthRetryAfterMs(nowMs)
        : undefined;
    const update = {
      ...subscriptionCacheUpdate({
        account,
        readId: pendingRead.id,
        nowMs,
        observed: metadata
          ? {
              snapshot: snapshotFields(metadata),
              usage: metadata.subscriptionUsage,
              startedAtMs: pendingRead.startedAtMs,
            }
          : undefined,
        usageRetryAfterMs,
      }),
      // Clear tokenExpiresAt on Codex 401 so the hourly grouped refresh cron
      // reconciles this account's shared refresh_token group on its next run.
      ...(codexAuthRejected ? { tokenExpiresAt: null } : {}),
    };
    const cache = modelProviderAccounts.subscriptionUsageCache;
    // Reset, rebinding, Codex cron rotation, and terminal refresh failures
    // revoke the attempt. Same-grant Antigravity token renewal leaves it intact.
    const publish = set(writeDb$)
      .update(modelProviderAccounts)
      .set(update)
      .where(
        and(
          connectedPersonalAccounts(request, account.id),
          eq(modelProviderAccounts.type, account.type),
          eq(modelProviderAccounts.needsReconnect, false),
          sql`${cache}->'pendingRead'->>'id' = ${pendingRead.id}`,
          sql`${nowDateSql()} < ${timestampWithoutTimeZone(new Date(pendingRead.expiresAtMs))}::timestamp`,
        ),
      );
    const run = get(runSubscriptionQuery$);
    // Only an exact-ID read can use the committed row as its entire response.
    if (request.accountId !== undefined) {
      const [row] = await run(publish.returning(), signal);
      signal.throwIfAborted();
      return row;
    }
    await run(publish, signal);
    signal.throwIfAborted();
    return undefined;
  },
);

function logRefreshProviderError(account: AccountRow, error: unknown): void {
  const providerFields = {
    modelProviderAccountId: account.id,
    orgId: account.orgId,
    providerType: account.type,
    userId: account.userId,
  };
  if (isCodexUsageRequestError(error) && error.status === 503) {
    L.info("codex usage unavailable upstream", {
      status: error.status,
      ...providerFields,
    });
    return;
  }
  L.warn("failed to refresh personal model provider subscription usage", {
    error,
    ...(error instanceof AntigravityCloudCodeForbiddenError
      ? error.logFields
      : {}),
    ...providerFields,
  });
}

function hasOwnedPendingRead(
  credentials: PersonalSubscriptionAccountCiphertexts | undefined,
  pendingReadId: string,
): credentials is PersonalSubscriptionAccountCiphertexts {
  return (
    credentials !== undefined &&
    credentials.account.subscriptionUsageCache?.pendingRead?.id ===
      pendingReadId
  );
}

const refreshCandidateBatch$ = command(
  async (
    { set },
    args: {
      readonly request: SubscriptionRequest;
      readonly candidates: readonly AccountRow[];
      readonly startedAtMs: number;
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly ephemeralRunnerTargets?: readonly RunnerControlTarget[];
      readonly codexMetrics: EphemeralUsageMetrics;
      readonly antigravityMetrics: EphemeralUsageMetrics;
      readonly claudeMetrics: EphemeralUsageMetrics;
    },
    signal: AbortSignal,
  ): Promise<AccountRow | undefined> => {
    const {
      request,
      candidates,
      startedAtMs,
      featureSwitchContext,
      ephemeralRunnerTargets,
      codexMetrics,
      antigravityMetrics,
      claudeMetrics,
    } = args;
    const pendingRead: PendingRead = {
      id: randomUUID(),
      startedAtMs,
      expiresAtMs: startedAtMs + READ_TIMEOUT_MS,
    };
    const started = await set(
      startSubscriptionReads$,
      { request, candidates, pendingRead, featureSwitchContext },
      signal,
    );
    if (!started || now() >= pendingRead.expiresAtMs) {
      return undefined;
    }
    // Publish independently, so other requests can reuse early results.
    const reads: Promise<AccountRow | undefined>[] = [];
    for (const candidate of candidates) {
      const credentials = started.credentials.get(candidate.id);
      if (!hasOwnedPendingRead(credentials, pendingRead.id)) {
        continue;
      }
      reads.push(
        set(
          refreshSubscription$,
          {
            request,
            pendingRead,
            credentials,
            featureSwitchContext: started.featureSwitchContext,
            ephemeralRunnerTargets,
            codexMetrics,
            antigravityMetrics,
            claudeMetrics,
          },
          signal,
        ),
      );
    }
    const [firstDetail] = await joinAll(reads);
    signal.throwIfAborted();
    return firstDetail;
  },
);

// Bound multi-account list misses to two concurrent slots and claim each
// account just-in-time so queued accounts keep a full lease and abort cleanly
// without leaving unclaimed locks behind.
const refreshCandidatesBounded$ = command(
  async (
    { set },
    args: {
      readonly request: SubscriptionRequest;
      readonly candidates: readonly AccountRow[];
      readonly featureSwitchContext: FeatureSwitchContext;
      readonly ephemeralRunnerTargets?: readonly RunnerControlTarget[];
      readonly codexMetrics: EphemeralUsageMetrics;
      readonly antigravityMetrics: EphemeralUsageMetrics;
      readonly claudeMetrics: EphemeralUsageMetrics;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    let nextIndex = 0;
    const worker = async (): Promise<void> => {
      while (nextIndex < args.candidates.length) {
        signal.throwIfAborted();
        const candidate = args.candidates[nextIndex];
        nextIndex += 1;
        if (!candidate) {
          continue;
        }
        await set(
          refreshCandidateBatch$,
          { ...args, candidates: [candidate], startedAtMs: now() },
          signal,
        );
      }
    };
    await joinAll(
      Array.from({ length: MAX_CONCURRENT_LIST_MISSES }, () => {
        return worker();
      }),
    );
    signal.throwIfAborted();
  },
);

function logProviderRefreshSummary(args: {
  readonly providerLabel: "codex" | "antigravity" | "claude";
  readonly mode: "ephemeral" | "direct" | undefined;
  readonly metrics: EphemeralUsageMetrics;
  readonly dueCount: number;
  readonly forceRefresh: boolean;
  readonly listLatencyMs: number;
}): void {
  if (!args.mode) {
    return;
  }
  L.debug(`${args.providerLabel} subscription usage refresh summary`, {
    mode: args.mode,
    dueCount: args.dueCount,
    forceRefresh: args.forceRefresh,
    ...(args.mode === "ephemeral"
      ? {
          isolatedLaunches: args.metrics.isolatedLaunches,
          providerCalls: args.metrics.providerCalls,
        }
      : {}),
    listLatencyMs: args.listLatencyMs,
  });
}

function logProviderRefreshSummaries(args: {
  readonly due: ReadonlyMap<string, AccountRow>;
  readonly codexMode: "ephemeral" | "direct" | undefined;
  readonly antigravityMode: "ephemeral" | "direct" | undefined;
  readonly claudeMode: "ephemeral" | "direct" | undefined;
  readonly codexMetrics: EphemeralUsageMetrics;
  readonly antigravityMetrics: EphemeralUsageMetrics;
  readonly claudeMetrics: EphemeralUsageMetrics;
  readonly forceRefresh: boolean;
  readonly startedAtMs: number;
}): void {
  let codexDueCount = 0;
  let antigravityDueCount = 0;
  let claudeDueCount = 0;
  for (const account of args.due.values()) {
    if (account.type === "codex-oauth-token") {
      codexDueCount += 1;
    } else if (account.type === "antigravity") {
      antigravityDueCount += 1;
    } else if (account.type === "claude-code-oauth-token") {
      claudeDueCount += 1;
    }
  }
  const listLatencyMs = Math.max(0, now() - args.startedAtMs);
  logProviderRefreshSummary({
    providerLabel: "codex",
    mode: args.codexMode,
    metrics: args.codexMetrics,
    dueCount: codexDueCount,
    forceRefresh: args.forceRefresh,
    listLatencyMs,
  });
  logProviderRefreshSummary({
    providerLabel: "antigravity",
    mode: args.antigravityMode,
    metrics: args.antigravityMetrics,
    dueCount: antigravityDueCount,
    forceRefresh: args.forceRefresh,
    listLatencyMs,
  });
  logProviderRefreshSummary({
    providerLabel: "claude",
    mode: args.claudeMode,
    metrics: args.claudeMetrics,
    dueCount: claudeDueCount,
    forceRefresh: args.forceRefresh,
    listLatencyMs,
  });
}

const observeRefreshedSubscriptions$ = command(
  async (
    { set },
    args: {
      readonly request: SubscriptionRequest;
      readonly due: ReadonlyMap<string, AccountRow>;
    },
    signal: AbortSignal,
  ) => {
    // A list can change membership or selection during I/O. Read the whole
    // requested scope together, even if it started with just one account.
    // Only attempts due at admission can make this request wait.
    let rows = await set(readSubscriptionAccounts$, args.request, signal);
    for (const wait of OBSERVATION_DELAYS_MS) {
      const nowMs = now();
      const waiting = rows.some((account) => {
        return (
          subscriptionReadStatus(account, args.due.get(account.id), nowMs) ===
          "pending"
        );
      });
      if (!waiting) {
        break;
      }
      await delay(wait, { signal });
      rows = await set(readSubscriptionAccounts$, args.request, signal);
    }
    return rows.map(storedSubscription);
  },
);

const refreshDueSubscriptions$ = command(
  async (
    { get, set },
    args: {
      readonly request: SubscriptionRequest;
      readonly due: ReadonlyMap<string, AccountRow>;
      readonly startedAtMs: number;
    },
    signal: AbortSignal,
  ) => {
    const { request, due, startedAtMs } = args;
    // Prioritize active accounts before inactive siblings while preserving
    // personalModelProviderAccountOrder() within each tier.
    const candidates = Array.from(due.values())
      .filter((account) => {
        return !readInProgress(account, startedAtMs);
      })
      .sort((left, right) => {
        return left.isActive === right.isActive ? 0 : left.isActive ? -1 : 1;
      });

    const hasCodexCandidates = candidates.some((account) => {
      return account.type === "codex-oauth-token";
    });
    const hasAntigravityCandidates = candidates.some((account) => {
      return account.type === "antigravity";
    });
    const hasClaudeCandidates = candidates.some((account) => {
      return account.type === "claude-code-oauth-token";
    });
    const codexMetrics: EphemeralUsageMetrics = {
      isolatedLaunches: 0,
      providerCalls: 0,
    };
    const antigravityMetrics: EphemeralUsageMetrics = {
      isolatedLaunches: 0,
      providerCalls: 0,
    };
    const claudeMetrics: EphemeralUsageMetrics = {
      isolatedLaunches: 0,
      providerCalls: 0,
    };
    let codexMode: "ephemeral" | "direct" | undefined;
    let antigravityMode: "ephemeral" | "direct" | undefined;
    let claudeMode: "ephemeral" | "direct" | undefined;
    let detail: AccountRow | undefined;

    if (candidates.length > 0) {
      const featureSwitchContext =
        request.featureSwitchContext ??
        (await get(userFeatureSwitchContext(request.orgId, request.userId)));
      signal.throwIfAborted();
      const sandboxUsageEnabled = isFeatureEnabled(
        FeatureSwitchKey.SandboxSubscriptionUsage,
        featureSwitchContext,
      );
      if (hasCodexCandidates) {
        codexMode = sandboxUsageEnabled ? "ephemeral" : "direct";
      }
      if (hasAntigravityCandidates) {
        antigravityMode = sandboxUsageEnabled ? "ephemeral" : "direct";
      }
      if (hasClaudeCandidates) {
        claudeMode = sandboxUsageEnabled ? "ephemeral" : "direct";
      }
      const ephemeralRunnerTargets =
        sandboxUsageEnabled &&
        (hasCodexCandidates || hasAntigravityCandidates || hasClaudeCandidates)
          ? await set(selectOfficialEphemeralRunnerTargets$, signal)
          : undefined;

      if (
        candidates.length <= MAX_CONCURRENT_LIST_MISSES ||
        request.accountId !== undefined
      ) {
        detail = await set(
          refreshCandidateBatch$,
          {
            request,
            candidates,
            startedAtMs,
            featureSwitchContext,
            ephemeralRunnerTargets,
            codexMetrics,
            antigravityMetrics,
            claudeMetrics,
          },
          signal,
        );
      } else {
        await set(
          refreshCandidatesBounded$,
          {
            request,
            candidates,
            featureSwitchContext,
            ephemeralRunnerTargets,
            codexMetrics,
            antigravityMetrics,
            claudeMetrics,
          },
          signal,
        );
      }
    }

    logProviderRefreshSummaries({
      due,
      codexMode,
      antigravityMode,
      claudeMode,
      codexMetrics,
      antigravityMetrics,
      claudeMetrics,
      forceRefresh: request.forceRefresh,
      startedAtMs,
    });

    if (detail) {
      return [storedSubscription(detail)];
    }

    return await set(observeRefreshedSubscriptions$, { request, due }, signal);
  },
);

export const refreshPersonalModelProviderSubscriptionUsage$ = command(
  async (
    { set },
    request: SubscriptionRequest,
    signal: AbortSignal,
  ): Promise<ModelProviderListResponse> => {
    const rows = await set(readSubscriptionAccounts$, request, signal);
    const initial = rows.map(storedSubscription);
    const startedAtMs = now();
    const due = new Map<string, AccountRow>();
    for (const subscription of initial) {
      if (
        subscriptionUsageDue(subscription, startedAtMs, request.forceRefresh)
      ) {
        due.set(subscription.account.id, subscription.account);
      }
    }
    const current = due.size
      ? await set(
          refreshDueSubscriptions$,
          { request, due, startedAtMs },
          signal,
        )
      : initial;

    const nowMs = now();
    return {
      modelProviders: current.map((subscription) => {
        const { account } = subscription;
        const status = subscriptionReadStatus(
          account,
          due.get(account.id),
          nowMs,
        );
        return subscriptionResponse(
          subscription,
          status === "available",
          nowMs,
        );
      }),
    };
  },
);

type NotFoundResponse = ReturnType<typeof notFound>;

export const consumePersonalCodexRateLimitResetCredit$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly idempotencyKey: string;
      readonly modelProviderAccountId?: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly outcome: CodexRateLimitResetCreditOutcome;
      }
    | NotFoundResponse
  > => {
    const featureSwitchContext = await get(
      userFeatureSwitchContext(args.orgId, args.userId),
    );
    signal.throwIfAborted();

    const accessTokenResult = await set(
      resolveCurrentPersonalSubscriptionBundleForApi$,
      {
        orgId: args.orgId,
        userId: args.userId,
        key: "CHATGPT_ACCESS_TOKEN",
        providerKey: "codex-oauth-token",
        metadata: {
          sourceType: "model-provider",
          sourceUserId: args.userId,
          ...(args.modelProviderAccountId
            ? { sourceId: args.modelProviderAccountId }
            : {}),
          metadataKey: "codex-oauth-token",
        },
        featureSwitchContext,
      },
      signal,
    );
    signal.throwIfAborted();
    if (accessTokenResult.status === "unavailable") {
      if (!accessTokenResult.reconnectState) {
        return notFound("Resource not found");
      }
      throw new Error(
        "Codex access token unavailable for reset-credit request",
      );
    }

    const accountId = accessTokenResult.values.get("CHATGPT_ACCOUNT_ID");
    const accessToken = accessTokenResult.values.get("CHATGPT_ACCESS_TOKEN");
    if (!accountId || !accessToken) {
      return notFound("Resource not found");
    }

    // A read can start during consumption. Even if the response is lost,
    // the provider may have reset the quota. Revoke that read and its expiry.
    const invalidateUsage = async () => {
      invalidateCodexResetCreditExpiry(
        { orgId: args.orgId, userId: args.userId },
        { binding: args.modelProviderAccountId ?? null },
      );
      await set(writeDb$)
        .update(modelProviderAccounts)
        .set({
          subscriptionUsageCache: null,
          subscriptionUsageCachedAt: null,
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(modelProviderAccounts.orgId, args.orgId),
            eq(modelProviderAccounts.userId, args.userId),
            eq(modelProviderAccounts.type, "codex-oauth-token"),
            isNull(modelProviderAccounts.disconnectedAt),
            ...(args.modelProviderAccountId
              ? [eq(modelProviderAccounts.id, args.modelProviderAccountId)]
              : [eq(modelProviderAccounts.isActive, true)]),
          ),
        );
    };
    // Once sent, the reset is irreversible. Finish its cleanup before
    // propagating cancellation or the provider's error to the caller.
    const consumeAndInvalidate = async () => {
      const result = await settleIncludingAbort(
        consumeCodexRateLimitResetCredit(
          {
            accessToken,
            accountId,
            idempotencyKey: args.idempotencyKey,
          },
          signal,
        ),
      );
      await invalidateUsage();
      return result;
    };
    await invalidateUsage();
    signal.throwIfAborted();
    const result = await consumeAndInvalidate();
    signal.throwIfAborted();
    if (!result.ok) {
      throw result.error;
    }
    await publishPersonalModelProvidersChangedSafely(args.userId);
    signal.throwIfAborted();
    return result.value;
  },
);
