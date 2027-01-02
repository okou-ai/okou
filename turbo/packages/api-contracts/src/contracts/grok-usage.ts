import {
  iso,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";
import type { ModelProviderResponse } from "./model-providers";

// Grok CLI 2.0.31, user-guide/17-sessions.md. Only the no-session
// `grok usage --json` result describes the account's plan allowance.
export const grokUsageReportSchema = object({
  status: literal("ok"),
  plan: string().trim().min(1).nullish(),
  period: zEnum(["weekly", "monthly"]).nullish(),
  usedPercent: number().min(0).max(100).nullish(),
  resetsAt: iso
    .datetime({ offset: true })
    .regex(/(?:Z|\+00:00)$/u)
    .nullish(),
})
  .refine((report) => {
    // A percentage alone cannot identify a weekly or monthly window.
    return (
      report.plan != null || report.period != null || report.resetsAt != null
    );
  })
  .transform((report) => {
    const period = report.period ?? null;
    const resetAt = report.resetsAt ? new Date(report.resetsAt) : null;
    const usedPercent = report.usedPercent ?? null;
    const window = {
      usedPercent,
      remainingPercent: usedPercent === null ? null : 100 - usedPercent,
      resetAt: resetAt?.toISOString() ?? null,
      windowSeconds: period === "weekly" ? 7 * 24 * 60 * 60 : null,
    };
    return {
      planType: report.plan ?? null,
      period,
      resetAt,
      subscriptionUsage: period
        ? {
            fiveHour: null,
            weekly: period === "weekly" ? window : null,
            ...(period === "monthly" && { monthly: window }),
          }
        : null,
    };
  });

export type GrokUsageReport = zInfer<typeof grokUsageReportSchema>;

export function grokUsageAt(
  usage: ModelProviderResponse["subscriptionUsage"],
  observation: {
    readonly subscriptionUsageCachedAt: Date | null;
    readonly subscriptionResetPeriod: string | null;
    readonly subscriptionNextResetAt: Date | null;
  } | null,
  nowMs: number,
) {
  // A single observation can report the period and reset time independently.
  const resetAt = observation?.subscriptionNextResetAt;
  const expired = resetAt != null && resetAt.getTime() <= nowMs;
  const observedAt =
    observation?.subscriptionUsageCachedAt?.toISOString() ?? null;
  const metadata = {
    subscriptionUsageCachedAt: observedAt,
    subscriptionResetPeriod: expired
      ? null
      : (observation?.subscriptionResetPeriod ?? null),
    subscriptionNextResetAt: expired ? null : (resetAt?.toISOString() ?? null),
  };
  const window = usage?.weekly ?? usage?.monthly;
  if (!window || !observedAt) {
    return { ...metadata, subscriptionUsage: null };
  }
  const current = usage?.weekly
    ? { fiveHour: null, weekly: window }
    : { fiveHour: null, weekly: null, monthly: window };
  return expired
    ? {
        ...metadata,
        subscriptionUsage: null,
        subscriptionUsageBeforeReset: { ...current, observedAt },
      }
    : { ...metadata, subscriptionUsage: current };
}
