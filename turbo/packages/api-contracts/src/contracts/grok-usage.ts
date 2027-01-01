import {
  iso,
  literal,
  number,
  object,
  string,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

const period = zEnum(["weekly", "monthly"]);
const percent = number().min(0).max(100);

// Grok CLI 2.0.31, user-guide/17-sessions.md. Only the no-session
// `grok usage --json` result describes the account's included allowance.
export const grokUsageReportSchema = object({
  status: literal("ok"),
  plan: string().trim().min(1).nullish(),
  period: period.nullish(),
  usedPercent: percent.nullish(),
  resetsAt: iso
    .datetime({ offset: true })
    .regex(/(?:Z|\+00:00)$/u)
    .nullish(),
})
  .transform((report) => {
    return {
      planType: report.plan ?? null,
      period: report.period ?? null,
      usedPercent: report.usedPercent ?? null,
      resetAt: report.resetsAt ? new Date(report.resetsAt) : null,
    };
  })
  .refine((report) => {
    return Object.values(report).some((value) => {
      return value !== null;
    });
  });

export type GrokUsageReport = zInfer<typeof grokUsageReportSchema>;

// A single period can have a known percentage even when its cadence is unknown.
export const grokUsageWindowSchema = object({
  period: period.nullable(),
  usedPercent: percent.nullable(),
  remainingPercent: percent.nullable(),
  resetAt: string().nullable(),
  observedAt: string(),
});

export function grokUsageAt(
  observation: {
    readonly period: string | null;
    readonly usedPercent: number | null;
    readonly resetAt: Date | null;
    readonly observedAt: Date;
  },
  nowMs: number,
) {
  const { usedPercent, resetAt, observedAt } = observation;
  const window = {
    period: period.safeParse(observation.period).data ?? null,
    usedPercent,
    remainingPercent: usedPercent === null ? null : 100 - usedPercent,
    resetAt: resetAt?.toISOString() ?? null,
    observedAt: observedAt.toISOString(),
  };
  return resetAt && resetAt.getTime() <= nowMs
    ? { subscriptionUsage: null, subscriptionUsageBeforeReset: window }
    : { subscriptionUsage: window };
}
