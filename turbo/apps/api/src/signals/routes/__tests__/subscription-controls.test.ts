import { randomUUID } from "node:crypto";

import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import { meThirdPartySubscriptionsListRoutes } from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const deviceAuth = createAuthDeviceApiActions(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [
    ...meModelProviderAccountRoutes,
    ...meThirdPartySubscriptionsListRoutes,
    ...meModelProvidersUpsertRoutes,
  ],
});
const subscriptions = app(thirdPartySubscriptionsMainContract);
const subscription = app(personalSubscriptionsContract);
const accounts = app(personalModelProviderAccountsByIdContract);
const providers = app(personalModelProvidersMainContract);

const FIVE_HOURS = 5 * 60 * 60;
const WEEK = 7 * 24 * 60 * 60;

function user(overrides: Partial<ApiTestUser> = {}): ApiTestUser {
  const userId = overrides.userId ?? `user_${randomUUID()}`;
  return {
    userId,
    orgId: overrides.orgId ?? `org_${randomUUID()}`,
    orgRole: "org:admin",
    email: `${userId}@example.test`,
  };
}

function signIn(actor: ApiTestUser): void {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
}

function chatgptUsage(fiveHourUsed: number, weeklyUsed: number): void {
  const resetAt = Math.floor(now() / 1000) + 3600;
  server.use(
    http.get("https://chatgpt.com/backend-api/wham/usage", () => {
      return HttpResponse.json({
        plan_type: "pro",
        rate_limit: {
          primary_window: {
            used_percent: fiveHourUsed,
            limit_window_seconds: FIVE_HOURS,
            reset_at: resetAt,
          },
          secondary_window: {
            used_percent: weeklyUsed,
            limit_window_seconds: WEEK,
            reset_at: resetAt + 2 * 86_400,
          },
        },
      });
    }),
  );
}

function chatgptUsageWithResetCredits(available: number): void {
  const resetAt = Math.floor(now() / 1000) + 3600;
  server.use(
    http.get("https://chatgpt.com/backend-api/wham/usage", () => {
      return HttpResponse.json({
        plan_type: "pro",
        rate_limit: {
          primary_window: {
            used_percent: 75,
            limit_window_seconds: FIVE_HOURS,
            reset_at: resetAt,
          },
          secondary_window: {
            used_percent: 40,
            limit_window_seconds: WEEK,
            reset_at: resetAt + 2 * 86_400,
          },
        },
        rate_limit_reset_credits: { available_count: available },
      });
    }),
    http.get(
      "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits",
      () => {
        return HttpResponse.json({
          credits: Array.from({ length: available }, () => {
            return { status: "available", expires_at: null };
          }),
        });
      },
    ),
  );
}

function anthropic(usage: () => Response): void {
  server.use(
    http.get("https://api.anthropic.com/api/oauth/profile", () => {
      return HttpResponse.json({});
    }),
    http.get("https://api.anthropic.com/api/oauth/usage", () => {
      return usage();
    }),
  );
}

function claudeUsage(fiveHourUsed: number, weeklyUsed: number): Response {
  return HttpResponse.json({
    five_hour: {
      utilization: fiveHourUsed,
      resets_at: new Date(now() + 3_600_000).toISOString(),
    },
    seven_day: {
      utilization: weeklyUsed,
      resets_at: new Date(now() + 3 * 86_400_000).toISOString(),
    },
  });
}

/** Connect one Codex subscription through ChatGPT device authorization. */
async function connectCodex(actor: ApiTestUser, accountId: string) {
  mockCodexDeviceAuthProvider({
    accountId,
    workspaceName: `Workspace ${accountId}`,
    refreshToken: `rt_${accountId}_synthetic_high_entropy`,
  });
  const started = await deviceAuth.requestCodexStart(actor, "personal", [200], {
    mode: "add",
  });
  if (started.status !== 200) {
    throw new Error("Expected a started Codex sign-in");
  }
  const completed = await deviceAuth.requestCodexComplete(
    actor,
    started.body.sessionToken,
    [200],
  );
  if (!("status" in completed.body) || completed.body.status !== "complete") {
    throw new Error("Expected a completed Codex sign-in");
  }
  return completed.body.provider;
}

async function connectClaude(actor: ApiTestUser) {
  signIn(actor);
  return await accept(
    providers.upsert({
      headers,
      body: {
        type: "claude-code-oauth-token",
        secret: `sk-ant-oat01-${randomUUID()}`,
      },
    }),
    [201],
  );
}

async function listSubscriptions(actor: ApiTestUser, refresh = false) {
  signIn(actor);
  const listed = await accept(
    subscriptions.list({
      headers,
      ...(refresh ? { query: { refresh: "true" } } : {}),
    }),
    [200],
  );
  return listed.body.subscriptions;
}

async function ownerWithTwoCodexSubscriptions() {
  chatgptUsage(10, 20);
  const owner = user();
  const owned = await connectCodex(owner, `acct_${randomUUID()}`);
  await connectCodex(owner, `acct_${randomUUID()}`);
  return { owner, owned };
}

/** What another user observes about the owner's account and a random ID. */
async function observeAsOther(other: ApiTestUser, ownedId: string) {
  const list = await listSubscriptions(other);
  signIn(other);
  const read = async (id: string) => {
    const response = await accept(
      subscription.get({ headers, params: { id } }),
      [404],
    );
    return response.body;
  };
  const activate = async (id: string) => {
    const response = await accept(
      accounts.activate({ headers, params: { id }, body: {} }),
      [404],
    );
    return response.body;
  };
  return {
    list,
    ownedRead: await read(ownedId),
    randomRead: await read(randomUUID()),
    ownedActivation: await activate(ownedId),
    randomActivation: await activate(randomUUID()),
  };
}

describe("personal subscription controls", () => {
  it("subscription-controls-009 shows Claude Code usage windows but refuses a manual reset", async () => {
    anthropic(() => {
      return claudeUsage(12, 24);
    });
    const member = user();
    const connected = await connectClaude(member);

    signIn(member);
    const detail = await accept(
      subscription.get({ headers, params: { id: connected.body.provider.id } }),
      [200],
    );
    expect(detail.body.subscriptionResetSupported).toBeFalsy();
    expect(detail.body.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 88 },
      weekly: { remainingPercent: 76 },
    });
    await accept(
      accounts.resetSubscriptionUsage({
        headers,
        params: { id: connected.body.provider.id },
        body: { idempotencyKey: randomUUID() },
      }),
      [404],
    );
  });

  it("refreshes a Claude window at its known reset even when its percentage is unknown", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const resetAt = new Date(start + 60_000).toISOString();
    let reads = 0;
    anthropic(() => {
      reads += 1;
      return reads === 1
        ? HttpResponse.json({
            five_hour: { utilization: null, resets_at: resetAt },
            seven_day: {
              utilization: 24,
              resets_at: new Date(start + 86_400_000).toISOString(),
            },
          })
        : claudeUsage(0, 25);
    });
    const member = user();
    const connected = await connectClaude(member);
    const detail = await accept(
      subscription.get({ headers, params: { id: connected.body.provider.id } }),
      [200],
    );
    mockNow(start + 59_999);
    const [cached] = await listSubscriptions(member);
    for (const entry of [detail.body, cached]) {
      expect(entry?.subscriptionUsage).toMatchObject({
        fiveHour: { usedPercent: null, remainingPercent: null, resetAt },
        weekly: { remainingPercent: 76 },
      });
    }
    expect(reads).toBe(1);

    mockNow(start + 60_000);
    const [refreshed] = await listSubscriptions(member);
    expect(refreshed?.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 100 },
      weekly: { remainingPercent: 75 },
    });
    expect(reads).toBe(2);
  });

  it.each([
    "delayed weekly report",
    "replacement with a shared deadline",
    "five-hour report at the weekly deadline",
  ] as const)(
    "derives the Claude reset summary from the surviving windows after a %s",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      const weekly = new Date(start + 86_400_000).toISOString();
      const shared = scenario === "replacement with a shared deadline";
      const short = shared
        ? null
        : scenario === "five-hour report at the weekly deadline"
          ? weekly
          : new Date(start + 60_000).toISOString();
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({
            five_hour: shared
              ? {
                  utilization: 100,
                  limit_window_seconds: 3600,
                  resets_at: weekly,
                }
              : null,
            seven_day: { utilization: 100, resets_at: weekly },
          });
        }
        return HttpResponse.json({
          five_hour: {
            utilization: 20,
            limit_window_seconds: 18_000,
            resets_at: short,
          },
          seven_day:
            scenario === "delayed weekly report"
              ? { resets_at: new Date(start - 1000).toISOString() }
              : null,
        });
      });
      const member = user();
      await connectClaude(member);
      const [initial] = await listSubscriptions(member);
      expect(initial?.subscriptionResetPeriod).toBe("weekly");
      mockNow(start + 1000);
      const [updated] = await listSubscriptions(member, true);
      const [cached] = await listSubscriptions(member);
      for (const entry of [updated, cached]) {
        expect(entry).toMatchObject({
          subscriptionResetPeriod: shared ? "weekly" : "5-hour window",
          subscriptionNextResetAt: shared ? weekly : short,
          subscriptionUsage: {
            fiveHour: { remainingPercent: 80, resetAt: short },
            weekly: { remainingPercent: 0, resetAt: weekly },
          },
        });
      }
      expect(reads).toBe(2);
    },
  );

  it.each(["outage", "partial response"] as const)(
    "keeps the future Claude reset when the weekly reset elapses (%s)",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      const weekly = new Date(start + 60_000).toISOString();
      const short = new Date(start + 120_000).toISOString();
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads > 1 && scenario === "outage") {
          return new HttpResponse(null, { status: 503 });
        }
        return HttpResponse.json({
          five_hour: { resets_at: short },
          seven_day: { resets_at: weekly, utilization: 100 },
        });
      });
      const member = user();
      await connectClaude(member);
      const [initial] = await listSubscriptions(member);
      expect(initial?.subscriptionNextResetAt).toBe(weekly);
      mockNow(start + 60_000);
      const [partial] = await listSubscriptions(member);
      expect(partial).toMatchObject({
        subscriptionResetPeriod: "5-hour window",
        subscriptionNextResetAt: short,
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
      });
      mockNow(start + 120_000);
      const [expired] = await listSubscriptions(member);
      expect(expired?.subscriptionNextResetAt).toBeNull();
      expect(reads).toBe(3);
    },
  );

  it.each(["percentage", "reset"] as const)(
    "keeps the reported Claude durations when a later read only supplies the %s",
    async (field) => {
      const start = Date.UTC(2030, 0, 1);
      const resetAt = new Date(start + 60_000).toISOString();
      mockNow(start);
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads === 1) {
          const exhausted = { utilization: 100, resets_at: resetAt };
          return HttpResponse.json({
            five_hour: { ...exhausted, window_seconds: 3600 },
            seven_day: { ...exhausted, limit_window_seconds: 1_209_600 },
          });
        }
        if (reads === 2) {
          const partial =
            field === "percentage"
              ? { utilization: 60 }
              : { resets_at: resetAt };
          return HttpResponse.json({ five_hour: partial, seven_day: partial });
        }
        return claudeUsage(10, 30);
      });
      const member = user();
      await connectClaude(member);
      await listSubscriptions(member);
      mockNow(start + 1000);
      const [updated] = await listSubscriptions(member, true);
      mockNow(start + 59_999);
      const [cached] = await listSubscriptions(member);
      const remainingPercent = field === "percentage" ? 40 : 0;
      for (const account of [updated, cached]) {
        expect(account?.subscriptionUsage).toMatchObject({
          fiveHour: { remainingPercent, resetAt, windowSeconds: 3600 },
          weekly: { remainingPercent, resetAt, windowSeconds: 1_209_600 },
        });
      }
      expect(reads).toBe(2);

      mockNow(start + 60_000);
      const [renewed] = await listSubscriptions(member);
      expect(renewed?.subscriptionUsage).toMatchObject({
        fiveHour: { remainingPercent: 90, windowSeconds: 18_000 },
        weekly: { remainingPercent: 70, windowSeconds: 604_800 },
      });
      expect(reads).toBe(3);
    },
  );

  it("keeps the live Claude weekly reading when the tighter model just reset", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const resetAt = new Date(start + 60_000).toISOString();
    let reads = 0;
    anthropic(() => {
      reads += 1;
      return HttpResponse.json({
        seven_day_opus: {
          utilization: 100,
          resets_at: new Date(start).toISOString(),
        },
        seven_day_sonnet: { utilization: 20, resets_at: resetAt },
      });
    });
    const member = user();
    await connectClaude(member);
    for (const [account] of [
      await listSubscriptions(member),
      await listSubscriptions(member),
    ]) {
      expect(account).toMatchObject({
        subscriptionNextResetAt: resetAt,
        subscriptionUsage: { weekly: { remainingPercent: 80, resetAt } },
      });
    }
    expect(reads).toBe(1);
  });

  it("retires an exhausted Claude window when only its duration changes", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    let reads = 0;
    anthropic(() => {
      reads += 1;
      return HttpResponse.json({
        five_hour:
          reads === 1
            ? {
                utilization: 100,
                window_seconds: 3600,
                resets_at: new Date(start + 60_000).toISOString(),
              }
            : { window_seconds: 18_000 },
        seven_day:
          reads === 1 ? { utilization: 40 } : { window_seconds: 604_800 },
        seven_day_sonnet: { utilization: 20 },
      });
    });
    const member = user();
    await connectClaude(member);
    const [initial] = await listSubscriptions(member);
    expect(initial?.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 0 },
      weekly: { remainingPercent: 60 },
    });
    mockNow(start + 1000);
    const [updated] = await listSubscriptions(member, true);
    mockNow(start + 60_000);
    const [cached] = await listSubscriptions(member);
    for (const entry of [updated, cached]) {
      expect(entry).toMatchObject({
        subscriptionResetPeriod: null,
        subscriptionNextResetAt: null,
        subscriptionUsage: { fiveHour: null, weekly: { remainingPercent: 80 } },
      });
    }
    expect(reads).toBe(2);
  });

  it("does not treat a Claude reset time alone as a quota reading or proof of recovery", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const resetAt = new Date(start + 86_400_000).toISOString();
    let reads = 0;
    anthropic(() => {
      reads += 1;
      return HttpResponse.json({
        five_hour: reads === 3 ? { utilization: 10 } : null,
        seven_day: {
          utilization: reads === 2 ? 100 : null,
          resets_at: resetAt,
        },
      });
    });
    const member = user();
    await connectClaude(member);
    const [unknown] = await listSubscriptions(member);
    expect(unknown).toMatchObject({
      subscriptionNextResetAt: resetAt,
      subscriptionUsageCachedAt: null,
    });
    const exhausted = { remainingPercent: 0, resetAt };
    const [measured] = await listSubscriptions(member);
    expect(measured?.subscriptionUsage?.weekly).toMatchObject(exhausted);
    mockNow(start + 1000);
    const [partial] = await listSubscriptions(member, true);
    expect(partial?.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 90 },
      weekly: exhausted,
    });
    expect(reads).toBe(3);
  });

  it.each(["reset only", "reset with weekly usage"] as const)(
    "expires known Claude exhaustion when a later read supplies the missing deadline (%s)",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      const resetAt = new Date(start + 60_000).toISOString();
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({ five_hour: { utilization: 100 } });
        }
        if (reads === 2) {
          return HttpResponse.json({
            five_hour: { utilization: null, resets_at: resetAt },
            seven_day: scenario === "reset only" ? null : { utilization: 30 },
          });
        }
        if (reads === 3) {
          return new HttpResponse(null, { status: 503 });
        }
        return claudeUsage(10, 30);
      });
      const member = user();
      await connectClaude(member);
      const [initial] = await listSubscriptions(member);
      expect(initial?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(0);
      mockNow(start + 1000);
      const [partial] = await listSubscriptions(member, true);
      expect(partial?.subscriptionUsage?.fiveHour).toMatchObject({
        remainingPercent: 0,
        resetAt,
      });
      mockNow(start + 60_000);
      const [failed] = await listSubscriptions(member);
      expect(failed).toMatchObject({
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
        subscriptionNextResetAt: null,
      });
      expect(reads).toBe(3);
      const [recovered] = await listSubscriptions(member);
      expect(recovered?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(90);
      expect(reads).toBe(4);
    },
  );

  it.each(["missing reset", "weekly only", "initial reset only"] as const)(
    "refreshes at the known Claude reset after a partial read omits it (%s)",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      const resetAt = new Date(start + 60_000).toISOString();
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({
            five_hour: {
              utilization: scenario === "initial reset only" ? null : 80,
              resets_at: resetAt,
            },
          });
        }
        if (reads === 2) {
          return HttpResponse.json({
            five_hour: scenario === "weekly only" ? null : { utilization: 100 },
            seven_day: { utilization: 30 },
          });
        }
        return HttpResponse.json({ five_hour: { utilization: 10 } });
      });
      const member = user();
      await connectClaude(member);
      const [initial] = await listSubscriptions(member);
      expect(initial?.subscriptionNextResetAt).toBe(resetAt);
      mockNow(start + 1000);
      const [partial] = await listSubscriptions(member, true);
      mockNow(start + 59_999);
      const [cached] = await listSubscriptions(member);
      for (const result of [partial, cached]) {
        expect(result?.subscriptionUsage).toMatchObject({
          fiveHour: {
            remainingPercent: scenario === "weekly only" ? null : 0,
            resetAt,
          },
          weekly: { remainingPercent: 70 },
        });
      }
      expect(reads).toBe(2);

      mockNow(start + 60_000);
      const [current] = await listSubscriptions(member);
      expect(current?.subscriptionUsage?.fiveHour).toMatchObject({
        remainingPercent: 90,
        resetAt: null,
      });
      const [afterReset] = await listSubscriptions(member);
      expect(afterReset?.subscriptionUsage).toStrictEqual(
        current?.subscriptionUsage,
      );
      expect(reads).toBe(3);
    },
  );

  it.each(["before TTL", "at TTL", "before a known reset"] as const)(
    "keeps a later reset for the next Claude measurement (%s)",
    async (timing) => {
      const start = Date.UTC(2030, 0, 1);
      const knownReset = timing === "before a known reset";
      const expiry = start + (knownReset ? 60_000 : 5 * 60_000);
      const reset = expiry + 60_000;
      const resetAt = new Date(reset).toISOString();
      mockNow(start);
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({
            five_hour: {
              utilization: 100,
              resets_at: knownReset ? new Date(expiry).toISOString() : null,
            },
          });
        }
        if (reads === 2) {
          return HttpResponse.json({ five_hour: { resets_at: resetAt } });
        }
        return HttpResponse.json({
          five_hour: { utilization: reads === 3 ? 50 : 10 },
        });
      });
      const member = user();
      await connectClaude(member);
      const [initial] = await listSubscriptions(member);
      expect(initial?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(0);
      const forced = timing !== "at TTL";
      mockNow(forced ? expiry - 1000 : expiry);
      const [partial] = await listSubscriptions(member, forced);
      expect(partial?.subscriptionNextResetAt).toBe(resetAt);
      expect(partial?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(
        forced ? 0 : undefined,
      );
      mockNow(expiry + 1000);
      const [measured] = await listSubscriptions(member);
      expect(measured?.subscriptionUsage?.fiveHour).toMatchObject({
        remainingPercent: 50,
        resetAt,
      });
      mockNow(reset - 1);
      const [cached] = await listSubscriptions(member);
      expect(cached?.subscriptionUsage).toStrictEqual(
        measured?.subscriptionUsage,
      );
      expect(reads).toBe(3);
      mockNow(reset);
      const [current] = await listSubscriptions(member);
      expect(current?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(90);
      expect(reads).toBe(4);
    },
  );

  it("updates Claude reset times without extending the original quota lifetime", async () => {
    const start = Date.UTC(2030, 0, 1);
    mockNow(start);
    const earlier = new Date(start + 60_000).toISOString();
    const later = new Date(start + 3_600_000).toISOString();
    let reads = 0;
    anthropic(() => {
      reads += 1;
      if (reads === 1) {
        return HttpResponse.json({
          five_hour: { utilization: 100 },
          seven_day: { utilization: 20, resets_at: later },
        });
      }
      if (reads === 2) {
        return HttpResponse.json({
          five_hour: { resets_at: later },
          seven_day: { resets_at: earlier },
        });
      }
      return new HttpResponse(null, { status: 503 });
    });
    const member = user();
    await connectClaude(member);
    const [initial] = await listSubscriptions(member);
    expect(initial?.subscriptionNextResetAt).toBe(later);
    mockNow(start + 1000);
    const [partial] = await listSubscriptions(member, true);
    expect(partial?.subscriptionNextResetAt).toBe(earlier);
    const [cached] = await listSubscriptions(member);
    expect(cached).toMatchObject({
      subscriptionNextResetAt: earlier,
      subscriptionUsageCachedAt: new Date(start).toISOString(),
      subscriptionUsage: {
        fiveHour: { remainingPercent: 0 },
        weekly: { remainingPercent: 80, resetAt: earlier },
      },
    });
    expect(reads).toBe(2);
    mockNow(start + 60_000);
    const [atReset] = await listSubscriptions(member);
    expect(atReset?.subscriptionUsage).toMatchObject({
      fiveHour: { remainingPercent: 0 },
      weekly: null,
    });
    expect(reads).toBe(3);
    mockNow(start + 5 * 60_000);
    const [expired] = await listSubscriptions(member);
    expect(expired).toMatchObject({
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
  });

  it.each(["alone", "with weekly usage"] as const)(
    "retires earlier Claude exhaustion when a measurement arrives already reset (%s)",
    async (scenario) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      const withWeekly = scenario === "with weekly usage";
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({ five_hour: { utilization: 100 } });
        }
        if (reads === 2) {
          return HttpResponse.json({
            five_hour: {
              utilization: 100,
              resets_at: new Date(now()).toISOString(),
            },
            seven_day: withWeekly ? { utilization: 20 } : null,
          });
        }
        return claudeUsage(10, 20);
      });
      const member = user();
      await connectClaude(member);
      const [initial] = await listSubscriptions(member);
      expect(initial?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(0);
      mockNow(start + 60_000);
      const [expired] = await listSubscriptions(member, true);
      expect(expired).toMatchObject({
        subscriptionUsage: withWeekly
          ? { fiveHour: null, weekly: { remainingPercent: 80 } }
          : null,
      });
      const [next] = await listSubscriptions(member);
      if (withWeekly) {
        expect(next?.subscriptionUsage).toStrictEqual(
          expired?.subscriptionUsage,
        );
        expect(reads).toBe(2);
      } else {
        expect(next?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(90);
        expect(reads).toBe(3);
      }
    },
  );

  it.each(["exhausted", "unreported"] as const)(
    "refreshes an initially %s Claude window when a reported reset passes during I/O",
    async (initialWindow) => {
      const start = Date.UTC(2030, 0, 1);
      mockNow(start);
      const later = new Date(start + 3_600_000).toISOString();
      const exhausted = initialWindow === "exhausted";
      let reads = 0;
      anthropic(() => {
        reads += 1;
        if (reads === 1) {
          return HttpResponse.json({
            five_hour: exhausted
              ? { utilization: 100, resets_at: later }
              : null,
            seven_day: { utilization: 20 },
          });
        }
        if (reads === 2) {
          mockNow(start + 60_000);
          return HttpResponse.json({
            five_hour: { resets_at: new Date(now()).toISOString() },
          });
        }
        return claudeUsage(0, 25);
      });
      const member = user();
      await connectClaude(member);
      const [initial] = await listSubscriptions(member);
      expect(initial?.subscriptionNextResetAt).toBe(exhausted ? later : null);
      mockNow(start + 59_000);
      const [partial] = await listSubscriptions(member, true);
      expect(partial).toMatchObject({
        subscriptionUsage: null,
        subscriptionNextResetAt: null,
        subscriptionResetPeriod: null,
      });
      const [current] = await listSubscriptions(member);
      expect(current?.subscriptionUsage?.fiveHour?.remainingPercent).toBe(100);
      expect(reads).toBe(3);
    },
  );

  it("subscription-controls-006 (1/2) hides a member's subscriptions from a colleague in the same organization", async () => {
    const { owner, owned } = await ownerWithTwoCodexSubscriptions();

    const seen = await observeAsOther(user({ orgId: owner.orgId }), owned.id);
    expect(seen.list).toStrictEqual([]);
    expect(seen.ownedRead).toStrictEqual(seen.randomRead);
    expect(seen.ownedActivation).toStrictEqual(seen.randomActivation);
  });

  it("subscription-controls-006 (2/2) hides a member's subscriptions from the same user in another organization", async () => {
    const { owner, owned } = await ownerWithTwoCodexSubscriptions();

    const seen = await observeAsOther(user({ userId: owner.userId }), owned.id);
    expect(seen.list).toStrictEqual([]);
    expect(seen.ownedRead).toStrictEqual(seen.randomRead);
    expect(seen.ownedActivation).toStrictEqual(seen.randomActivation);
  });

  it("subscription-controls-010 keeps Codex usage when Claude Code usage becomes unavailable", async () => {
    chatgptUsage(75, 40);
    let claudeAvailable = true;
    anthropic(() => {
      return claudeAvailable
        ? claudeUsage(12, 24)
        : HttpResponse.json({ error: "unavailable" }, { status: 503 });
    });
    const member = user();
    await connectCodex(member, `acct_${randomUUID()}`);
    await connectCodex(member, `acct_${randomUUID()}`);
    await connectClaude(member);

    const first = await listSubscriptions(member);
    expect(first).toHaveLength(3);
    const codex = first.filter((entry) => {
      return entry.type === "codex-oauth-token";
    });
    expect(codex).toHaveLength(2);
    for (const entry of codex) {
      expect(entry.subscriptionUsage).toMatchObject({
        fiveHour: { usedPercent: 75 },
        weekly: { usedPercent: 40 },
      });
    }
    const claude = first.find((entry) => {
      return entry.type === "claude-code-oauth-token";
    });
    expect(claude?.subscriptionUsage).toMatchObject({
      fiveHour: { usedPercent: 12 },
      weekly: { usedPercent: 24 },
    });

    claudeAvailable = false;
    const second = await listSubscriptions(member, true);
    expect(
      second.map((entry) => {
        return entry.id;
      }),
    ).toStrictEqual(
      first.map((entry) => {
        return entry.id;
      }),
    );
    expect(
      second.filter((entry) => {
        return entry.type === "codex-oauth-token";
      }),
    ).toStrictEqual(
      codex.map((entry) => {
        return expect.objectContaining({
          ...entry,
          subscriptionUsageCachedAt: expect.any(String),
        });
      }),
    );
    const unavailable = second.find((entry) => {
      return entry.id === claude?.id;
    });
    expect(unavailable).toMatchObject({
      type: "claude-code-oauth-token",
      needsReconnect: false,
    });
    expect(unavailable?.subscriptionUsage ?? null).toBeNull();
  });

  it("subscription-controls-007 rejects resets of foreign, logical-provider and disconnected IDs without changing the remaining account", async () => {
    chatgptUsageWithResetCredits(3);
    const owner = user();
    const kept = await connectCodex(owner, `acct_${randomUUID()}`);
    const removed = await connectCodex(owner, `acct_${randomUUID()}`);
    const original = (await listSubscriptions(owner)).find((entry) => {
      return entry.id === kept.id;
    });
    if (!original?.modelProviderId) {
      throw new Error("Expected the kept account's logical provider ID");
    }
    signIn(owner);
    await accept(
      accounts.delete({ headers, params: { id: removed.id } }),
      [204],
    );

    const reset = async (actor: ApiTestUser, id: string) => {
      signIn(actor);
      const response = await accept(
        accounts.resetSubscriptionUsage({
          headers,
          params: { id },
          body: { idempotencyKey: randomUUID() },
        }),
        [404],
      );
      return response.body;
    };
    const notFound = {
      error: { message: "Resource not found", code: "NOT_FOUND" },
    };
    await expect(reset(owner, randomUUID())).resolves.toStrictEqual(notFound);
    await expect(reset(owner, original.modelProviderId)).resolves.toStrictEqual(
      notFound,
    );
    await expect(reset(owner, removed.id)).resolves.toStrictEqual(notFound);
    await expect(
      reset(user({ orgId: owner.orgId }), kept.id),
    ).resolves.toStrictEqual(notFound);
    await expect(
      reset(user({ userId: owner.userId }), kept.id),
    ).resolves.toStrictEqual(notFound);

    const remaining = await listSubscriptions(owner);
    expect(remaining).toHaveLength(1);
    expect(original.subscriptionResetCredits).toBe(3);
    expect(remaining[0]).toMatchObject({
      id: kept.id,
      isActive: true,
      modelProviderId: original.modelProviderId,
      subscriptionResetCredits: original.subscriptionResetCredits,
      subscriptionUsage: original.subscriptionUsage,
    });
  });
});
