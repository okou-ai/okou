import {
  stubChatActions,
  issuedActions,
  actionPath,
} from "../../../test/fixtures/chat-actions";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { http, HttpResponse } from "msw";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { server } from "../../../mocks/server";
import { subscriptionCommand } from "../index";
stubChatActions();

const A = "10000000-0000-4000-8000-000000000001";
const B = "10000000-0000-4000-8000-000000000002";
const GOOGLE = "10000000-0000-4000-8000-000000000004";
const GROK = "10000000-0000-4000-8000-000000000006";
const grok: ModelProviderResponse = {
  id: GROK,
  type: "grok",
  framework: "grok",
  createdAt: "2026-10-01T00:00:00.000Z",
  updatedAt: "2026-10-01T00:00:00.000Z",
  isActive: true,
  accountLabel: "grok-member",
  planType: "SuperGrok",
  needsReconnect: false,
  lastRefreshErrorCode: null,
  subscriptionResetSupported: false,
  subscriptionUsageCachedAt: "2026-10-01T10:00:00.000Z",
  subscriptionResetPeriod: "monthly",
  subscriptionNextResetAt: "2026-11-01T00:00:00.000Z",
  subscriptionUsage: {
    fiveHour: null,
    weekly: null,
    monthly: {
      usedPercent: 25,
      remainingPercent: 75,
      resetAt: "2026-11-01T00:00:00.000Z",
      windowSeconds: null,
    },
  },
};

function account(
  id = A,
  overrides: Partial<ModelProviderResponse> = {},
): ModelProviderResponse {
  return {
    id,
    type: "codex-oauth-token",
    framework: "codex",
    createdAt: "2026-10-01T00:00:00.000Z",
    updatedAt: "2026-10-01T00:00:00.000Z",
    isActive: id === A,
    accountEmail: `${id}@example.test`,
    planType: "pro",
    needsReconnect: false,
    lastRefreshErrorCode: null,
    subscriptionResetSupported: true,
    subscriptionResetCredits: 3,
    subscriptionResetCreditsNextExpiresAt: "2026-11-01T00:00:00.000Z",
    subscriptionUsageCachedAt: "2026-10-01T10:00:00.000Z",
    subscriptionUsage: {
      fiveHour: {
        usedPercent: 75,
        remainingPercent: 25,
        resetAt: "2026-10-05T22:00:00.000Z",
        windowSeconds: 18000,
      },
      weekly: {
        usedPercent: 40,
        remainingPercent: 60,
        resetAt: "2026-10-10T00:00:00.000Z",
        windowSeconds: 604800,
      },
    },
    ...overrides,
  };
}

const outOfResets = account(A, {
  subscriptionResetCredits: 0,
  subscriptionResetCreditsNextExpiresAt: null,
});

const log = vi.spyOn(console, "log").mockImplementation(() => {});
const error = vi.spyOn(console, "error").mockImplementation(() => {});

beforeEach(() => {
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_TOKEN", "test-token");
  log.mockClear();
  error.mockClear();
  for (const command of subscriptionCommand.commands) {
    command.setOptionValue("json", false);
  }
});
afterEach(() => {
  vi.unstubAllEnvs();
});

function output() {
  return log.mock.calls.flat().join("\n");
}

describe("okou subscription", () => {
  it("lists every account with provider counts, observed windows, and remaining reset credits", async () => {
    server.use(
      http.get("http://localhost:3000/api/me/model-providers", () => {
        return HttpResponse.json({
          modelProviders: [
            account(),
            account(B),
            account("10000000-0000-4000-8000-000000000003", {
              type: "claude-code-oauth-token",
              framework: "claude-code",
              subscriptionResetSupported: false,
              subscriptionResetCredits: null,
            }),
            account(GOOGLE, {
              type: "antigravity",
              subscriptionResetSupported: false,
            }),
            grok,
          ],
        });
      }),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "list", "--json"]);
    const result = JSON.parse(output());
    expect(result.counts).toEqual({
      total: 5,
      claudeCode: 1,
      codex: 2,
      antigravity: 1,
      grok: 1,
    });
    expect(result.subscriptions).toHaveLength(5);
    expect(result.subscriptions[0]).toMatchObject({
      id: A,
      active: true,
      resetCredits: 3,
      resetCreditsNextExpiresAt: "2026-11-01T00:00:00.000Z",
      usageCachedAt: "2026-10-01T10:00:00.000Z",
      usage: { fiveHour: { remainingPercent: 25 } },
    });
    expect(result.subscriptions[2]).toMatchObject({
      resetSupported: false,
      resetCredits: null,
    });
    expect(result.subscriptions[3]).toMatchObject({
      id: GOOGLE,
      provider: "antigravity",
    });
    expect(result.subscriptions[4]).toMatchObject({
      id: GROK,
      provider: "grok",
      accountLabel: grok.accountLabel,
      active: true,
      plan: grok.planType,
      usage: { monthly: { remainingPercent: 75 } },
      usageCachedAt: grok.subscriptionUsageCachedAt,
      resetPeriod: "monthly",
      nextResetAt: grok.subscriptionNextResetAt,
      resetSupported: false,
    });
  });

  it("labels Google AI in plain-text list and show output", async () => {
    const google = account(GOOGLE, {
      type: "antigravity",
      subscriptionResetSupported: false,
      needsReconnect: true,
    });
    server.use(
      http.get("http://localhost:3000/api/me/model-providers", () => {
        return HttpResponse.json({ modelProviders: [google] });
      }),
      http.get(`http://localhost:3000/api/me/subscriptions/${GOOGLE}`, () => {
        return HttpResponse.json(google);
      }),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "list"]);
    expect(output()).toContain("1 Google AI, 0 Grok)");
    expect(output()).toContain(`${GOOGLE} — Google AI`);

    log.mockClear();
    await subscriptionCommand.parseAsync(["node", "okou", "show", GOOGLE]);
    expect(output()).toContain(`${GOOGLE} — Google AI`);
    expect(output()).toContain(
      "Reconnect this subscription in Settings > Models.",
    );
  });

  it("shows the observed Grok period and switches by ID without offering a manual reset", async () => {
    const standby: ModelProviderResponse = {
      ...grok,
      id: B,
      accountLabel: "second-member",
      isActive: false,
      subscriptionResetPeriod: "weekly",
      subscriptionNextResetAt: null,
      subscriptionUsage: {
        fiveHour: null,
        weekly: {
          usedPercent: 100,
          remainingPercent: 0,
          resetAt: null,
          windowSeconds: 604800,
        },
      },
    };
    server.use(
      http.get("http://localhost:3000/api/me/model-providers", () => {
        return HttpResponse.json({ modelProviders: [grok, standby] });
      }),
      http.get(`http://localhost:3000/api/me/subscriptions/${B}`, () => {
        return HttpResponse.json(standby);
      }),
      http.post(
        `http://localhost:3000/api/me/model-provider-accounts/${B}/activate`,
        () => {
          return HttpResponse.json({ ...standby, isActive: true });
        },
      ),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "list"]);
    expect(output()).toContain("2 Grok)");
    expect(output()).toContain(`${GROK} — Grok (active)`);
    expect(output()).toContain("account: grok-member");
    expect(output()).toContain("plan: SuperGrok");
    expect(output()).toContain("Usage updated at 2026-10-01T10:00:00.000Z");
    expect(output()).toContain(
      "Monthly: used 25%, remaining 75%; reset 2026-11-01T00:00:00.000Z",
    );
    expect(output()).not.toMatch(/5-hour|reset-link|reset credits/);

    log.mockClear();
    await subscriptionCommand.parseAsync(["node", "okou", "show", B]);
    expect(output()).toContain(
      "Weekly: used 100%, remaining 0%; reset unknown",
    );
    expect(output()).not.toContain("Next reset");
    log.mockClear();
    await subscriptionCommand.parseAsync([
      "node",
      "okou",
      "switch",
      B,
      "--json",
    ]);
    expect(JSON.parse(output())).toMatchObject({
      subscription: {
        id: B,
        active: true,
        provider: "grok",
        resetPeriod: "weekly",
        nextResetAt: null,
        usage: { weekly: { remainingPercent: 0 } },
      },
      effect: expect.stringContaining(
        "running runs keep their captured subscription",
      ),
    });
  });

  it("separates the previous Grok observation from remaining usage after a reset", async () => {
    const previous = {
      ...grok.subscriptionUsage,
      observedAt: grok.subscriptionUsageCachedAt,
    };
    server.use(
      http.get(`http://localhost:3000/api/me/subscriptions/${GROK}`, () => {
        return HttpResponse.json({
          ...grok,
          subscriptionUsage: null,
          subscriptionUsageBeforeReset: previous,
          subscriptionResetPeriod: null,
          subscriptionNextResetAt: null,
        });
      }),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "show", GROK]);
    expect(output()).toContain("Usage: unknown since the last reset");
    expect(output()).not.toMatch(/75%|Next reset/);
    log.mockClear();
    await subscriptionCommand.parseAsync([
      "node",
      "okou",
      "show",
      GROK,
      "--json",
    ]);
    expect(JSON.parse(output())).toMatchObject({
      usage: null,
      usageBeforeReset: previous,
      nextResetAt: null,
    });
  });

  it("keeps Grok usage unknown when only a reconnect is available", async () => {
    server.use(
      http.get(`http://localhost:3000/api/me/subscriptions/${GROK}`, () => {
        return HttpResponse.json({
          ...grok,
          needsReconnect: true,
          subscriptionUsage: null,
          subscriptionUsageCachedAt: null,
          subscriptionResetPeriod: null,
          subscriptionNextResetAt: null,
        });
      }),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "show", GROK]);
    expect(output()).toContain("Usage: unknown");
    expect(output()).toContain(
      "Reconnect this subscription in Settings > Models.",
    );
    log.mockClear();
    await subscriptionCommand.parseAsync([
      "node",
      "okou",
      "show",
      GROK,
      "--json",
    ]);
    expect(JSON.parse(output())).toMatchObject({
      usage: null,
      usageCachedAt: null,
      needsReconnect: true,
    });
  });

  it("prints useful human-readable detail and preserves unknown values", async () => {
    server.use(
      http.get(`http://localhost:3000/api/me/subscriptions/${A}`, () => {
        return HttpResponse.json(
          account(A, {
            subscriptionResetCredits: null,
            subscriptionUsage: {
              fiveHour: null,
              weekly: account().subscriptionUsage?.weekly ?? null,
            },
          }),
        );
      }),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "show", A]);
    expect(output()).toContain(
      "5-hour: used unknown, remaining unknown; reset unknown",
    );
    expect(output()).toContain("Usage updated at 2026-10-01T10:00:00.000Z");
    expect(output()).toContain("Weekly: used 40%, remaining 60%");
    expect(output()).toContain("remaining reset credits: unknown");
  });

  it("suggests reset-link only when a listed account has usable reset credits", async () => {
    const subscriptions = [grok, outOfResets];
    server.use(
      http.get("http://localhost:3000/api/me/model-providers", () => {
        return HttpResponse.json({ modelProviders: subscriptions });
      }),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "list"]);
    expect(output()).toContain("remaining reset credits: 0");
    expect(output()).not.toContain("reset-link");

    log.mockClear();
    subscriptions.push(account(B));
    await subscriptionCommand.parseAsync(["node", "okou", "list"]);
    expect(output()).toContain("okou subscription reset-link <id>");
  });

  it("creates an exact-account user-confirmed link without calling reset", async () => {
    let resetRequests = 0;
    server.use(
      http.get(`http://localhost:3000/api/me/subscriptions/${A}`, () => {
        return HttpResponse.json(account());
      }),
      http.post(
        "http://localhost:3000/api/me/model-provider-accounts/:id/subscription-reset",
        () => {
          resetRequests += 1;
          return HttpResponse.json({ outcome: "reset" });
        },
      ),
    );
    await subscriptionCommand.parseAsync([
      "node",
      "okou",
      "reset-link",
      A,
      "--json",
    ]);
    const result = JSON.parse(output());
    const url = new URL(result.url);
    expect(url.origin).toBe("http://localhost:3000");
    expect(url.pathname + url.search).toBe(actionPath);
    expect(issuedActions[0]?.request).toEqual({
      actionType: "subscription.reset",
      arguments: { accountId: A },
    });
    expect(result.requiresUserConfirmation).toBe(true);
    expect(resetRequests).toBe(0);

    log.mockClear();
    await subscriptionCommand.parseAsync(["node", "okou", "reset-link", A]);
    const textOutput = output();
    expect(textOutput).toContain(actionPath);
    expect(resetRequests).toBe(0);
  });

  it("switches the exact Google AI account and explains the scope of the change", async () => {
    server.use(
      http.post(
        `http://localhost:3000/api/me/model-provider-accounts/${GOOGLE}/activate`,
        async ({ request }) => {
          expect(await request.json()).toEqual({});
          return HttpResponse.json(
            account(GOOGLE, { type: "antigravity", isActive: true }),
          );
        },
      ),
    );
    await subscriptionCommand.parseAsync([
      "node",
      "okou",
      "switch",
      GOOGLE,
      "--json",
    ]);
    const result = JSON.parse(output());
    expect(result.subscription).toMatchObject({
      id: GOOGLE,
      provider: "antigravity",
      active: true,
    });
    expect(result.effect).toContain("subsequent runs");
    expect(result.effect).toContain(
      "running runs keep their captured subscription",
    );
    expect(result.effect).toContain("other providers are unchanged");
  });

  it.each([
    account(A, {
      type: "claude-code-oauth-token",
      framework: "claude-code",
      subscriptionResetSupported: false,
    }),
    grok,
    outOfResets,
    account(A, {
      subscriptionResetCredits: undefined,
      subscriptionResetCreditsNextExpiresAt: null,
    }),
    account(A, {
      needsReconnect: true,
      subscriptionResetCredits: undefined,
      subscriptionResetCreditsNextExpiresAt: undefined,
      subscriptionUsage: undefined,
      subscriptionUsageCachedAt: null,
    }),
  ])(
    "rejects unavailable $type reset (credits $subscriptionResetCredits, reconnect $needsReconnect)",
    async (subscription) => {
      const exit = vi.spyOn(process, "exit").mockImplementation(() => {
        throw new Error("process-exit");
      });
      server.use(
        http.get(
          `http://localhost:3000/api/me/subscriptions/${subscription.id}`,
          () => {
            return HttpResponse.json(subscription);
          },
        ),
      );
      try {
        await expect(
          subscriptionCommand.parseAsync([
            "node",
            "okou",
            "reset-link",
            subscription.id,
          ]),
        ).rejects.toThrow("process-exit");
        expect(error.mock.calls.flat().join("\n")).toContain(
          "Manual reset is unavailable",
        );
        expect(output()).toBe("");
        expect(issuedActions).toHaveLength(0);
      } finally {
        exit.mockRestore();
      }
    },
  );

  it("guides an empty subscription list to model settings", async () => {
    server.use(
      http.get("http://localhost:3000/api/me/model-providers", () => {
        return HttpResponse.json({ modelProviders: [] });
      }),
    );
    await subscriptionCommand.parseAsync(["node", "okou", "list"]);
    expect(output()).toContain("Subscriptions: 0");
    expect(output()).toContain("Connect a subscription in Settings > Models");
  });

  it("outputs Claude model-scoped weekly windows in JSON and plain-text list/show", async () => {
    const claude = account("10000000-0000-4000-8000-000000000005", {
      type: "claude-code-oauth-token",
      framework: "claude-code",
      subscriptionResetSupported: false,
      subscriptionResetCredits: null,
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 8,
          remainingPercent: 92,
          resetAt: "2026-10-05T22:00:00.000Z",
          windowSeconds: 18_000,
        },
        weekly: {
          usedPercent: 36,
          remainingPercent: 64,
          resetAt: "2026-10-10T00:00:00.000Z",
          windowSeconds: 604_800,
        },
        modelWindows: [
          {
            key: "fable",
            label: "Fable",
            usedPercent: 65,
            remainingPercent: 35,
            resetAt: "2026-10-10T00:00:00.000Z",
            windowSeconds: 604_800,
          },
        ],
      },
    });
    server.use(
      http.get("http://localhost:3000/api/me/model-providers", () => {
        return HttpResponse.json({ modelProviders: [claude] });
      }),
      http.get(
        `http://localhost:3000/api/me/subscriptions/${claude.id}`,
        () => {
          return HttpResponse.json(claude);
        },
      ),
    );

    await subscriptionCommand.parseAsync(["node", "okou", "list", "--json"]);
    const json = JSON.parse(output());
    expect(json.subscriptions[0].usage.modelWindows).toStrictEqual([
      {
        key: "fable",
        label: "Fable",
        usedPercent: 65,
        remainingPercent: 35,
        resetAt: "2026-10-10T00:00:00.000Z",
        windowSeconds: 604_800,
      },
    ]);

    log.mockClear();
    await subscriptionCommand.parseAsync(["node", "okou", "list"]);
    expect(output()).toContain(
      "Fable (weekly): used 65%, remaining 35%; reset 2026-10-10T00:00:00.000Z",
    );

    log.mockClear();
    await subscriptionCommand.parseAsync(["node", "okou", "show", claude.id]);
    expect(output()).toContain(
      "Fable (weekly): used 65%, remaining 35%; reset 2026-10-10T00:00:00.000Z",
    );
  });
});
