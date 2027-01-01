import { describe, expect, it } from "vitest";
import { grokUsageAt, grokUsageReportSchema } from "../grok-usage";
import { thirdPartySubscriptionsMainContract } from "../third-party-subscriptions";

const observedAt = new Date("2026-06-01T12:00:00Z");
const preview = {
  id: "dd5cd00c-399f-4d4b-a49c-093855ff3f43",
  label: "member@example.com",
  isActive: true,
};
const response = thirdPartySubscriptionsMainContract.list.responses[200];

describe("Grok account usage", () => {
  it("carries the CLI's included allowance and capture time across a stale list read", () => {
    // The account example from Grok CLI 2.0.31, with unrelated billing data.
    const report = grokUsageReportSchema.parse({
      status: "ok",
      plan: "Pro",
      period: "weekly",
      usedPercent: 42.5,
      resetsAt: "2026-06-08T00:00:00Z",
      payAsYouGo: { mode: "limited", usedCents: 50, limitCents: 100 },
      partialFailure: null,
    });
    expect(report).toStrictEqual({
      planType: "Pro",
      period: "weekly",
      usedPercent: 42.5,
      resetAt: new Date("2026-06-08T00:00:00Z"),
    });
    const usage = grokUsageAt(
      { ...report, observedAt },
      Date.parse("2026-06-03T00:00:00Z"),
    );
    const account = { ...preview, planType: report.planType, ...usage };
    expect(
      response.parse({ subscriptions: [], grokAccounts: [account] }),
    ).toStrictEqual({
      subscriptions: [],
      grokAccounts: [
        {
          ...preview,
          planType: "Pro",
          subscriptionUsage: {
            period: "weekly",
            usedPercent: 42.5,
            remainingPercent: 57.5,
            resetAt: "2026-06-08T00:00:00.000Z",
            observedAt: observedAt.toISOString(),
          },
        },
      ],
    });
  });

  it("can read the identity-only preview before a quota-aware API deploys", () => {
    const oldList = { subscriptions: [], grokAccounts: [preview] };
    expect(response.parse(oldList)).toStrictEqual(oldList);
  });

  it("removes exhausted monthly usage from the live window exactly at reset", () => {
    const plan = "Professional subscription (annual billing)";
    const report = grokUsageReportSchema.parse({
      status: "ok",
      plan,
      period: "monthly",
      usedPercent: 100,
      resetsAt: "2026-07-01T00:00:00+00:00",
    });
    expect(report.planType).toBe(plan);
    const reset = Date.parse("2026-07-01T00:00:00Z");
    const observation = { ...report, observedAt };
    const exhausted = {
      period: "monthly",
      usedPercent: 100,
      remainingPercent: 0,
      resetAt: "2026-07-01T00:00:00.000Z",
      observedAt: observedAt.toISOString(),
    };
    expect(grokUsageAt(observation, reset - 1)).toStrictEqual({
      subscriptionUsage: exhausted,
    });
    expect(grokUsageAt(observation, reset)).toStrictEqual({
      subscriptionUsage: null,
      subscriptionUsageBeforeReset: exhausted,
    });
  });

  it("distinguishes a partial reading from zero usage and leaves the period unknown", () => {
    const partial = grokUsageReportSchema.parse({
      status: "ok",
      plan: "Pro",
      period: null,
      usedPercent: null,
      partialFailure: "usage",
    });
    expect(
      grokUsageAt({ ...partial, observedAt }, observedAt.getTime()),
    ).toStrictEqual({
      subscriptionUsage: {
        period: null,
        usedPercent: null,
        remainingPercent: null,
        resetAt: null,
        observedAt: observedAt.toISOString(),
      },
    });
    const zero = grokUsageReportSchema.parse({ status: "ok", usedPercent: 0 });
    expect(
      grokUsageAt({ ...zero, observedAt }, observedAt.getTime()),
    ).toMatchObject({
      subscriptionUsage: { period: null, remainingPercent: 100, resetAt: null },
    });
  });

  it("ignores non-account, unavailable and invalid readings", () => {
    for (const input of [
      { status: "modelEndpoint" },
      { status: "noBillingData" },
      { status: "managedByTeam", usedPercent: 100 },
      { sessionId: "example", session: { inputTokens: 1000 }, turns: [] },
      { status: "ok", payAsYouGo: { mode: "unlimited", usedCents: 100 } },
      { status: "ok", usedPercent: -1 },
      { status: "ok", usedPercent: 101 },
      { status: "ok", period: "daily" },
      { status: "ok", resetsAt: "2026-06-08" },
      { status: "ok", resetsAt: "2026-06-08T00:00:00+08:00" },
    ]) {
      expect(grokUsageReportSchema.safeParse(input).success).toBe(false);
    }
  });
});
