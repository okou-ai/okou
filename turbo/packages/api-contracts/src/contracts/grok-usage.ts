import {
  iso,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
  type input as zInput,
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

const subscriptionTier = string()
  .trim()
  .min(1)
  .regex(/^\P{Cc}+$/u);

// The CLI can discover the tier before it requests any credits. Ignore all
// other settings, even if they look like billing data.
export const grokSettingsResponseSchema = object({
  subscription_tier: subscriptionTier,
})
  .transform<zInput<typeof grokUsageReportSchema>>(
    ({ subscription_tier: plan }) => {
      return { status: "ok", plan };
    },
  )
  .pipe(grokUsageReportSchema);

// Grok 1.0.122 reads /v1/billing?format=credits. The included usage
// period can reset before the invoice's billingPeriodEnd.
export const grokBillingResponseSchema = object({
  // An unavailable label must not discard a valid credit observation.
  subscription_tier: subscriptionTier.nullable().catch(null),
  config: object({
    creditUsagePercent: number().nullish(),
    currentPeriod: object({
      type: zEnum(["WEEKLY", "MONTHLY"])
        .transform((type) => {
          return type === "WEEKLY" ? "weekly" : "monthly";
        })
        .nullish(),
      end: string().nullish(),
    }).nullish(),
  }),
})
  .transform<zInput<typeof grokUsageReportSchema>>(
    ({ config, subscription_tier: plan }) => {
      return {
        status: "ok",
        plan,
        period: config.currentPeriod?.type,
        usedPercent: config.creditUsagePercent,
        resetsAt: config.currentPeriod?.end,
      };
    },
  )
  .pipe(grokUsageReportSchema);

export function grokUsageAt(
  usage: ModelProviderResponse["subscriptionUsage"],
  observedAt: Date | null | undefined,
  nowMs: number,
) {
  const subscriptionUsageCachedAt = observedAt?.toISOString() ?? null;
  const window = usage?.weekly ?? usage?.monthly;
  if (!window || !subscriptionUsageCachedAt) {
    return { subscriptionUsage: null, subscriptionUsageCachedAt };
  }
  const current = usage?.weekly
    ? { fiveHour: null, weekly: window }
    : { fiveHour: null, weekly: null, monthly: window };
  return window.resetAt && Date.parse(window.resetAt) <= nowMs
    ? {
        subscriptionUsage: null,
        subscriptionUsageCachedAt,
        subscriptionUsageBeforeReset: {
          ...current,
          observedAt: subscriptionUsageCachedAt,
        },
      }
    : { subscriptionUsage: current, subscriptionUsageCachedAt };
}
