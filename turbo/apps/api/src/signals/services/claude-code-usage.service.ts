import { accept, HttpStatusError } from "@okouai/connectors/accept";
import {
  boolean,
  number,
  object,
  string,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";

import { now } from "../../lib/time";
import { settle, startUntrackedBestEffortCleanup } from "../utils";
import type {
  SubscriptionModelUsageWindowMetadata,
  SubscriptionUsageMetadata,
} from "./model-provider-subscription-usage.types";
import {
  usageAuthRetryAfterMs,
  usageRateLimitRetryAfterMs,
} from "./subscription-usage-backoff";
import {
  CLAUDE_CODE_PROFILE_URL,
  CLAUDE_CODE_USAGE_URL,
  claudeCodeProfileHeaders,
  claudeCodeUsageHeaders,
} from "./subscription-usage-cli-requests";
import {
  FIVE_HOUR_SECONDS,
  fixedWindowReset,
  providerUsageWindow,
  selectLiveWindow,
  WEEK_SECONDS,
} from "./subscription-usage-windows";

type ClaudeCodeUsageEndpoint = "profile" | "usage";

interface ClaudeCodeUsageRequestError extends Error {
  readonly name: "ClaudeCodeUsageRequestError";
  readonly endpoint: ClaudeCodeUsageEndpoint;
  readonly status: number;
  readonly retryAfter: string | null;
}

class ClaudeCodeSubscriptionReadError extends Error {
  readonly profileError: unknown;
  readonly usageError: unknown;

  constructor(args: {
    readonly profileError: unknown;
    readonly usageError: unknown;
  }) {
    super("Claude Code profile and usage requests failed");
    this.name = "ClaudeCodeSubscriptionReadError";
    this.profileError = args.profileError;
    this.usageError = args.usageError;
  }
}

function createClaudeCodeUsageRequestError(
  endpoint: ClaudeCodeUsageEndpoint,
  status: number,
  retryAfter: string | null,
): ClaudeCodeUsageRequestError {
  const err = new Error(
    `Claude Code ${endpoint} request failed with status ${status}`,
  );
  err.name = "ClaudeCodeUsageRequestError";
  return Object.assign(err, {
    endpoint,
    status,
    retryAfter,
  }) as ClaudeCodeUsageRequestError;
}

function isClaudeCodeUsageRequestError(
  v: unknown,
): v is ClaudeCodeUsageRequestError {
  return v instanceof Error && v.name === "ClaudeCodeUsageRequestError";
}

export function claudeCodeUsageRetryAfterMs(
  error: unknown,
  nowMs: number,
): number | undefined {
  if (error instanceof ClaudeCodeSubscriptionReadError) {
    return (
      claudeCodeUsageRetryAfterMs(error.usageError, nowMs) ??
      claudeCodeUsageRetryAfterMs(error.profileError, nowMs)
    );
  }
  if (!isClaudeCodeUsageRequestError(error)) {
    return undefined;
  }
  if (error.status === 401 || error.status === 403) {
    return usageAuthRetryAfterMs(nowMs);
  }
  if (error.status === 429) {
    return usageRateLimitRetryAfterMs(error.retryAfter, nowMs);
  }
  return undefined;
}

const usageWindowSchema = object({
  limit_window_seconds: number().nullable().optional(),
  resets_at: string().nullable().optional(),
  resetsAt: string().nullable().optional(),
  reset_at: string().nullable().optional(),
  resetAt: string().nullable().optional(),
  used_percentage: number().nullable().optional(),
  used_percent: number().nullable().optional(),
  usedPercentage: number().nullable().optional(),
  usedPercent: number().nullable().optional(),
  utilization: number().nullable().optional(),
  window_seconds: number().nullable().optional(),
}).passthrough();

const usageLimitModelScopeSchema = object({
  model: object({
    id: string().nullable().optional(),
    display_name: string().nullable().optional(),
    displayName: string().nullable().optional(),
  })
    .passthrough()
    .nullable()
    .optional(),
}).passthrough();

const usageLimitEntrySchema = usageWindowSchema
  .extend({
    kind: string().nullable().optional(),
    percent: number().nullable().optional(),
    // Parse scope per entry kind so non-object scopes on other limit entries
    // cannot discard valid session/weekly_all quotas.
    scope: zUnknown().optional(),
  })
  .passthrough();

const usageRateLimitsSchema = object({
  five_hour: usageWindowSchema.nullable().optional(),
  seven_day: usageWindowSchema.nullable().optional(),
  seven_day_opus: usageWindowSchema.nullable().optional(),
  seven_day_sonnet: usageWindowSchema.nullable().optional(),
  // Parse optional limits entries individually so an unrecognized entry cannot
  // discard valid quotas.
  limits: zUnknown().optional(),
}).passthrough();

const usageResponseSchema = usageRateLimitsSchema
  .extend({
    rate_limits: usageRateLimitsSchema.nullable().optional(),
  })
  .passthrough();

const profileResponseSchema = object({
  account: object({
    uuid: string().nullable().optional(),
    email: string().nullable().optional(),
    display_name: string().nullable().optional(),
    full_name: string().nullable().optional(),
    has_claude_max: boolean().nullable().optional(),
    has_claude_pro: boolean().nullable().optional(),
  })
    .passthrough()
    .nullable()
    .optional(),
  organization: object({
    uuid: string().nullable().optional(),
    name: string().nullable().optional(),
    organization_name: string().nullable().optional(),
    organization_type: string().nullable().optional(),
    rate_limit_tier: string().nullable().optional(),
  })
    .passthrough()
    .nullable()
    .optional(),
}).passthrough();

type ProfileResponse = zInfer<typeof profileResponseSchema>;
type UsageResponse = zInfer<typeof usageResponseSchema>;
type UsageWindow = zInfer<typeof usageWindowSchema>;
type UsageLimitEntry = zInfer<typeof usageLimitEntrySchema>;

interface ClaudeCodeSubscriptionMetadata {
  readonly externalAccountId?: string | null;
  readonly accountEmail?: string | null;
  readonly workspaceName?: string | null;
  readonly planType?: string | null;
  readonly subscriptionResetPeriod?: string | null;
  readonly subscriptionNextResetAt?: Date | null;
  readonly subscriptionUsage?: SubscriptionUsageMetadata | null;
  readonly usageResolved?: boolean;
  readonly usageError?: unknown;
}

function nonEmptyString(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed && trimmed.length > 0 ? trimmed : null;
}

function normalizePlanType(value: string): string {
  return value.replace(/^claude_/, "").replaceAll("_", " ");
}

// Anthropic renamed Max 5x to Max and Max 20x to Ultra, but the profile API
// still reports both as `claude_max` and only the rate-limit tier tells them
// apart.
function maxPlanType(rateLimitTier: string | null): string {
  return rateLimitTier?.endsWith("20x") ? "ultra" : "max";
}

function planTypeFromProfile(profile: ProfileResponse): string | null {
  const organizationType = nonEmptyString(
    profile.organization?.organization_type,
  );
  const rateLimitTier = nonEmptyString(profile.organization?.rate_limit_tier);

  if (organizationType === "claude_max") {
    return maxPlanType(rateLimitTier);
  }
  if (organizationType) {
    return normalizePlanType(organizationType);
  }
  if (profile.account?.has_claude_max) {
    return maxPlanType(rateLimitTier);
  }
  if (profile.account?.has_claude_pro) {
    return "pro";
  }
  return null;
}

function workspaceNameFromProfile(profile: ProfileResponse): string | null {
  return (
    nonEmptyString(profile.organization?.name) ??
    nonEmptyString(profile.organization?.organization_name) ??
    nonEmptyString(profile.account?.display_name) ??
    nonEmptyString(profile.account?.full_name)
  );
}

function nextResetAt(value: string | null | undefined): Date | null {
  const text = nonEmptyString(value);
  if (!text) {
    return null;
  }
  const date = new Date(text);
  return Number.isNaN(date.getTime()) ? null : date;
}

function nextResetAtFromWindow(
  window: UsageWindow | null | undefined,
): Date | null {
  return nextResetAt(
    window?.resets_at ??
      window?.resetsAt ??
      window?.reset_at ??
      window?.resetAt,
  );
}

function subscriptionUsageWindowFromClaudeWindow(
  window: UsageWindow | null | undefined,
  fallbackWindowSeconds: number,
) {
  if (!window) {
    return null;
  }
  return providerUsageWindow({
    usedPercent:
      window.utilization ??
      window.used_percentage ??
      window.used_percent ??
      window.usedPercentage ??
      window.usedPercent,
    resetAt: nextResetAtFromWindow(window),
    windowSeconds:
      window.limit_window_seconds ??
      window.window_seconds ??
      fallbackWindowSeconds,
  });
}

function subscriptionUsageWindowFromLimitEntry(
  entry: UsageLimitEntry,
  fallbackWindowSeconds: number,
) {
  return providerUsageWindow({
    usedPercent:
      entry.percent ??
      entry.utilization ??
      entry.used_percentage ??
      entry.used_percent ??
      entry.usedPercentage ??
      entry.usedPercent,
    resetAt: nextResetAtFromWindow(entry),
    windowSeconds:
      entry.limit_window_seconds ??
      entry.window_seconds ??
      fallbackWindowSeconds,
  });
}

function directOrNestedWindow(
  usage: UsageResponse,
  key: "five_hour" | "seven_day" | "seven_day_opus" | "seven_day_sonnet",
): UsageWindow | null | undefined {
  return usage.rate_limits?.[key] ?? usage[key];
}

function parseLimitEntries(raw: unknown): readonly UsageLimitEntry[] {
  if (!Array.isArray(raw)) {
    return [];
  }
  const entries: UsageLimitEntry[] = [];
  for (const item of raw) {
    const parsed = usageLimitEntrySchema.safeParse(item);
    if (parsed.success) {
      entries.push(parsed.data);
    }
  }
  return entries;
}

function directOrNestedLimits(
  usage: UsageResponse,
): readonly UsageLimitEntry[] {
  if (Array.isArray(usage.rate_limits?.limits)) {
    return parseLimitEntries(usage.rate_limits.limits);
  }
  return parseLimitEntries(usage.limits);
}

function normalizedModelWindowKey(
  id: string | null | undefined,
  label: string,
): string {
  const source = nonEmptyString(id) ?? label;
  const slug = source
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, "-")
    .replace(/^-+|-+$/gu, "");
  return slug.length > 0 ? slug : source.toLowerCase();
}

function claudeFiveHourWindow(
  usage: UsageResponse,
  limits: readonly UsageLimitEntry[],
  nowMs: number,
) {
  const rawFiveHour = subscriptionUsageWindowFromClaudeWindow(
    directOrNestedWindow(usage, "five_hour"),
    FIVE_HOUR_SECONDS,
  );
  const limitSessionWindows = limits
    .filter((entry) => {
      return entry.kind === "session";
    })
    .map((entry) => {
      return subscriptionUsageWindowFromLimitEntry(entry, FIVE_HOUR_SECONDS);
    })
    .filter((window) => {
      return window !== null;
    });

  return selectLiveWindow(
    rawFiveHour ? [rawFiveHour, ...limitSessionWindows] : limitSessionWindows,
    nowMs,
  );
}

function claudeWeeklyWindow(
  usage: UsageResponse,
  limits: readonly UsageLimitEntry[],
  nowMs: number,
) {
  const sevenDay = subscriptionUsageWindowFromClaudeWindow(
    directOrNestedWindow(usage, "seven_day"),
    WEEK_SECONDS,
  );
  const limitWeeklyAllWindows = limits
    .filter((entry) => {
      return entry.kind === "weekly_all";
    })
    .map((entry) => {
      return subscriptionUsageWindowFromLimitEntry(entry, WEEK_SECONDS);
    })
    .filter((window) => {
      return window !== null;
    });

  const candidates = [
    subscriptionUsageWindowFromClaudeWindow(
      directOrNestedWindow(usage, "seven_day_opus"),
      WEEK_SECONDS,
    ),
    subscriptionUsageWindowFromClaudeWindow(
      directOrNestedWindow(usage, "seven_day_sonnet"),
      WEEK_SECONDS,
    ),
  ].filter((window) => {
    return window !== null;
  });

  candidates.sort((left, right) => {
    return (
      (right.usedPercent ?? -1) - (left.usedPercent ?? -1) ||
      (left.resetAt?.getTime() ?? Number.MAX_SAFE_INTEGER) -
        (right.resetAt?.getTime() ?? Number.MAX_SAFE_INTEGER)
    );
  });

  return selectLiveWindow(
    [...(sevenDay ? [sevenDay] : []), ...limitWeeklyAllWindows, ...candidates],
    nowMs,
  );
}

function claudeModelWindows(
  limits: readonly UsageLimitEntry[],
  nowMs: number,
): readonly SubscriptionModelUsageWindowMetadata[] {
  const candidatesByKey = new Map<
    string,
    SubscriptionModelUsageWindowMetadata[]
  >();

  for (const entry of limits) {
    // Anthropic can return `is_active: false` on live weekly_scoped entries
    // (such as Fable) alongside valid `percent` and `resets_at` readings.
    if (entry.kind !== "weekly_scoped") {
      continue;
    }
    const parsedScope = usageLimitModelScopeSchema.safeParse(entry.scope);
    if (!parsedScope.success) {
      continue;
    }
    const model = parsedScope.data.model;
    const label = nonEmptyString(model?.display_name ?? model?.displayName);
    if (!label) {
      continue;
    }
    const rawWindow = subscriptionUsageWindowFromLimitEntry(
      entry,
      WEEK_SECONDS,
    );
    if (!rawWindow) {
      continue;
    }
    const key = normalizedModelWindowKey(model?.id, label);
    const candidate: SubscriptionModelUsageWindowMetadata = {
      key,
      label,
      ...rawWindow,
    };
    const existing = candidatesByKey.get(key);
    if (existing) {
      existing.push(candidate);
    } else {
      candidatesByKey.set(key, [candidate]);
    }
  }

  const modelWindows: SubscriptionModelUsageWindowMetadata[] = [];
  for (const candidates of candidatesByKey.values()) {
    const live = selectLiveWindow(candidates, nowMs);
    if (live) {
      modelWindows.push(live);
    }
  }

  return modelWindows;
}

function subscriptionUsageFromClaudeUsage(
  usage: UsageResponse,
  nowMs: number,
): SubscriptionUsageMetadata | null {
  const limits = directOrNestedLimits(usage);
  const fiveHour = claudeFiveHourWindow(usage, limits, nowMs);
  const weekly = claudeWeeklyWindow(usage, limits, nowMs);
  const modelWindows = claudeModelWindows(limits, nowMs);

  if (!fiveHour && !weekly && modelWindows.length === 0) {
    return null;
  }
  return {
    fiveHour,
    weekly,
    ...(modelWindows.length > 0 ? { modelWindows } : {}),
  };
}

async function fetchClaudeCodeJson(
  args: {
    readonly endpoint: ClaudeCodeUsageEndpoint;
    readonly url: string;
    readonly headers: Record<string, string>;
  },
  signal: AbortSignal,
): Promise<unknown> {
  const acceptedResponse = await settle(
    accept(
      fetch(args.url, {
        method: "GET",
        headers: args.headers,
        signal,
      }),
      [200],
    ),
    signal,
  );
  if (!acceptedResponse.ok) {
    const error = acceptedResponse.error;
    if (error instanceof HttpStatusError) {
      const retryAfter = error.response.headers.get("retry-after");
      if (error.response.body) {
        startUntrackedBestEffortCleanup(error.response.body.cancel());
      }
      throw createClaudeCodeUsageRequestError(
        args.endpoint,
        error.status,
        retryAfter,
      );
    }
    throw error;
  }

  return await acceptedResponse.value.json();
}

export async function fetchClaudeCodeProfileMetadata(
  args: {
    readonly accessToken: string;
  },
  signal: AbortSignal,
): Promise<
  Pick<
    ClaudeCodeSubscriptionMetadata,
    "externalAccountId" | "accountEmail" | "workspaceName" | "planType"
  >
> {
  const parsed = profileResponseSchema.safeParse(
    await fetchClaudeCodeJson(
      {
        endpoint: "profile",
        url: CLAUDE_CODE_PROFILE_URL,
        headers: claudeCodeProfileHeaders(args.accessToken),
      },
      signal,
    ),
  );
  if (!parsed.success) {
    throw new Error("Claude Code profile response shape unrecognized");
  }
  return {
    externalAccountId:
      parsed.data.account?.uuid && parsed.data.organization?.uuid
        ? `${parsed.data.account.uuid}:${parsed.data.organization.uuid}`
        : null,
    accountEmail:
      nonEmptyString(parsed.data.account?.email)?.toLowerCase() ?? null,
    workspaceName: workspaceNameFromProfile(parsed.data),
    planType: planTypeFromProfile(parsed.data),
  };
}

async function fetchUsageMetadata(
  args: {
    readonly accessToken: string;
  },
  signal: AbortSignal,
): Promise<
  Pick<
    ClaudeCodeSubscriptionMetadata,
    "subscriptionResetPeriod" | "subscriptionNextResetAt" | "subscriptionUsage"
  >
> {
  const parsed = usageResponseSchema.safeParse(
    await fetchClaudeCodeJson(
      {
        endpoint: "usage",
        url: CLAUDE_CODE_USAGE_URL,
        headers: claudeCodeUsageHeaders(args.accessToken),
      },
      signal,
    ),
  );
  if (!parsed.success) {
    throw new Error("Claude Code usage response shape unrecognized");
  }
  const subscriptionUsage = subscriptionUsageFromClaudeUsage(
    parsed.data,
    now(),
  );
  return {
    ...fixedWindowReset(
      subscriptionUsage?.fiveHour?.resetAt,
      subscriptionUsage?.weekly?.resetAt,
    ),
    ...(subscriptionUsage ? { subscriptionUsage } : {}),
  };
}

function hasMetadata(metadata: ClaudeCodeSubscriptionMetadata): boolean {
  return Object.values(metadata).some((value) => {
    return value !== undefined;
  });
}

export async function fetchClaudeCodeSubscriptionMetadata(
  args: {
    readonly accessToken: string;
  },
  signal: AbortSignal,
): Promise<ClaudeCodeSubscriptionMetadata | undefined> {
  const [profile, usage] = await Promise.allSettled([
    fetchClaudeCodeProfileMetadata(args, signal),
    fetchUsageMetadata(args, signal),
  ]);
  signal.throwIfAborted();

  if (profile.status === "rejected" && usage.status === "rejected") {
    throw new ClaudeCodeSubscriptionReadError({
      profileError: profile.reason,
      usageError: usage.reason,
    });
  }

  const metadata: ClaudeCodeSubscriptionMetadata = {
    ...(profile.status === "fulfilled" ? profile.value : {}),
    ...(usage.status === "fulfilled" ? usage.value : {}),
    ...(usage.status === "fulfilled"
      ? { usageResolved: true }
      : { usageError: usage.reason }),
  };

  return hasMetadata(metadata) ? metadata : undefined;
}
