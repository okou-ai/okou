import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import {
  webhookSubscriptionUsageContract,
  type WebhookSubscriptionUsageRequest,
} from "@okouai/api-contracts/contracts/webhooks";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { afterEach, describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { featureSwitchesRoutes } from "../feature-switches";
import { antigravityDeviceAuthRoutes } from "../model-provider-device-auth";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  makeCodexAuthJson,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createRouteMocks } from "./helpers/route-test";
import { mockSecretKmsHttp } from "./helpers/secret-kms-http";

const context = testContext();
const mocks = createRouteMocks(context);
const bdd = createBddApi(context);
const runsApi = createRunsApi(context);
const chat = createChatFilesBddApi(context);
const chatCallbacks = createChatCallbacksApi(context);
const webhooks = createWebhookCallbackApi(context);

const userHeaders = Object.freeze({ authorization: "Bearer clerk-session" });
const FIVE_HOURS = 5 * 60 * 60;
const WEEK = 7 * 24 * 60 * 60;
const FIVE_MINUTES_MS = 5 * 60 * 1000;
const DIRECT_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage";
const DIRECT_DETAILS_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits";
const DIRECT_CONSUME_URL =
  "https://chatgpt.com/backend-api/wham/rate-limit-reset-credits/consume";
const ANTIGRAVITY_LOAD_CODE_ASSIST_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:loadCodeAssist$/;
const ANTIGRAVITY_QUOTA_SUMMARY_URL =
  /^https:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:retrieveUserQuotaSummary$/;

const routes = Object.freeze([
  ...antigravityDeviceAuthRoutes,
  ...featureSwitchesRoutes,
  ...meModelProvidersListRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProviderAccountRoutes,
  ...meModelProvidersUpsertRoutes,
  ...webhooksSubscriptionUsageRoutes,
]);

function app() {
  return setupApp({ context, routes });
}

async function heartbeat(
  run: {
    runId: string;
    execution: { sandboxToken: string };
  },
  checkSubscriptionUsage = true,
) {
  const response = await webhooks.requestAgentHeartbeat(
    {
      runId: run.runId,
      ...(checkSubscriptionUsage && { checkSubscriptionUsage }),
    },
    { authorization: `Bearer ${run.execution.sandboxToken}` },
    [200],
  );
  return response.body;
}

async function publishUsage(
  token: string,
  body: WebhookSubscriptionUsageRequest,
  retryAfter?: string,
) {
  const res = await accept(
    app()(webhookSubscriptionUsageContract).publish({
      headers: {
        authorization: `Bearer ${token}`,
        ...(retryAfter && { "x-upstream-retry-after": retryAfter }),
      },
      body,
    }),
    [200],
  );
  return res.body;
}

async function listSubscription(
  actor: ApiTestUser,
  accountId: string,
  refresh = false,
) {
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  const listed = await accept(
    app()(thirdPartySubscriptionsMainContract).list({
      headers: userHeaders,
      ...(refresh ? { query: { refresh: "true" } } : {}),
    }),
    [200],
  );
  return listed.body.subscriptions.find((sub) => {
    return sub.id === accountId;
  });
}

function makeChatgptUsageJson(options: {
  readonly baseMs: number;
  readonly planType?: string;
  readonly fiveHourUsed?: number;
  readonly weeklyUsed?: number;
  readonly balance?: number;
  readonly availableCount?: number;
}): string {
  return JSON.stringify({
    plan_type: options.planType ?? "pro",
    rate_limit: {
      primary_window: {
        used_percent: options.fiveHourUsed ?? 45,
        limit_window_seconds: FIVE_HOURS,
        reset_at: Math.floor((options.baseMs + 3_600_000) / 1000),
        reset_after_seconds: 3600,
      },
      secondary_window: {
        used_percent: options.weeklyUsed ?? 30,
        limit_window_seconds: WEEK,
        reset_at: Math.floor((options.baseMs + 3 * 24 * 3_600_000) / 1000),
        reset_after_seconds: 3 * 24 * 3600,
      },
    },
    credits: {
      unlimited: false,
      balance: String(options.balance ?? 18.5),
    },
    rate_limit_reset_credits: {
      available_count: options.availableCount ?? 2,
    },
  });
}

function registerRunCleanup(actor: ApiTestUser, tokens: Map<string, string>) {
  onTestFinished(async () => {
    for (const [runId, token] of tokens.entries()) {
      await webhooks.requestAgentComplete(
        { runId, exitCode: 0 },
        { authorization: `Bearer ${token}` },
        [200, 400, 404],
      );
    }
    const queue = await runsApi.readRunQueue(actor);
    for (const task of queue.body.runningTasks) {
      if (task.isOwner && task.runId && !tokens.has(task.runId)) {
        await runsApi.requestCancelRun(actor, task.runId, [200, 400, 404]);
      }
    }
    await settleIncludingAbort(flushApiTasksForTest);
  });
}

async function setFeatureSwitches(
  actor: ApiTestUser,
  switches: Record<string, boolean>,
) {
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  await accept(
    app()(featureSwitchesContract).update({
      headers: userHeaders,
      body: { switches },
    }),
    [200],
  );
}

async function addCodexAccountViaDeviceAuth(
  actor: ApiTestUser,
  accountId: string,
) {
  mockCodexDeviceAuthProvider({ accountId });
  const device = createAuthDeviceApiActions(context);
  const started = await device.requestCodexStart(actor, "personal", [200], {
    mode: "add",
  });
  if (started.status !== 200) {
    throw new Error("Expected Codex device auth to start");
  }
  const completed = await device.requestCodexComplete(
    actor,
    started.body.sessionToken,
    [200],
  );
  if (!("status" in completed.body) || completed.body.status !== "complete") {
    throw new Error("Expected Codex device auth to complete");
  }
  return completed.body.provider;
}

async function setupSubscriptionRunEnvironment() {
  const actor = bdd.user({ orgRole: "org:admin" });
  chatCallbacks.acceptChatObjectStorage();
  runsApi.acceptStorageDownloads();
  runsApi.acceptTelemetryIngest();
  chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  const runnerId = randomUUID();
  const runnerHostname = `sandbox-usage-${runnerId.slice(0, 8)}.runner.vm0.ai`;
  await runsApi.configureRunnerGroup({
    runnerIdentity: { runnerId, heartbeatGeneration: 1 },
    hostname: runnerHostname,
    heartbeat: { snapshotSequence: 1 },
  });
  await runsApi.grantProEntitlement(actor, { stripeTransport: "http" });
  const tokens = new Map<string, string>();
  registerRunCleanup(actor, tokens);
  return {
    actor,
    tokens,
  };
}

async function createCodexAccount(actor: ApiTestUser, accountId: string) {
  return await runsApi.createPersonalModelProvider(actor, {
    type: "codex-oauth-token",
    authMethod: "auth_json",
    secrets: {
      CODEX_AUTH_JSON: makeCodexAuthJson({ accountId }),
    },
  });
}

async function launchCodexRun(
  actor: ApiTestUser,
  tokens: Map<string, string>,
  prompt: string,
) {
  const launched = await chat.sendAndLaunch(actor, {
    prompt,
    model: "gpt-6-sol",
  });
  const execution = await runsApi.executionInput(launched.runId);
  tokens.set(launched.runId, execution.sandboxToken);
  return { runId: launched.runId, execution };
}

function seedDirectCodexServer(start: number, expiryIso: string) {
  let available = true;
  server.use(
    http.get(DIRECT_USAGE_URL, () => {
      if (!available) {
        return new HttpResponse(null, { status: 503 });
      }
      return HttpResponse.json({
        plan_type: "team",
        rate_limit: {
          primary_window: {
            used_percent: 10,
            limit_window_seconds: FIVE_HOURS,
            reset_at: Math.floor((start + 120_000) / 1000),
          },
        },
        credits: { unlimited: false, balance: "25.0" },
        rate_limit_reset_credits: { available_count: 3 },
      });
    }),
    http.get(DIRECT_DETAILS_URL, () => {
      if (!available) {
        return new HttpResponse(null, { status: 503 });
      }
      return HttpResponse.json({
        credits: [{ status: "available", expires_at: expiryIso }],
      });
    }),
  );
  return {
    disable: () => {
      available = false;
    },
  };
}

describe("Passive MITM subscription usage webhook (Claude Code)", () => {
  async function startClaudeRun() {
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const { providerId, model } =
      await runsApi.ensurePersonalSubscriptionModel(actor);
    const { runId } = await chat.sendAndLaunch(actor, {
      prompt: "Claude run",
      model,
    });
    const execution = await runsApi.executionInput(runId);
    tokens.set(runId, execution.sandboxToken);
    const publish = (usage: Record<string, unknown>) => {
      return publishUsage(execution.firewallToken, {
        accountId: providerId,
        endpoint: "claude_code_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: JSON.stringify(usage),
      });
    };
    return { actor, accountId: providerId, runId, execution, publish };
  }

  it("only reserves Claude usage on request, then accepts the MITM report", async () => {
    const start = Date.UTC(2030, 6, 1);
    mockNow(start);
    const run = await startClaudeRun();
    await expect(heartbeat(run, false)).resolves.toStrictEqual({ ok: true });
    const instruction = {
      ok: true,
      fetchSubscriptionUsage: true,
    };
    await expect(heartbeat(run)).resolves.toStrictEqual(instruction);
    mockNow(start + 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    await expect(
      run.publish({ five_hour: { utilization: 12 } }),
    ).resolves.toStrictEqual({ status: "published" });
    mockNow(start + FIVE_MINUTES_MS);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    mockNow(start + FIVE_MINUTES_MS + 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual(instruction);
  });

  it("reports only the running account's measured quotas and never queries Claude on refresh", async () => {
    const start = Date.UTC(2030, 6, 1, 10);
    mockNow(start);
    let directReads = 0;
    server.use(
      http.get("https://api.anthropic.com/api/oauth/usage", () => {
        directReads += 1;
        return new HttpResponse(null, { status: 403 });
      }),
    );
    const { actor, accountId, execution } = await startClaudeRun();
    expect(execution.subscriptionUsageIdentity).toMatchObject({
      providerType: "claude-code-oauth-token",
      accountId,
    });
    expect(
      execution.networkPolicies?.["model-provider:claude-code-oauth-usage"],
    ).toStrictEqual({
      allow: ["claude-code:oauth-usage"],
      deny: [],
      ask: [],
      unknownPolicy: "deny",
    });
    expect(
      (await listSubscription(actor, accountId))?.subscriptionUsage,
    ).toBeNull();
    const reset = new Date(start + WEEK * 1000).toISOString();
    const body: WebhookSubscriptionUsageRequest = {
      accountId,
      endpoint: "claude_code_usage",
      httpStatus: 200,
      observedAtMs: start,
      responseBody: JSON.stringify({
        plan_type: "ultra",
        five_hour: {
          utilization: 0,
          resets_at: new Date(start + FIVE_HOURS * 1000).toISOString(),
        },
        seven_day: { utilization: 37.5, resets_at: reset },
        limits: [
          { kind: "weekly_scoped", scope: "other", percent: 18 },
          {
            kind: "weekly_scoped",
            scope: { model: { id: null, display_name: "Fable" } },
            percent: 82,
            resets_at: reset,
            is_active: false,
          },
        ],
      }),
    };
    await expect(
      publishUsage(execution.firewallToken, {
        ...body,
        accountId: randomUUID(),
      }),
    ).resolves.toStrictEqual({ status: "ignored" });
    await expect(
      publishUsage(execution.firewallToken, body),
    ).resolves.toStrictEqual({
      status: "published",
    });
    await expect(
      publishUsage(execution.firewallToken, body),
    ).resolves.toStrictEqual({
      status: "ignored",
    });
    await expect(
      listSubscription(actor, accountId, true),
    ).resolves.toMatchObject({
      planType: "pro",
      accountEmail: "claude.user@example.com",
      subscriptionResetSupported: false,
      subscriptionNextResetAt: reset,
      subscriptionUsageCachedAt: new Date(start).toISOString(),
      subscriptionUsage: {
        fiveHour: {
          usedPercent: 0,
          remainingPercent: 100,
          windowSeconds: FIVE_HOURS,
        },
        weekly: { usedPercent: 37.5, remainingPercent: 62.5, resetAt: reset },
        modelWindows: [
          {
            key: "fable",
            label: "Fable",
            usedPercent: 82,
            remainingPercent: 18,
          },
        ],
      },
    });
    mockNow(start + FIVE_MINUTES_MS);
    expect(
      (await listSubscription(actor, accountId))?.subscriptionUsage,
    ).toBeNull();
    expect(directReads).toBe(0);
  });

  it("keeps Opus and Sonnet limits separate from the shared weekly quota", async () => {
    const start = Date.UTC(2030, 6, 1, 10);
    mockNow(start);
    const { actor, accountId, publish } = await startClaudeRun();
    const resetAt = new Date(start + WEEK * 1000).toISOString();
    const body = {
      five_hour: { utilization: 10 },
      seven_day_opus: { utilization: 100, resets_at: resetAt },
      seven_day_sonnet: { utilization: 20, resets_at: resetAt },
    };
    await expect(publish(body)).resolves.toStrictEqual({
      status: "published",
    });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionNextResetAt: null,
      subscriptionUsage: {
        fiveHour: { remainingPercent: 90 },
        weekly: null,
        modelWindows: [
          { key: "opus", label: "Opus", remainingPercent: 0, resetAt },
          { key: "sonnet", label: "Sonnet", remainingPercent: 80, resetAt },
        ],
      },
    });

    mockNow(start + 1000);
    await expect(
      publish({
        ...body,
        seven_day: { utilization: 30 },
        limits: [
          {
            kind: "weekly_scoped",
            scope: { model: { id: "claude-opus", display_name: "Opus" } },
            percent: 100,
            resets_at: resetAt,
          },
        ],
      }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionUsage: {
        weekly: { remainingPercent: 70 },
        modelWindows: [
          { key: "opus", remainingPercent: 0 },
          { key: "sonnet", remainingPercent: 80 },
        ],
      },
    });
  });

  it("clears exhausted windows omitted from the next Claude report", async () => {
    const start = Date.UTC(2030, 6, 1, 10);
    mockNow(start);
    const { actor, accountId, publish } = await startClaudeRun();
    const resetAt = new Date(start + WEEK * 1000).toISOString();
    const exhausted = { utilization: 100, resets_at: resetAt };
    await expect(
      publish({ seven_day: exhausted, seven_day_opus: exhausted }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionNextResetAt: resetAt,
      subscriptionUsage: { weekly: { remainingPercent: 0 } },
    });

    mockNow(start + 1000);
    await expect(
      publish({
        five_hour: { utilization: 10 },
        seven_day_sonnet: { utilization: 20 },
      }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionNextResetAt: null,
      subscriptionResetPeriod: null,
      subscriptionUsage: {
        fiveHour: { remainingPercent: 90 },
        weekly: null,
        modelWindows: [{ key: "sonnet", remainingPercent: 80 }],
      },
    });
  });

  it("keeps nested limits when a later report has no live measurement", async () => {
    const start = Date.UTC(2030, 6, 1, 10);
    mockNow(start);
    const { actor, accountId, publish } = await startClaudeRun();
    const usage = {
      rate_limits: {
        limits: [
          { kind: "session", scope: "account", percent: 15 },
          { kind: "weekly_all", percent: 40 },
        ],
      },
    };
    await expect(publish(usage)).resolves.toStrictEqual({
      status: "published",
    });
    mockNow(start + 1000);
    await expect(
      publish({
        five_hour: {
          utilization: null,
          resets_at: new Date(start + FIVE_HOURS * 1000).toISOString(),
        },
        seven_day: {
          utilization: 100,
          resets_at: new Date(start).toISOString(),
        },
      }),
    ).resolves.toStrictEqual({ status: "ignored" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionUsageCachedAt: new Date(start).toISOString(),
      subscriptionNextResetAt: null,
      subscriptionUsage: {
        fiveHour: { usedPercent: 15 },
        weekly: { usedPercent: 40 },
      },
    });
  });
});

describe("Passive MITM subscription usage webhook (Codex)", () => {
  afterEach(() => {
    clearMockNow();
  });

  it("honors a host-observed Retry-After across heartbeats and automatic API reads", async () => {
    const start = Date.UTC(2030, 6, 2);
    mockNow(start);
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    let calls = 0;
    server.use(
      http.get(DIRECT_USAGE_URL, () => {
        calls += 1;
        return new HttpResponse(null, { status: 503 });
      }),
    );
    const account = await createCodexAccount(actor, "ws-throttled");
    const run = await launchCodexRun(actor, tokens, "Throttled account");
    const other = await launchCodexRun(actor, tokens, "Overlapping CLI read");
    const grant = { ok: true, fetchSubscriptionUsage: true };
    await expect(heartbeat(run)).resolves.toStrictEqual(grant);
    calls = 0;

    const report = async (retryAfter: string) => {
      const res = await publishUsage(
        run.execution.firewallToken,
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 429,
        },
        retryAfter,
      );
      return res.status;
    };
    const throttledAt = start + 1000;
    mockNow(throttledAt);
    await expect(report("1800")).resolves.toBe("published");
    // A CLI read completed before the 429, but its webhook arrived later.
    await expect(
      publishUsage(other.execution.firewallToken, {
        accountId: account.providerId,
        endpoint: "codex_usage",
        observedAtMs: start,
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({ baseMs: start }),
      }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(
      listSubscription(actor, account.providerId),
    ).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
    });
    mockNow(start + FIVE_MINUTES_MS);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    await expect(report("60")).resolves.toBe("ignored");
    await listSubscription(actor, account.providerId);
    expect(calls).toBe(0);
    // A forced read may bypass the deadline. A 429 without a retry hint
    // must not replace the remaining 25 minutes with the one-minute floor.
    server.use(
      http.get(DIRECT_USAGE_URL, () => {
        calls += 1;
        return new HttpResponse(null, { status: 429 });
      }),
    );
    await listSubscription(actor, account.providerId, true);
    expect(calls).toBe(1);
    mockNow(throttledAt + 30 * 60_000 - 1);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    await listSubscription(actor, account.providerId);
    expect(calls).toBe(1);
    mockNow(throttledAt + 30 * 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual(grant);
  });

  it.each([
    { manual: true, status: 429 },
    { manual: true, status: 503 },
    { manual: true, status: 200 },
    { manual: false, status: 200 },
  ])(
    "only a successful manual read clears an overlapping host limit (manual=$manual, status=$status)",
    async ({ manual, status }) => {
      const start = Date.UTC(2030, 6, 2);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();
      server.use(
        http.get(DIRECT_USAGE_URL, () => {
          return new HttpResponse(null, { status: 503 });
        }),
      );
      const account = await createCodexAccount(actor, "ws-overlap");
      const run = await launchCodexRun(
        actor,
        tokens,
        "Overlapping quota reads",
      );
      const entered = createDeferredPromise<void>(context.signal);
      const release = createDeferredPromise<void>(context.signal);
      server.use(
        http.get(DIRECT_USAGE_URL, async () => {
          entered.resolve();
          await release.promise;
          return new HttpResponse(
            status === 200 ? makeChatgptUsageJson({ baseMs: start }) : null,
            { status },
          );
        }),
      );
      const read = listSubscription(actor, account.providerId, manual);
      await entered.promise;
      mockNow(start + 1000);
      const report = await publishUsage(
        run.execution.firewallToken,
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 429,
        },
        "1800",
      );
      release.resolve();
      const result = await read;
      expect(report.status).toBe("published");
      if (status === 200) {
        expect(result?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
      }
      const due =
        manual && status === 200
          ? start + FIVE_MINUTES_MS
          : start + 1000 + 30 * 60_000;
      mockNow(due - 1);
      await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
      mockNow(due);
      await expect(heartbeat(run)).resolves.toStrictEqual({
        ok: true,
        fetchSubscriptionUsage: true,
      });
    },
  );

  it("shares a failed refresh cooldown across concurrent runs and automatic API reads", async () => {
    const start = Date.UTC(2030, 6, 2);
    mockNow(start);
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    let calls = 0;
    server.use(
      http.get(DIRECT_USAGE_URL, () => {
        calls += 1;
        return new HttpResponse(null, { status: 503 });
      }),
    );
    const account = await createCodexAccount(actor, "ws-shared");
    const first = await launchCodexRun(actor, tokens, "Shared account first");
    const second = await launchCodexRun(actor, tokens, "Shared account second");
    calls = 0;
    const results = await Promise.all([heartbeat(first), heartbeat(second)]);
    expect(results).toStrictEqual(
      expect.arrayContaining([
        { ok: true, fetchSubscriptionUsage: true },
        { ok: true },
      ]),
    );
    mockNow(start + FIVE_MINUTES_MS - 1);
    await expect(heartbeat(first)).resolves.toStrictEqual({ ok: true });
    await listSubscription(actor, account.providerId);
    expect(calls).toBe(0);
    await listSubscription(actor, account.providerId, true);
    expect(calls).toBe(1);
    mockNow(start + FIVE_MINUTES_MS);
    await listSubscription(actor, account.providerId);
    expect(calls).toBe(2);
    await expect(heartbeat(second)).resolves.toStrictEqual({ ok: true });
    // The automatic cooldown has expired, but a manual read can still own
    // this account. A failed manual read does not take a new automatic slot.
    mockNow(start + 2 * FIVE_MINUTES_MS);
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    server.use(
      http.get(DIRECT_USAGE_URL, async () => {
        entered.resolve();
        await release.promise;
        return new HttpResponse(null, { status: 503 });
      }),
    );
    const manual = listSubscription(actor, account.providerId, true);
    await entered.promise;
    const duringRead = await heartbeat(first);
    release.resolve();
    await manual;
    expect(duringRead).toStrictEqual({ ok: true });
    await expect(heartbeat(second)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  it(
    "enforces host firewall-token auth, active Run status, and A->B switch isolation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 1, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();

      const accountA = await createCodexAccount(actor, "ws-account-a");
      const { runId, execution } = await launchCodexRun(
        actor,
        tokens,
        "Run on Codex Account A",
      );
      const validBody: WebhookSubscriptionUsageRequest = {
        accountId: accountA.providerId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({ baseMs: now() }),
      };

      // Non-firewall tokens (including sandbox & official runner tokens) are rejected with 401.
      for (const badAuth of [
        undefined,
        "Bearer not-valid",
        `Bearer ${execution.sandboxToken}`,
        `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
      ]) {
        await accept(
          app()(webhookSubscriptionUsageContract).publish({
            headers: badAuth ? { authorization: badAuth } : {},
            body: validBody,
          }),
          [401],
        );
      }

      // Switch active default to Account B.
      const accountB = await addCodexAccountViaDeviceAuth(
        actor,
        "ws-account-b",
      );
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      await accept(
        app()(personalModelProviderAccountsByIdContract).activate({
          headers: userHeaders,
          params: { id: accountB.id },
          body: {},
        }),
        [200],
      );

      // A change of default does not move either Run's automatic slot.
      mockNow(start + 1000);
      const onB = await launchCodexRun(actor, tokens, "Run on Codex Account B");
      const instruction = {
        ok: true,
        fetchSubscriptionUsage: true,
      };
      await expect(heartbeat({ runId, execution })).resolves.toStrictEqual(
        instruction,
      );
      await expect(heartbeat(onB)).resolves.toStrictEqual(instruction);
      // Run bound to A cannot publish to B even though B is now default.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: accountB.id,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: now(),
            fiveHourUsed: 99,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Run bound to A publishes strictly to A.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: accountA.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: now(),
            planType: "plus",
            fiveHourUsed: 33,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      // After completion, even a newer observation for A is ignored.
      await webhooks.requestAgentComplete(
        { runId, exitCode: 0 },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      tokens.delete(runId);
      await flushApiTasksForTest();

      mockNow(start + 2000);
      await expect(
        publishUsage(execution.firewallToken, {
          ...validBody,
          observedAtMs: now(),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
    },
  );

  it(
    "populates fresh cache passively across runs, falls back to direct reads after TTL, and enforces 401 cooldown",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 2, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();

      let directCalls = 0;
      let directSucceeds = false;
      server.use(
        http.get(DIRECT_USAGE_URL, () => {
          directCalls += 1;
          if (!directSucceeds) {
            return HttpResponse.json({}, { status: 500 });
          }
          return HttpResponse.json({
            plan_type: "pro",
            rate_limit: {
              primary_window: {
                used_percent: 22,
                limit_window_seconds: FIVE_HOURS,
                reset_at: Math.floor((now() + 3_600_000) / 1000),
              },
            },
            credits: { unlimited: false, balance: "10.0" },
            rate_limit_reset_credits: { available_count: 1 },
          });
        }),
        http.get(DIRECT_DETAILS_URL, () => {
          return HttpResponse.json({ credits: [] });
        }),
      );

      const account = await createCodexAccount(actor, "ws-passive-push");
      directCalls = 0;

      // Personal Codex runs carry subscriptionUsageIdentity.
      const run1 = await launchCodexRun(actor, tokens, "First Codex run");
      expect(run1.execution.subscriptionUsageIdentity).toMatchObject({
        providerType: "codex-oauth-token",
        accountId: account.providerId,
      });

      const published = await publishUsage(run1.execution.firewallToken, {
        accountId: account.providerId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({
          baseMs: now(),
          planType: "pro",
          fiveHourUsed: 45,
          weeklyUsed: 20,
          balance: 18.5,
          availableCount: 2,
        }),
      });
      expect(published).toStrictEqual({ status: "published" });

      // Subsequent runs continue to carry subscriptionUsageIdentity.
      const run2 = await launchCodexRun(actor, tokens, "Second Codex run");
      expect(run2.execution.subscriptionUsageIdentity).toMatchObject({
        providerType: "codex-oauth-token",
        accountId: account.providerId,
      });

      // List reads receive fresh snapshot with 0 direct reads.
      const item = await listSubscription(actor, account.providerId);
      expect(directCalls).toBe(0);
      expect(item?.planType).toBe("pro");
      expect(item?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
      expect(item?.subscriptionResetCredits).toBe(2);

      // After 5m TTL, a stale list read falls back directly to the upstream API.
      mockNow(start + FIVE_MINUTES_MS + 1000);
      directSucceeds = true;
      directCalls = 0;
      const directAfterTtl = await listSubscription(actor, account.providerId);
      expect(directCalls).toBe(1);
      expect(directAfterTtl?.subscriptionUsage?.fiveHour?.usedPercent).toBe(22);

      // A short rate limit must not mask a subsequent credential rejection.
      mockNow(start + FIVE_MINUTES_MS + 1500);
      await expect(
        publishUsage(
          run1.execution.firewallToken,
          {
            accountId: account.providerId,
            endpoint: "codex_usage",
            observedAtMs: now(),
            httpStatus: 429,
          },
          "60",
        ),
      ).resolves.toStrictEqual({ status: "published" });
      mockNow(start + FIVE_MINUTES_MS + 2000);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      // A later credits-only response can update the display during backoff.
      mockNow(start + FIVE_MINUTES_MS + 3000);
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: JSON.stringify({
            rate_limit_reset_credits: { available_count: 4 },
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      expect(
        (await listSubscription(actor, account.providerId))
          ?.subscriptionResetCredits,
      ).toBe(4);
      mockNow(start + 2 * FIVE_MINUTES_MS + 3000);
      directCalls = 0;
      const duringCooldown = await listSubscription(actor, account.providerId);
      await expect(heartbeat(run2)).resolves.toStrictEqual({ ok: true });
      expect(directCalls).toBe(0);
      expect(duringCooldown?.subscriptionUsage).toBeNull();

      // After 60m cooldown expires, direct list reads resume.
      directCalls = 0;
      mockNow(start + 70 * 60_000);
      const directAfterCooldown = await listSubscription(
        actor,
        account.providerId,
      );
      expect(directCalls).toBe(1);
      expect(
        directAfterCooldown?.subscriptionUsage?.fiveHour?.usedPercent,
      ).toBe(22);
    },
  );

  it(
    "enforces usage window validation, freshness monotonicity, expiry preservation vs zero clear, and 401 cooldown",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 3, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();

      const initialExpiryIso = new Date(start + 7_200_000).toISOString();
      const upstream = seedDirectCodexServer(start, initialExpiryIso);
      const account = await createCodexAccount(actor, "ws-host-validation");
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        planType: "team",
        subscriptionResetCredits: 3,
        subscriptionResetCreditsNextExpiresAt: initialExpiryIso,
      });

      const { execution } = await launchCodexRun(
        actor,
        tokens,
        "Validation run",
      );
      upstream.disable();

      let t = start + 121_000;
      mockNow(t);

      // Empty or incomplete usage, expired windows, and observations that are
      // stale (>5m) or in the future (>60s) are ignored.
      const invalidPayloads: readonly WebhookSubscriptionUsageRequest[] = [
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: "{}",
        },
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({ rate_limit: { primary_window: {} } }),
        },
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({
            rate_limit: {
              primary_window: {
                used_percent: 50,
                limit_window_seconds: FIVE_HOURS,
                reset_at: Math.floor((t - 1000) / 1000),
              },
            },
          }),
        },
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t - FIVE_MINUTES_MS - 1,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: t }),
        },
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t + 61_000,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: t }),
        },
      ];
      for (const bad of invalidPayloads) {
        await expect(
          publishUsage(execution.firewallToken, bad),
        ).resolves.toStrictEqual({ status: "ignored" });
      }

      // Valid 200 with available_count>0 updates windows/plan/credits and preserves expiry.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: t,
            planType: "pro",
            fiveHourUsed: 65,
            availableCount: 2,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      // Out-of-order observation at or before subscriptionUsageCachedAt is ignored.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: t, fiveHourUsed: 15 }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        planType: "pro",
        subscriptionUsage: { fiveHour: { usedPercent: 65 } },
        subscriptionResetCredits: 2,
        subscriptionResetCreditsNextExpiresAt: initialExpiryIso,
      });

      // available_count === 0 clears stale expiry.
      t += FIVE_MINUTES_MS + 1000;
      mockNow(t);
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: t,
            fiveHourUsed: 75,
            availableCount: 0,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionResetCredits: 0,
        subscriptionResetCreditsNextExpiresAt: null,
      });

      // Host-observed 401 arms 60m cooldown; duplicate 401 during cooldown is ignored.
      t += 10_000;
      mockNow(t);
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t + 1000,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
    },
  );

  it(
    "ignores pre-Reset-Credit and pre-reconnect observations and handles metadata-only updates safely",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 4, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();

      const futureExpiry = new Date(start + 7_200_000).toISOString();
      const upstream = seedDirectCodexServer(start, futureExpiry);
      server.use(
        http.post(DIRECT_CONSUME_URL, () => {
          return HttpResponse.json({ code: "reset" });
        }),
      );

      const account = await createCodexAccount(actor, "ws-race-guards");
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 25 },
        subscriptionResetCredits: 3,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      const { execution } = await launchCodexRun(
        actor,
        tokens,
        "Race guards run",
      );
      upstream.disable();

      // 1. Metadata-only publish with credits + resetCredits > 0 updates both and keeps expiry.
      let t = start + 121_000;
      mockNow(t);
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({
            plan_type: "pro",
            credits: { unlimited: false, balance: "18.5" },
            rate_limit_reset_credits: { available_count: 1 },
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 18.5 },
        subscriptionResetCredits: 1,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      // Delayed out-of-order metadata-only observation older than metadataObservedAtMs
      // (even though newer than subscriptionUsageCachedAt) must be ignored.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t - 1000,
          httpStatus: 200,
          responseBody: JSON.stringify({
            plan_type: "pro",
            credits: { unlimited: false, balance: "99" },
            rate_limit_reset_credits: { available_count: 9 },
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 18.5 },
        subscriptionResetCredits: 1,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      // 2. Credits present with absent resetCredits clears resetCredits and warm expiry.
      t += FIVE_MINUTES_MS + 1000;
      mockNow(t);
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({
            plan_type: "pro",
            credits: { unlimited: false, balance: 15 },
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      const afterAbsentReset = await listSubscription(
        actor,
        account.providerId,
      );
      expect(afterAbsentReset?.subscriptionCredits).toStrictEqual({
        unlimited: false,
        balance: 15,
      });
      expect(afterAbsentReset?.subscriptionResetCredits).toBeUndefined();
      expect(
        afterAbsentReset?.subscriptionResetCreditsNextExpiresAt,
      ).toBeNull();

      // 3. Reset Credit consumption advances updatedAt and clears cache;
      //    delayed observations captured before the reset are ignored.
      const beforeResetMs = t + 5000;
      t += 10_000;
      mockNow(t);
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      await accept(
        app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage(
          {
            headers: userHeaders,
            params: { id: account.providerId },
            body: { idempotencyKey: randomUUID() },
          },
        ),
        [200],
      );
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: beforeResetMs,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: beforeResetMs,
            fiveHourUsed: 95,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Post-reset observation succeeds.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: t, fiveHourUsed: 5 }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      // 4. Reconnecting credentials advances updatedAt; delayed pre-reconnect 401 is ignored.
      const beforeReconnectMs = t + 5000;
      t += 10_000;
      mockNow(t);
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      await accept(
        app()(personalModelProvidersMainContract).upsert({
          headers: userHeaders,
          body: {
            type: "codex-oauth-token",
            authMethod: "auth_json",
            secrets: {
              CODEX_AUTH_JSON: makeCodexAuthJson({
                accountId: "ws-race-guards",
              }),
            },
          },
        }),
        [200, 201],
      );
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: beforeReconnectMs,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Post-reconnect 401 is NOT suppressed by the ignored pre-reconnect 401.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t + 1000,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
    },
  );
});

function makeAntigravityLoadCodeAssistJson(tier: {
  readonly id: string;
  readonly name: string;
}): string {
  return JSON.stringify({
    cloudaicompanionProject: "agy-project-1",
    currentTier: { id: "standard-tier", name: "Standard" },
    paidTier: tier,
  });
}

function makeAntigravityQuotaSummaryJson(options: {
  readonly remainingFraction: number;
  readonly resetTime: string;
  readonly window?: "5h" | "7d";
}): string {
  return JSON.stringify({
    groups: [
      {
        displayName: "Gemini",
        buckets: [
          {
            bucketId: "gemini-primary",
            window: options.window ?? "5h",
            remainingFraction: options.remainingFraction,
            resetTime: options.resetTime,
          },
        ],
      },
    ],
  });
}

async function setupAntigravityRunEnvironment() {
  mockSecretKmsHttp();
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "agy-client.example");
  mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "agy-client-secret");
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  const actor = bdd.user({
    orgId: createUniqueStaffOrgIdFixture(),
    orgRole: "org:admin",
  });
  chatCallbacks.acceptChatObjectStorage();
  runsApi.acceptStorageDownloads();
  runsApi.acceptTelemetryIngest();
  chatCallbacks.disableVapid();
  const runnerId = randomUUID();
  const runnerHostname = `agy-sandbox-usage-${runnerId.slice(0, 8)}.runner.vm0.ai`;
  await runsApi.configureRunnerGroup({
    runnerIdentity: { runnerId, heartbeatGeneration: 1 },
    hostname: runnerHostname,
    heartbeat: { snapshotSequence: 1 },
  });
  await runsApi.grantProEntitlement(actor, { stripeTransport: "http" });
  await setFeatureSwitches(actor, {
    [FeatureSwitchKey.GeminiAntigravity]: true,
  });
  const tokens = new Map<string, string>();
  registerRunCleanup(actor, tokens);
  return {
    actor,
    tokens,
  };
}

async function connectAntigravityAccount(
  actor: ApiTestUser,
  options: {
    readonly googleId: string;
    readonly email: string;
    readonly mode?: "add" | "reconnect";
    readonly modelProviderId?: string;
    readonly failInitialCloudCode?: boolean;
  },
): Promise<string> {
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      if (form.get("grant_type") === "refresh_token") {
        return HttpResponse.json({
          access_token: `agy-refresh-access-${options.googleId}`,
          expires_in: 3599,
          token_type: "Bearer",
        });
      }
      return HttpResponse.json({
        access_token: `agy-signin-access-${options.googleId}`,
        refresh_token: `agy-refresh-${options.googleId}`,
        expires_in: 3599,
        scope:
          "https://www.googleapis.com/auth/cloud-platform https://www.googleapis.com/auth/aicode",
      });
    }),
    http.get("https://www.googleapis.com/oauth2/v1/userinfo", () => {
      return HttpResponse.json({ id: options.googleId, email: options.email });
    }),
  );
  if (options.failInitialCloudCode) {
    server.use(
      http.post(ANTIGRAVITY_LOAD_CODE_ASSIST_URL, () => {
        return HttpResponse.json({ error: "unavailable" }, { status: 503 });
      }),
      http.post(ANTIGRAVITY_QUOTA_SUMMARY_URL, () => {
        return HttpResponse.json({ error: "unavailable" }, { status: 503 });
      }),
    );
  }
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  const deviceApi = app()(antigravityDeviceAuthContract);
  const started = await accept(
    deviceApi.start({
      headers: userHeaders,
      body: {
        ...(options.mode ? { mode: options.mode } : {}),
        ...(options.modelProviderId
          ? { modelProviderId: options.modelProviderId }
          : {}),
      },
    }),
    [200],
  );
  const state =
    new URL(started.body.browserUrl).searchParams.get("state") ?? "";
  const redirect = new URL("http://localhost:51121/oauth-callback");
  redirect.searchParams.set("state", state);
  redirect.searchParams.set("code", `code-${options.googleId}`);
  const completed = await accept(
    deviceApi.complete({
      headers: userHeaders,
      body: {
        sessionToken: started.body.sessionToken,
        authorizationCode: redirect.toString(),
      },
    }),
    [200],
  );
  return completed.body.provider.id;
}

async function launchAntigravityRun(
  actor: ApiTestUser,
  tokens: Map<string, string>,
  prompt: string,
) {
  const launched = await chat.sendAndLaunch(actor, {
    prompt,
    model: "gemini-4-neon",
  });
  const execution = await runsApi.executionInput(launched.runId);
  tokens.set(launched.runId, execution.sandboxToken);
  return { runId: launched.runId, execution };
}

describe("Passive MITM subscription usage webhook (Antigravity)", () => {
  afterEach(() => {
    clearMockNow();
  });

  it("skips the second heartbeat probe when AGY reported quota at startup", async () => {
    const start = Date.UTC(2030, 7, 1);
    mockNow(start);
    const { actor, tokens } = await setupAntigravityRunEnvironment();
    const accountId = await connectAntigravityAccount(actor, {
      googleId: "agy-startup",
      email: "startup@gmail.com",
      failInitialCloudCode: true,
    });
    const run = await launchAntigravityRun(actor, tokens, "AGY startup");
    await expect(heartbeat(run, false)).resolves.toStrictEqual({ ok: true });
    mockNow(start + 1000);
    await expect(
      publishUsage(run.execution.firewallToken, {
        accountId,
        endpoint: "antigravity_quota_summary",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeAntigravityQuotaSummaryJson({
          remainingFraction: 0.65,
          resetTime: new Date(start + 3_600_000).toISOString(),
        }),
      }),
    ).resolves.toStrictEqual({ status: "published" });

    mockNow(start + 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    mockNow(start + 6 * 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  it(
    "handles both arrival orders, concurrent startup webhooks, and 403 cooldown preservation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 7, 1, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupAntigravityRunEnvironment();

      let directCalls = 0;
      let directSucceeds = false;
      const resetAt = new Date(start + 3 * 3_600_000).toISOString();
      server.use(
        http.post(ANTIGRAVITY_LOAD_CODE_ASSIST_URL, () => {
          directCalls += 1;
          if (!directSucceeds) {
            return HttpResponse.json({}, { status: 500 });
          }
          return HttpResponse.json({
            cloudaicompanionProject: "agy-project-1",
            paidTier: { id: "free-tier", name: "Free" },
          });
        }),
        http.post(ANTIGRAVITY_QUOTA_SUMMARY_URL, () => {
          directCalls += 1;
          if (!directSucceeds) {
            return HttpResponse.json({}, { status: 500 });
          }
          return HttpResponse.json({
            groups: [
              {
                displayName: "Gemini",
                buckets: [
                  {
                    bucketId: "gemini-5h-direct",
                    window: "5h",
                    remainingFraction: 0.25,
                    resetTime: new Date(now() + 3_600_000).toISOString(),
                  },
                ],
              },
            ],
          });
        }),
      );

      const accountId = await connectAntigravityAccount(actor, {
        googleId: "agy-order-1",
        email: "order@gmail.com",
      });
      directCalls = 0;

      // Personal Antigravity runs allow quota summary requests under antigravity:cloud-code.
      const run1 = await launchAntigravityRun(
        actor,
        tokens,
        "Antigravity run 1",
      );
      const run2 = await launchAntigravityRun(
        actor,
        tokens,
        "Antigravity run 2",
      );
      expect(
        run1.execution.networkPolicies?.["model-provider:antigravity"],
      ).toMatchObject({
        allow: expect.arrayContaining(["antigravity:cloud-code"]),
      });

      // The first AGY heartbeat leaves the slot available. With no startup
      // report, the next heartbeat can request quota a minute later.
      await expect(heartbeat(run1, false)).resolves.toStrictEqual({ ok: true });
      let t = start + 60_000;
      mockNow(t);
      await expect(heartbeat(run1)).resolves.toStrictEqual({
        ok: true,
        fetchSubscriptionUsage: true,
      });

      // Order A: load_code_assist arrives first (updates plan without marking quota fresh), then quota_summary.
      t += 1000;
      mockNow(t);
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-pro-tier",
            name: "Google AI Pro",
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      // A delayed load_code_assist 403 older than the published load_code_assist 200 is ignored
      // even when quota_summary has not landed yet.
      await expect(heartbeat(run1)).resolves.toStrictEqual({ ok: true });
      await listSubscription(actor, accountId);
      expect(directCalls).toBe(0);
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t - 500,
          httpStatus: 403,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      mockNow(t + 200);
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_quota_summary",
          observedAtMs: t + 200,
          httpStatus: 200,
          responseBody: makeAntigravityQuotaSummaryJson({
            remainingFraction: 0.65,
            resetTime: resetAt,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      const afterOrderA = await listSubscription(actor, accountId);
      expect(directCalls).toBe(0);
      expect(afterOrderA).toMatchObject({
        planType: "pro",
        subscriptionUsage: {
          fiveHour: { usedPercent: 35, remainingPercent: 65, resetAt },
        },
        subscriptionUsageCachedAt: new Date(t + 200).toISOString(),
      });

      // Order B: quota_summary arrives with a newer timestamp first, then load_code_assist with an earlier
      // timestamp (but newer than prior metadataObservedAtMs) still updates planType independently.
      t += FIVE_MINUTES_MS + 5000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_quota_summary",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeAntigravityQuotaSummaryJson({
            remainingFraction: 0.5,
            resetTime: resetAt,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t - 1000,
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-ultra-tier",
            name: "Google AI Ultra",
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      const afterOrderB = await listSubscription(actor, accountId);
      expect(afterOrderB).toMatchObject({
        planType: "ultra",
        subscriptionUsage: {
          fiveHour: { usedPercent: 50, remainingPercent: 50 },
        },
        subscriptionUsageCachedAt: new Date(t).toISOString(),
      });

      // Concurrent startup webhooks (load_code_assist + quota_summary) both succeed via bounded CAS retry.
      t += 20_000;
      mockNow(t);
      const concurrentResults = await Promise.all([
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-pro-tier",
            name: "Google AI Pro",
          }),
        }),
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_quota_summary",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeAntigravityQuotaSummaryJson({
            remainingFraction: 0.8,
            resetTime: resetAt,
          }),
        }),
      ]);
      expect(concurrentResults).toStrictEqual([
        { status: "published" },
        { status: "published" },
      ]);
      await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
        planType: "pro",
        subscriptionUsage: {
          fiveHour: { usedPercent: 20, remainingPercent: 80 },
        },
      });

      // Unrecognized tier, ineligibleTiers, and un-onboarded payloads are ignored and preserve verified planType.
      t += 5000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "mystery-tier",
            name: "Mystery",
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({
            cloudaicompanionProject: "agy-project-1",
            currentTier: { id: "standard-tier", name: "Standard" },
            paidTier: { id: "g1-ultra-tier", name: "Google AI Ultra" },
            ineligibleTiers: [{ reasonCode: "INELIGIBLE_ACCOUNT" }],
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({}),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
        planType: "pro",
      });

      // A rate limit from another Run is not a prior authorization failure.
      t += 1000;
      mockNow(t);
      await expect(
        publishUsage(
          run1.execution.firewallToken,
          {
            accountId,
            endpoint: "antigravity_load_code_assist",
            observedAtMs: t,
            httpStatus: 429,
          },
          "60",
        ),
      ).resolves.toStrictEqual({ status: "published" });

      // The first 403 starts a full hour. Repeated 403s do not extend it.
      t += 1000;
      mockNow(t);
      const authRetryAt = t + 60 * 60_000;
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_quota_summary",
          observedAtMs: t,
          httpStatus: 403,
          responseBody: JSON.stringify({
            error: {
              code: 403,
              status: "PERMISSION_DENIED",
              details: [
                {
                  "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                  reason: "SUBSCRIPTION_REQUIRED",
                },
              ],
            },
          }),
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      t += 1000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_quota_summary",
          observedAtMs: t,
          httpStatus: 403,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // 200 load_code_assist during 60m 403 cooldown updates planType WITHOUT clearing usageRetryAfterMs or cached quota.
      t += 1000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-ultra-tier",
            name: "Google AI Ultra",
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      const freshDuringCooldown = await listSubscription(actor, accountId);
      expect(directCalls).toBe(0);
      expect(freshDuringCooldown).toMatchObject({
        planType: "ultra",
        subscriptionUsage: { fiveHour: { usedPercent: 20 } },
      });

      // Even after 5m TTL, cooldown suppresses direct list reads.
      t += FIVE_MINUTES_MS + 10_000;
      mockNow(t);
      const staleDuringCooldown = await listSubscription(actor, accountId);
      await expect(heartbeat(run2)).resolves.toStrictEqual({ ok: true });
      expect(directCalls).toBe(0);
      expect(staleDuringCooldown).toMatchObject({
        planType: "ultra",
        subscriptionUsage: null,
      });

      // A plan update must retain the fact that a 403 was already recorded.
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: now(),
          httpStatus: 403,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      mockNow(authRetryAt - 1);
      await expect(heartbeat(run1)).resolves.toStrictEqual({ ok: true });
      directSucceeds = true;
      mockNow(authRetryAt);
      const directAfterCooldown = await listSubscription(actor, accountId);
      expect(directCalls).toBe(2);
      expect(directAfterCooldown).toMatchObject({
        planType: "free",
        subscriptionUsage: { fiveHour: { usedPercent: 75 } },
      });
    },
  );

  it(
    "enforces cross-provider endpoint isolation, A->B switch isolation, and post-completion rejection for Antigravity",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 7, 2, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupAntigravityRunEnvironment();

      const codexAccount = await createCodexAccount(actor, "ws-cross-check");
      const agyAccountA = await connectAntigravityAccount(actor, {
        googleId: "agy-iso-a",
        email: "a@gmail.com",
        failInitialCloudCode: true,
      });

      const [codexRun, agyRun] = await Promise.all([
        launchCodexRun(actor, tokens, "Cross-provider Codex run"),
        launchAntigravityRun(actor, tokens, "Cross-provider Antigravity run"),
      ]);

      // Cross-provider endpoints are rejected cleanly.
      await expect(
        publishUsage(agyRun.execution.firewallToken, {
          accountId: agyAccountA,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: now() }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(codexRun.execution.firewallToken, {
          accountId: codexAccount.providerId,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-pro-tier",
            name: "Google AI Pro",
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Connect Account B and activate it -> Run bound to A cannot publish to B.
      const agyAccountB = await connectAntigravityAccount(actor, {
        googleId: "agy-iso-b",
        email: "b@gmail.com",
        mode: "add",
        failInitialCloudCode: true,
      });
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      await accept(
        app()(personalModelProviderAccountsByIdContract).activate({
          headers: userHeaders,
          params: { id: agyAccountB },
          body: {},
        }),
        [200],
      );
      await expect(
        publishUsage(agyRun.execution.firewallToken, {
          accountId: agyAccountB,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-ultra-tier",
            name: "Google AI Ultra",
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Bound run publishes strictly to Account A, then rejects post-completion deliveries.
      await expect(
        publishUsage(agyRun.execution.firewallToken, {
          accountId: agyAccountA,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-pro-tier",
            name: "Google AI Pro",
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      await webhooks.requestAgentComplete(
        { runId: agyRun.runId, exitCode: 0 },
        { authorization: `Bearer ${agyRun.execution.sandboxToken}` },
        [200],
      );
      tokens.delete(agyRun.runId);
      await flushApiTasksForTest();

      await expect(
        publishUsage(agyRun.execution.firewallToken, {
          accountId: agyAccountA,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: now() + 1000,
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-ultra-tier",
            name: "Google AI Ultra",
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
    },
  );
});
