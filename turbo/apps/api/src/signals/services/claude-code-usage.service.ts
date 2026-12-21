import {
  array,
  number,
  object,
  string,
  unknown as zUnknown,
  type infer as zInfer,
} from "zod";
import { safeJsonParse } from "../utils";
import type {
  SubscriptionModelUsageWindowMetadata,
  SubscriptionUsageMetadata,
  SubscriptionUsageWindowMetadata,
} from "./model-provider-subscription-usage.types";
import {
  FIVE_HOUR_SECONDS,
  providerUsageWindow,
  WEEK_SECONDS,
} from "./subscription-usage-windows";

const windowSchema = object({
  utilization: number().nullish(),
  percent: number().nullish(),
  resets_at: string().nullish(),
});
const limitSchema = windowSchema.extend({
  kind: string(),
  scope: zUnknown().optional(),
});
const modelScopeSchema = object({
  model: object({
    id: string().nullish(),
    display_name: string().trim().min(1),
  }),
});
const quotaSchema = object({
  five_hour: windowSchema.nullish(),
  seven_day: windowSchema.nullish(),
  seven_day_opus: windowSchema.nullish(),
  seven_day_sonnet: windowSchema.nullish(),
  limits: array(zUnknown()).nullish(),
});
const usageSchema = quotaSchema.extend({ rate_limits: quotaSchema.nullish() });

function liveWindow(
  data: zInfer<typeof windowSchema> | null | undefined,
  windowSeconds: number,
  nowMs: number,
) {
  const usedPercent = data?.utilization ?? data?.percent;
  if (typeof usedPercent !== "number" || usedPercent < 0) {
    return null;
  }
  const resetAt = data?.resets_at ? new Date(data.resets_at) : null;
  if (
    resetAt &&
    (!Number.isFinite(resetAt.getTime()) || resetAt.getTime() <= nowMs)
  ) {
    return null;
  }
  return providerUsageWindow({ usedPercent, resetAt, windowSeconds });
}

function modelKey(id: string | null | undefined, label: string): string {
  const source = (id?.trim() || label).toLowerCase();
  return source.replace(/[^a-z0-9]+/gu, "-").replace(/^-+|-+$/gu, "") || source;
}

function parseLimits(limits: readonly unknown[], nowMs: number) {
  let fiveHour: SubscriptionUsageWindowMetadata | null = null;
  let weekly: SubscriptionUsageWindowMetadata | null = null;
  const models = new Map<string, SubscriptionModelUsageWindowMetadata>();

  // Limits can mix account-wide rows with model or surface scopes. Even an
  // inactive model (e.g. Fable) can have a measured, unexpired weekly limit.
  for (const raw of limits) {
    const entry = limitSchema.safeParse(raw);
    if (!entry.success) {
      continue;
    }
    const limit = entry.data;
    if (limit.kind === "session") {
      fiveHour ??= liveWindow(limit, FIVE_HOUR_SECONDS, nowMs);
    } else if (limit.kind === "weekly_all") {
      weekly ??= liveWindow(limit, WEEK_SECONDS, nowMs);
    } else if (limit.kind === "weekly_scoped") {
      const scope = modelScopeSchema.safeParse(limit.scope);
      const window = liveWindow(limit, WEEK_SECONDS, nowMs);
      if (scope.success && window) {
        const { id, display_name: label } = scope.data.model;
        const key = modelKey(id, label);
        if (!models.has(key)) {
          models.set(key, { key, label, ...window });
        }
      }
    }
  }

  return { fiveHour, weekly, models };
}

// Older responses may only include the individual weekly meters.
function legacyWeekly(usage: zInfer<typeof usageSchema>, nowMs: number) {
  let weekly: SubscriptionUsageWindowMetadata | null = null;
  for (const key of ["seven_day_opus", "seven_day_sonnet"] as const) {
    const window = liveWindow(
      usage.rate_limits?.[key] ?? usage[key],
      WEEK_SECONDS,
      nowMs,
    );
    if (window && (window.usedPercent ?? 0) > (weekly?.usedPercent ?? -1)) {
      weekly = window;
    }
  }
  return weekly;
}

/** Parse a successful /api/oauth/usage observation without trusting profile fields. */
export function parseClaudeCodeUsageResponseJson(
  json: string,
  nowMs: number,
): SubscriptionUsageMetadata | null {
  const parsed = usageSchema.safeParse(safeJsonParse(json));
  if (!parsed.success) {
    return null;
  }
  const usage = parsed.data;
  const nested = usage.rate_limits;
  const limits = parseLimits(nested?.limits ?? usage.limits ?? [], nowMs);
  const fiveHour =
    liveWindow(
      nested?.five_hour ?? usage.five_hour,
      FIVE_HOUR_SECONDS,
      nowMs,
    ) ?? limits.fiveHour;
  const weekly =
    liveWindow(nested?.seven_day ?? usage.seven_day, WEEK_SECONDS, nowMs) ??
    limits.weekly ??
    legacyWeekly(usage, nowMs);
  const { models } = limits;

  if (!fiveHour && !weekly && models.size === 0) {
    return null;
  }
  return {
    fiveHour,
    weekly,
    ...(models.size > 0 ? { modelWindows: [...models.values()] } : {}),
  };
}
