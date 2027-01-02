import { describe, expect, it } from "vitest";
import { grokUsageAt, grokUsageReportSchema } from "../grok-usage";
import { modelProviderSubscriptionUsageSchema } from "../model-providers";
import { personalModelProvidersMainContract } from "../personal-model-providers";

const observedAt = new Date("2026-06-01T12:00:00Z");
const identity = {
  id: "dd5cd00c-399f-4d4b-a49c-093855ff3f43",
  type: "grok",
  framework: "grok",
  accountEmail: "member@example.com",
  needsReconnect: false,
  lastRefreshErrorCode: null,
  createdAt: observedAt.toISOString(),
  updatedAt: observedAt.toISOString(),
  isActive: true,
};
const response = personalModelProvidersMainContract.list.responses[200];

function readAccount(input: unknown, nowMs = observedAt.getTime()) {
  const report = grokUsageReportSchema.parse(input);
  const usage = modelProviderSubscriptionUsageSchema
    .nullable()
    .parse(report.subscriptionUsage);
  const account = {
    ...identity,
    planType: report.planType,
    ...grokUsageAt(
      usage,
      {
        subscriptionUsageCachedAt: observedAt,
        subscriptionResetPeriod: report.period,
        subscriptionNextResetAt: report.resetAt,
      },
      nowMs,
    ),
  };
  const result = response.parse({ modelProviders: [account] });
  return result.modelProviders[0];
}

describe("Grok account usage", () => {
  it("keeps the CLI's weekly allowance and capture time across a stale list read", () => {
    // The account example from Grok CLI 2.0.31, with unrelated billing data.
    const account = readAccount(
      {
        status: "ok",
        plan: "Pro",
        period: "weekly",
        usedPercent: 42.5,
        resetsAt: "2026-06-08T00:00:00Z",
        payAsYouGo: { mode: "limited", usedCents: 50, limitCents: 100 },
        partialFailure: null,
      },
      Date.parse("2026-06-03T00:00:00Z"),
    );
    expect(account).toStrictEqual({
      ...identity,
      planType: "Pro",
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: "2026-06-08T00:00:00.000Z",
      subscriptionUsageCachedAt: observedAt.toISOString(),
      subscriptionUsage: {
        fiveHour: null,
        weekly: {
          usedPercent: 42.5,
          remainingPercent: 57.5,
          resetAt: "2026-06-08T00:00:00.000Z",
          windowSeconds: 604_800,
        },
      },
    });
  });

  it("moves exhausted monthly usage to the prior window exactly at reset", () => {
    const plan = "Professional subscription (annual billing)";
    const input = {
      status: "ok",
      plan,
      period: "monthly",
      usedPercent: 100,
      resetsAt: "2026-07-01T00:00:00+00:00",
    };
    const reset = Date.parse("2026-07-01T00:00:00Z");
    const monthly = {
      usedPercent: 100,
      remainingPercent: 0,
      resetAt: "2026-07-01T00:00:00.000Z",
      windowSeconds: null,
    };
    const account = {
      ...identity,
      planType: plan,
      subscriptionUsageCachedAt: observedAt.toISOString(),
    };
    expect(readAccount(input, reset - 1)).toStrictEqual({
      ...account,
      subscriptionResetPeriod: "monthly",
      subscriptionNextResetAt: monthly.resetAt,
      subscriptionUsage: { fiveHour: null, weekly: null, monthly },
    });
    expect(readAccount(input, reset)).toStrictEqual({
      ...account,
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: null,
      subscriptionUsage: null,
      subscriptionUsageBeforeReset: {
        fiveHour: null,
        weekly: null,
        monthly,
        observedAt: observedAt.toISOString(),
      },
    });
  });

  it("preserves a partial plan without assigning an unscoped percentage to either window", () => {
    expect(
      readAccount({
        status: "ok",
        plan: "Pro",
        period: null,
        usedPercent: 100,
        partialFailure: "usage",
      }),
    ).toStrictEqual({
      ...identity,
      planType: "Pro",
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: null,
      subscriptionUsageCachedAt: observedAt.toISOString(),
      subscriptionUsage: null,
    });
  });

  it.each(["weekly", "monthly"])(
    "keeps the reported %s period without a reset time",
    (period) => {
      expect(
        readAccount({ status: "ok", period, usedPercent: 25 }),
      ).toMatchObject({
        subscriptionResetPeriod: period,
        subscriptionNextResetAt: null,
        subscriptionUsage: {
          [period]: { remainingPercent: 75, resetAt: null },
        },
      });
    },
  );

  it("keeps a reset time without inventing a period or balance", () => {
    const resetsAt = "2026-06-08T00:00:00.000Z";
    const report = { status: "ok", resetsAt };
    expect(readAccount(report)).toMatchObject({
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: resetsAt,
      subscriptionUsage: null,
    });
    expect(readAccount(report, Date.parse(resetsAt))).toMatchObject({
      subscriptionResetPeriod: null,
      subscriptionNextResetAt: null,
      subscriptionUsage: null,
    });
  });

  it("distinguishes unknown usage from zero within a known period", () => {
    const report = { status: "ok", period: "monthly" };
    expect(
      readAccount({ ...report, usedPercent: null })?.subscriptionUsage,
    ).toStrictEqual({
      fiveHour: null,
      weekly: null,
      monthly: {
        usedPercent: null,
        remainingPercent: null,
        resetAt: null,
        windowSeconds: null,
      },
    });
    expect(
      readAccount({ ...report, usedPercent: 0 })?.subscriptionUsage,
    ).toStrictEqual({
      fiveHour: null,
      weekly: null,
      monthly: {
        usedPercent: 0,
        remainingPercent: 100,
        resetAt: null,
        windowSeconds: null,
      },
    });
  });

  it("ignores non-account, unavailable and invalid readings", () => {
    for (const input of [
      { status: "modelEndpoint" },
      { status: "noBillingData" },
      { status: "managedByTeam", usedPercent: 100 },
      { sessionId: "example", session: { inputTokens: 1000 }, turns: [] },
      { status: "ok", payAsYouGo: { mode: "unlimited", usedCents: 100 } },
      { status: "ok", usedPercent: 42.5 },
      { status: "ok", period: "weekly", usedPercent: -1 },
      { status: "ok", period: "monthly", usedPercent: 101 },
      { status: "ok", period: "daily" },
      { status: "ok", resetsAt: "2026-06-08" },
      { status: "ok", resetsAt: "2026-06-08T00:00:00+08:00" },
    ]) {
      expect(grokUsageReportSchema.safeParse(input).success).toBe(false);
    }
  });
});
