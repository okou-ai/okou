import { randomUUID } from "node:crypto";
import type {
  RunnerSubscriptionUsageClaimRequest,
  RunnerSubscriptionUsageClaimResponse,
  RunnerSubscriptionUsageCorroboratedBody,
  RunnerSubscriptionUsageCorroboratedWindow,
  RunnerSubscriptionUsageGuestResult,
  RunnerSubscriptionUsageGuestSnapshot,
  RunnerSubscriptionUsageGuestWindow,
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

const USED_PERCENT_TOLERANCE = 0.5;
const PERCENT_SUM_TOLERANCE = 0.05;
const ABSOLUTE_RESET_TOLERANCE_MS = 2000;
const RELATIVE_RESET_TOLERANCE_MS = 30_000;
const CREDIT_BALANCE_TOLERANCE = 1e-6;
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
      publishDisplayOnly: 0,
      publishCancelled: 0,
      publishAuthRejected: 0,
      publishForgedMismatch: 0,
      publishMissingCorroboration: 0,
      publishInvalidGuestResult: 0,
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

interface ValidatedGuestWindow {
  readonly metadata: SubscriptionUsageWindowMetadata;
  readonly resetAtMs: number | null;
}

function validateGuestWindow(
  window: RunnerSubscriptionUsageGuestWindow | null,
):
  | { readonly ok: true; readonly value: ValidatedGuestWindow | null }
  | { readonly ok: false } {
  if (window === null) {
    return { ok: true, value: null };
  }
  if (window.usedPercent === null && window.resetAt === null) {
    return { ok: false };
  }
  if (
    window.usedPercent !== null &&
    window.remainingPercent !== null &&
    Math.abs(window.usedPercent + window.remainingPercent - 100) >
      PERCENT_SUM_TOLERANCE
  ) {
    return { ok: false };
  }
  if ((window.usedPercent === null) !== (window.remainingPercent === null)) {
    return { ok: false };
  }
  let resetAt: Date | null = null;
  let resetAtMs: number | null = null;
  if (window.resetAt !== null) {
    const parsedMs = Date.parse(window.resetAt);
    if (!Number.isFinite(parsedMs)) {
      return { ok: false };
    }
    resetAt = new Date(parsedMs);
    resetAtMs = parsedMs;
  }
  return {
    ok: true,
    value: {
      metadata: {
        usedPercent: window.usedPercent,
        remainingPercent: window.remainingPercent,
        resetAt,
        windowSeconds: window.windowSeconds,
      },
      resetAtMs,
    },
  };
}

interface ValidatedGuestSnapshot {
  readonly snapshot: RunnerSubscriptionUsageGuestSnapshot;
  readonly fiveHour: ValidatedGuestWindow | null;
  readonly weekly: ValidatedGuestWindow | null;
}

function validateGuestResult(
  guestResult: RunnerSubscriptionUsageGuestResult | null | undefined,
): ValidatedGuestSnapshot | null {
  if (
    !guestResult ||
    guestResult.provider !== "codex" ||
    guestResult.status !== "ok" ||
    guestResult.snapshot === null ||
    guestResult.failure !== null
  ) {
    return null;
  }
  const { snapshot } = guestResult;
  // Running sandboxes always exclude reset-credit details; never accept a
  // guest claiming it fetched expiry details or supplying nextExpiresAt.
  if (
    snapshot.resetCredits &&
    (snapshot.resetCredits.detailsStatus === "fetched" ||
      snapshot.resetCredits.nextExpiresAt !== null)
  ) {
    return null;
  }
  const fiveHour = validateGuestWindow(snapshot.usage?.fiveHour ?? null);
  const weekly = validateGuestWindow(snapshot.usage?.weekly ?? null);
  if (!fiveHour.ok || !weekly.ok) {
    return null;
  }
  return {
    snapshot,
    fiveHour: fiveHour.value,
    weekly: weekly.value,
  };
}

interface CorroboratedSlotWindow {
  readonly usedPercent: number | null;
  readonly windowSeconds: number | null;
  readonly resetAtMs: number | null;
  readonly resetAtIsRelative: boolean;
}

function normalizeCorroboratedWindow(
  raw: RunnerSubscriptionUsageCorroboratedWindow | null | undefined,
  observedAtMs: number,
): CorroboratedSlotWindow | null {
  if (!raw) {
    return null;
  }
  const usedPercent =
    typeof raw.usedPercent === "number" && Number.isFinite(raw.usedPercent)
      ? Math.min(100, Math.max(0, raw.usedPercent))
      : null;
  let resetAtMs: number | null = null;
  let resetAtIsRelative = false;
  if (
    typeof raw.resetAtEpochSeconds === "number" &&
    Number.isFinite(raw.resetAtEpochSeconds) &&
    raw.resetAtEpochSeconds >= 0 &&
    raw.resetAtEpochSeconds <= MAX_RFC3339_EPOCH_SECONDS
  ) {
    resetAtMs = Math.trunc(raw.resetAtEpochSeconds) * 1000;
  } else if (
    typeof raw.resetAfterSeconds === "number" &&
    Number.isFinite(raw.resetAfterSeconds) &&
    raw.resetAfterSeconds >= 0
  ) {
    resetAtMs = observedAtMs + Math.trunc(raw.resetAfterSeconds) * 1000;
    resetAtIsRelative = true;
  }
  if (usedPercent === null && resetAtMs === null) {
    return null;
  }
  const windowSeconds =
    typeof raw.limitWindowSeconds === "number" &&
    Number.isFinite(raw.limitWindowSeconds) &&
    raw.limitWindowSeconds > 0
      ? Math.trunc(raw.limitWindowSeconds)
      : null;
  return {
    usedPercent,
    windowSeconds,
    resetAtMs,
    resetAtIsRelative,
  };
}

function windowDurationMatchesSlot(
  windowSeconds: number | null,
  targetSeconds: number,
): boolean {
  if (windowSeconds === null) {
    return false;
  }
  if (windowSeconds === targetSeconds) {
    return true;
  }
  return (
    windowSeconds % 60 !== 0 &&
    Math.trunc(windowSeconds / 60) * 60 === targetSeconds
  );
}

function selectCorroboratedSlot(
  targetSeconds: number,
  positional: CorroboratedSlotWindow | null,
  primary: CorroboratedSlotWindow | null,
  secondary: CorroboratedSlotWindow | null,
  observedAtMs: number,
): CorroboratedSlotWindow | null {
  const candidates: CorroboratedSlotWindow[] = [];
  for (const candidate of [primary, secondary]) {
    if (
      candidate &&
      windowDurationMatchesSlot(candidate.windowSeconds, targetSeconds)
    ) {
      candidates.push(candidate);
    }
  }
  if (
    candidates.length === 0 &&
    positional &&
    !windowDurationMatchesSlot(positional.windowSeconds, FIVE_HOUR_SECONDS) &&
    !windowDurationMatchesSlot(positional.windowSeconds, WEEK_SECONDS)
  ) {
    candidates.push(positional);
  }
  if (candidates.length === 0) {
    return null;
  }
  const isLive = (c: CorroboratedSlotWindow) => {
    return c.resetAtMs === null || c.resetAtMs > observedAtMs;
  };
  const hasPercent = (c: CorroboratedSlotWindow) => {
    return c.usedPercent !== null;
  };
  return (
    candidates.find((c) => {
      return isLive(c) && hasPercent(c);
    }) ??
    candidates.find(isLive) ??
    candidates.find(hasPercent) ??
    candidates[0] ??
    null
  );
}

function usedPercentCorroborates(
  guestUsed: number | null,
  hostUsed: number | null,
): boolean {
  if ((guestUsed === null) !== (hostUsed === null)) {
    return false;
  }
  if (guestUsed === null || hostUsed === null) {
    return true;
  }
  return Math.abs(guestUsed - hostUsed) <= USED_PERCENT_TOLERANCE;
}

function windowSecondsCorroborates(
  guestSeconds: number | null,
  hostSeconds: number | null,
): boolean {
  if ((guestSeconds === null) !== (hostSeconds === null)) {
    return false;
  }
  if (
    guestSeconds === null ||
    hostSeconds === null ||
    guestSeconds === hostSeconds
  ) {
    return true;
  }
  return hostSeconds % 60 !== 0 && Math.abs(guestSeconds - hostSeconds) < 60;
}

function resetAtCorroborates(
  guestResetMs: number | null,
  host: CorroboratedSlotWindow,
): boolean {
  const hostResetMs = host.resetAtMs;
  if ((guestResetMs === null) !== (hostResetMs === null)) {
    return false;
  }
  if (guestResetMs === null || hostResetMs === null) {
    return true;
  }
  const tolerance = host.resetAtIsRelative
    ? RELATIVE_RESET_TOLERANCE_MS
    : ABSOLUTE_RESET_TOLERANCE_MS;
  return Math.abs(guestResetMs - hostResetMs) <= tolerance;
}

function windowsCorroborate(
  guest: ValidatedGuestWindow | null,
  host: CorroboratedSlotWindow | null,
  observedAtMs: number,
): boolean {
  if (guest === null) {
    // Reject if the guest suppressed a live measured window observed by MITM.
    const hostHasLiveMeasuredWindow =
      host !== null &&
      host.usedPercent !== null &&
      (host.resetAtMs === null || host.resetAtMs > observedAtMs);
    return !hostHasLiveMeasuredWindow;
  }
  if (host === null) {
    return false;
  }
  return (
    usedPercentCorroborates(guest.metadata.usedPercent, host.usedPercent) &&
    windowSecondsCorroborates(
      guest.metadata.windowSeconds,
      host.windowSeconds,
    ) &&
    resetAtCorroborates(guest.resetAtMs, host)
  );
}

function normalizePlanType(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  if (!trimmed || trimmed.toLowerCase() === "unknown") {
    return null;
  }
  return trimmed;
}

function planTypeCorroborates(
  hostPlanType: string | null,
  guestPlanType: string | null,
): boolean {
  return (
    hostPlanType === null ||
    guestPlanType === null ||
    hostPlanType.toLowerCase() === guestPlanType.toLowerCase()
  );
}

type CorroboratedCredits = NonNullable<
  RunnerSubscriptionUsageCorroboratedBody["credits"]
>;

function creditsCorroborate(
  hostCredits: CorroboratedCredits | null,
  guestCredits: ValidatedGuestSnapshot["snapshot"]["credits"],
): boolean {
  if (hostCredits === null || guestCredits === null) {
    return true;
  }
  if (hostCredits.unlimited !== guestCredits.unlimited) {
    return false;
  }
  if ((hostCredits.balance === null) !== (guestCredits.balance === null)) {
    return false;
  }
  if (hostCredits.balance === null || guestCredits.balance === null) {
    return true;
  }
  return (
    Math.abs(hostCredits.balance - guestCredits.balance) <=
    CREDIT_BALANCE_TOLERANCE
  );
}

function resetCreditsCorroborate(
  hostCount: number | null,
  guestCount: number | null,
): boolean {
  return hostCount === null || guestCount === null || hostCount === guestCount;
}

function hasMeasuredQuotaWindows(
  fiveHour: SubscriptionUsageWindowMetadata | null,
  weekly: SubscriptionUsageWindowMetadata | null,
): boolean {
  const hasFiveHour =
    fiveHour !== null &&
    (fiveHour.usedPercent !== null || fiveHour.remainingPercent !== null);
  const hasWeekly =
    weekly !== null &&
    (weekly.usedPercent !== null || weekly.remainingPercent !== null);
  return hasFiveHour || hasWeekly;
}

function buildCorroboratedSnapshot(args: {
  readonly hostPlanType: string | null;
  readonly hostCredits: CorroboratedCredits | null;
  readonly hostResetCreditsCount: number | null;
  readonly fiveHour: SubscriptionUsageWindowMetadata | null;
  readonly weekly: SubscriptionUsageWindowMetadata | null;
}): ModelProviderSubscriptionUsageCache {
  const resetWindow = codexResetWindow(args.fiveHour, args.weekly);
  return {
    ...(args.hostPlanType !== null ? { planType: args.hostPlanType } : {}),
    ...(resetWindow
      ? {
          subscriptionResetPeriod: codexWindowPeriod(resetWindow.windowSeconds),
          subscriptionNextResetAt: resetWindow.resetAt?.toISOString() ?? null,
        }
      : {}),
    ...(args.hostCredits !== null
      ? {
          subscriptionCredits: {
            balance: args.hostCredits.balance,
            unlimited: args.hostCredits.unlimited,
          },
        }
      : {}),
    ...(args.hostResetCreditsCount !== null
      ? { subscriptionResetCredits: args.hostResetCreditsCount }
      : {}),
  };
}

interface CorroboratedPublishInput {
  readonly snapshot: ModelProviderSubscriptionUsageCache;
  readonly usage: SubscriptionUsageMetadata | null;
  readonly corroboratedResetCreditsCount: number | null;
  readonly hasMeasuredQuota: boolean;
}

function corroborateVerifiedBody(
  guest: ValidatedGuestSnapshot,
  hostBody: RunnerSubscriptionUsageCorroboratedBody,
  observedAtMs: number,
): CorroboratedPublishInput | null {
  const primary = normalizeCorroboratedWindow(
    hostBody.primaryWindow,
    observedAtMs,
  );
  const secondary = normalizeCorroboratedWindow(
    hostBody.secondaryWindow,
    observedAtMs,
  );
  const hostFiveHour = selectCorroboratedSlot(
    FIVE_HOUR_SECONDS,
    primary,
    primary,
    secondary,
    observedAtMs,
  );
  const hostWeekly = selectCorroboratedSlot(
    WEEK_SECONDS,
    secondary,
    primary,
    secondary,
    observedAtMs,
  );

  if (
    !windowsCorroborate(guest.fiveHour, hostFiveHour, observedAtMs) ||
    !windowsCorroborate(guest.weekly, hostWeekly, observedAtMs)
  ) {
    return null;
  }

  const hostPlanType = normalizePlanType(hostBody.planType);
  const hostCredits = hostBody.credits ?? null;
  const hostResetCreditsCount = hostBody.resetCreditsAvailableCount ?? null;
  if (
    !planTypeCorroborates(
      hostPlanType,
      normalizePlanType(guest.snapshot.planType),
    ) ||
    !creditsCorroborate(hostCredits, guest.snapshot.credits) ||
    !resetCreditsCorroborate(
      hostResetCreditsCount,
      guest.snapshot.resetCredits?.availableCount ?? null,
    )
  ) {
    return null;
  }

  const fiveHour = guest.fiveHour?.metadata ?? null;
  const weekly = guest.weekly?.metadata ?? null;
  return {
    snapshot: buildCorroboratedSnapshot({
      hostPlanType,
      hostCredits,
      hostResetCreditsCount,
      fiveHour,
      weekly,
    }),
    usage: fiveHour || weekly ? { fiveHour, weekly } : null,
    corroboratedResetCreditsCount: hostResetCreditsCount,
    hasMeasuredQuota: hasMeasuredQuotaWindows(fiveHour, weekly),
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
      readonly validatedGuest: ValidatedGuestSnapshot;
      readonly hostObservation: NonNullable<
        RunnerSubscriptionUsagePublishRequest["hostObservation"]
      >;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const { owned, validatedGuest, hostObservation } = args;
    if (!hostObservation.body) {
      return await set(
        publishFailureOutcome$,
        {
          orgId: owned.orgId,
          userId: owned.userId,
          account: owned.account,
          readId: owned.readId,
          expiresAtMs: owned.expiresAtMs,
          nowMs: owned.nowMs,
          reason: "missing_corroboration",
          counter: "publishMissingCorroboration",
        },
        signal,
      );
    }
    const corroborated = corroborateVerifiedBody(
      validatedGuest,
      hostObservation.body,
      hostObservation.observedAtMs,
    );
    if (!corroborated) {
      return await set(
        publishFailureOutcome$,
        {
          orgId: owned.orgId,
          userId: owned.userId,
          account: owned.account,
          readId: owned.readId,
          expiresAtMs: owned.expiresAtMs,
          nowMs: owned.nowMs,
          reason: "forged_mismatch",
          counter: "publishForgedMismatch",
        },
        signal,
      );
    }

    const update = subscriptionCacheUpdate({
      account: owned.account,
      readId: owned.readId,
      nowMs: owned.nowMs,
      observed: {
        snapshot: corroborated.snapshot,
        usage: corroborated.usage,
        startedAtMs: owned.startedAtMs,
        preserveLiveResetCreditExpiry: true,
        preserveUncorroboratedCredits: true,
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
    if (corroborated.corroboratedResetCreditsCount === 0) {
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
        corroborated.hasMeasuredQuota
          ? MIN_NEXT_CHECK_DELAY_MS
          : FAILED_PUBLISH_RETRY_DELAY_MS,
      ),
    };
  },
);

const publishDisplayOnlySnapshot$ = command(
  async (
    { set },
    args: {
      readonly owned: OwnedPublishContext;
      readonly validatedGuest: ValidatedGuestSnapshot;
    },
    signal: AbortSignal,
  ): Promise<RunnerSubscriptionUsagePublishResponse> => {
    const { owned, validatedGuest } = args;
    // HTTP 200 corroborated on exact bound credentials, bodyVerified === false:
    // update expiring display quota windows only; never touch durable columns
    // or authoritative credit/reset-credit state.
    const fiveHour = validatedGuest.fiveHour?.metadata ?? null;
    const weekly = validatedGuest.weekly?.metadata ?? null;
    if (!hasMeasuredQuotaWindows(fiveHour, weekly)) {
      return await set(
        publishFailureOutcome$,
        {
          orgId: owned.orgId,
          userId: owned.userId,
          account: owned.account,
          readId: owned.readId,
          expiresAtMs: owned.expiresAtMs,
          nowMs: owned.nowMs,
          reason: "missing_corroboration",
          counter: "publishMissingCorroboration",
        },
        signal,
      );
    }

    const update = subscriptionCacheUpdate({
      account: owned.account,
      readId: owned.readId,
      nowMs: owned.nowMs,
      observed: {
        snapshot: {},
        usage: { fiveHour, weekly },
        startedAtMs: owned.startedAtMs,
        displayOnly: true,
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
    recordTelemetry("publishDisplayOnly");
    return {
      published: true,
      reason: "published_display_only",
      nextCheckAtMs: clampNextCheckAtMs(
        nextSubscriptionUsageCheckAtMs(
          storedSubscription(updated),
          owned.nowMs,
        ),
        owned.nowMs,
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
    // tokenExpiresAt; guest-only 401 claims are treated as ordinary failures.
    if (body.hostObservation?.httpStatus === 401) {
      return await fail("auth_rejected", "publishAuthRejected", true);
    }
    if (body.outcome === "failed") {
      return await fail("failed", "publishFailed");
    }
    if (body.hostObservation?.httpStatus !== 200) {
      return await fail("missing_corroboration", "publishMissingCorroboration");
    }
    const validatedGuest = validateGuestResult(body.guestResult);
    if (!validatedGuest) {
      return await fail("invalid_guest_result", "publishInvalidGuestResult");
    }
    if (body.hostObservation.bodyVerified) {
      return await set(
        publishVerifiedSnapshot$,
        { owned, validatedGuest, hostObservation: body.hostObservation },
        signal,
      );
    }
    return await set(
      publishDisplayOnlySnapshot$,
      { owned, validatedGuest },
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
