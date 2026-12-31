import { chatActionsContract } from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { cronRefreshCodexTokensContract } from "@okouai/api-contracts/contracts/cron";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { runInnerVoiceContract } from "@okouai/api-contracts/contracts/runners";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersByTypeContract,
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
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { createDeferredPromise } from "../../utils";
import { cronRefreshCodexTokensRoutes } from "../cron-refresh-codex-tokens";
import { meModelProvidersResetSubscriptionRoutes } from "../me-model-providers-reset-subscription";
import { codexRefreshHandler } from "./helpers/codex-refresh";
import { featureSwitchesRoutes } from "../feature-switches";
import { antigravityDeviceAuthRoutes } from "../model-provider-device-auth";
import { meModelProviderAccountRoutes } from "../me-model-provider-accounts";
import {
  meModelProvidersListRoutes,
  meThirdPartySubscriptionsListRoutes,
} from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { runInnerVoiceRoutes } from "../run-inner-voice";
import { webhooksSubscriptionUsageRoutes } from "../webhooks-subscription-usage";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  makeCodexAuthJson,
  makeCodexJwt,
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
  ...cronRefreshCodexTokensRoutes,
  ...meModelProvidersResetSubscriptionRoutes,
  ...featureSwitchesRoutes,
  ...meModelProvidersListRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProviderAccountRoutes,
  ...meModelProvidersUpsertRoutes,
  ...runInnerVoiceRoutes,
  ...webhooksSubscriptionUsageRoutes,
]);

function app() {
  return setupApp({ context, routes });
}

async function subscriptionReminder(execution: { sandboxToken: string }) {
  const response = await accept(
    app()(runInnerVoiceContract).subscriptionUsage({
      headers: { authorization: `Bearer ${execution.sandboxToken}` },
      body: {},
    }),
    [200],
  );
  return response.body.prompt;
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
  const matches = listed.body.subscriptions.filter((sub) => {
    return sub.id === accountId;
  });
  expect(matches).toHaveLength(1);
  return matches[0];
}

async function listPersonalProvider(actor: ApiTestUser, accountId: string) {
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  const listed = await accept(
    app()(personalModelProvidersMainContract).list({
      headers: userHeaders,
    }),
    [200],
  );
  const matches = listed.body.modelProviders.filter((provider) => {
    return provider.id === accountId;
  });
  expect(matches).toHaveLength(1);
  return matches[0];
}

function makeChatgptUsageJson(options: {
  readonly baseMs: number;
  readonly planType?: string;
  readonly workspaceName?: string;
  readonly fiveHourUsed?: number;
  readonly weeklyUsed?: number;
  readonly balance?: number;
  readonly availableCount?: number;
}): string {
  return JSON.stringify({
    plan_type: options.planType ?? "pro",
    ...(options.workspaceName ? { workspace_name: options.workspaceName } : {}),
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
  email?: string,
) {
  mockCodexDeviceAuthProvider({ accountId, email });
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

async function createCodexAccount(
  actor: ApiTestUser,
  accountId: string,
  email?: string,
) {
  return await runsApi.createPersonalModelProvider(actor, {
    type: "codex-oauth-token",
    authMethod: "auth_json",
    secrets: {
      CODEX_AUTH_JSON: makeCodexAuthJson({ accountId, email }),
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

function publishDetails(
  token: string,
  accountId: string,
  observedAtMs: number,
  expiry: string,
) {
  return publishUsage(token, {
    accountId,
    endpoint: "codex_reset_credits",
    observedAtMs,
    httpStatus: 200,
    responseBody: JSON.stringify({
      credits: [
        {
          status: "available",
          expires_at: new Date(observedAtMs - 1000).toISOString(),
        },
        {
          status: "used",
          expires_at: new Date(observedAtMs + 1000).toISOString(),
        },
        { status: "available", expires_at: "2099-01-01T00:00:00Z" },
        { status: "available", expires_at: expiry },
      ],
    }),
  });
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

  it("only steers below a live shared quota threshold without reserving a refresh", async () => {
    const start = Date.UTC(2030, 6, 1);
    mockNow(start);
    const run = await startClaudeRun();
    expect(run.execution.featureFlags?.subscriptionUsageReminder).toBeTruthy();
    await expect(subscriptionReminder(run.execution)).resolves.toBeNull();
    await expect(heartbeat(run)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
    await run.publish({
      five_hour: { utilization: 95 },
      seven_day: { utilization: 99 },
      seven_day_opus: { utilization: 100 },
    });
    await expect(subscriptionReminder(run.execution)).resolves.toBeNull();

    mockNow(start + FIVE_MINUTES_MS);
    await run.publish({
      seven_day: {
        utilization: 99.5,
        resets_at: new Date(start + 2 * FIVE_MINUTES_MS).toISOString(),
      },
    });
    const prompt = await subscriptionReminder(run.execution);
    expect(prompt).toMatch(/^Okou Inner Voice\./u);
    expect(prompt).toContain("Wrap up now");
    expect(prompt).toContain("summarize");
    mockNow(start + 2 * FIVE_MINUTES_MS);
    await expect(subscriptionReminder(run.execution)).resolves.toBeNull();

    await run.publish({ five_hour: { utilization: 95.1 } });
    await expect(subscriptionReminder(run.execution)).resolves.toBe(prompt);
  });

  it("keeps Claude bindings without an external account ID private", async () => {
    mockNow(Date.UTC(2030, 6, 1));
    const first = await startClaudeRun();
    const second = await startClaudeRun();
    await first.publish({ five_hour: { utilization: 12 } });
    await expect(
      listSubscription(second.actor, second.accountId),
    ).resolves.toMatchObject({
      subscriptionUsage: null,
    });
    await expect(heartbeat(second)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  it("only reserves Claude usage on request, then exposes the reported quota", async () => {
    const start = Date.UTC(2030, 6, 1, 0, 0, 0, 123);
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
    await expect(
      listSubscription(run.actor, run.accountId),
    ).resolves.toMatchObject({
      subscriptionUsageCachedAt: new Date(start + 60_000).toISOString(),
      subscriptionUsage: {
        fiveHour: { usedPercent: 12, remainingPercent: 88 },
      },
    });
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
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionUsageCachedAt: new Date(start).toISOString(),
      subscriptionUsage: {
        fiveHour: { remainingPercent: 100 },
        weekly: { remainingPercent: 62.5 },
      },
    });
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

  const memberEmail = "member@example.com";

  async function startWorkspaceRun(workspaceId: string, email = memberEmail) {
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const { id } = await addCodexAccountViaDeviceAuth(
      actor,
      workspaceId,
      email,
    );
    const run = await launchCodexRun(actor, tokens, "Use the shared workspace");
    return { ...run, actor, id };
  }

  it("omits Guest subscription checks when the member disables reminders", async () => {
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    await createCodexAccount(actor, randomUUID());
    await setFeatureSwitches(actor, {
      [FeatureSwitchKey.SubscriptionUsageReminder]: false,
    });
    const run = await launchCodexRun(actor, tokens, "No quota reminders");
    expect(
      run.execution.featureFlags?.subscriptionUsageReminder,
    ).toBeUndefined();
  });

  it("shares one first grant and snapshot across organizations while isolating credentials", async () => {
    const start = Date.UTC(2030, 6, 6);
    mockNow(start);
    const workspaceId = randomUUID();
    const first = await startWorkspaceRun(workspaceId);
    const second = await startWorkspaceRun(
      workspaceId,
      "  Member@EXAMPLE.com\u3000",
    );
    expect(first.id).not.toBe(second.id);
    expect(first.actor.orgId).not.toBe(second.actor.orgId);
    const grant = { ok: true, fetchSubscriptionUsage: true };
    const grants = await Promise.all([heartbeat(first), heartbeat(second)]);
    expect(grants).toStrictEqual(expect.arrayContaining([grant, { ok: true }]));

    mockNow(start + 1000);
    await publishUsage(first.execution.firewallToken, {
      accountId: first.id,
      endpoint: "codex_usage",
      observedAtMs: now(),
      httpStatus: 200,
      responseBody: makeChatgptUsageJson({
        baseMs: now(),
        planType: "pro",
        workspaceName: "Shared Workspace",
      }),
    });
    await expect(
      listSubscription(second.actor, second.id),
    ).resolves.toMatchObject({
      planType: "pro",
      workspaceName: "Shared Workspace",
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
      subscriptionCredits: { balance: 18.5, unlimited: false },
      subscriptionResetCredits: 2,
    });
    await expect(
      listPersonalProvider(second.actor, second.id),
    ).resolves.toMatchObject({
      planType: "pro",
      workspaceName: "Shared Workspace",
    });
    // A later success on the first credential cannot supersede the second's 401.
    await expect(
      publishUsage(second.execution.firewallToken, {
        accountId: second.id,
        endpoint: "codex_usage",
        observedAtMs: start,
        httpStatus: 401,
      }),
    ).resolves.toStrictEqual({ status: "auth_rejected" });
    mockNow(now() + FIVE_MINUTES_MS);
    await expect(heartbeat(second)).resolves.toStrictEqual({ ok: true });
    await expect(heartbeat(first)).resolves.toStrictEqual(grant);
    mocks.clerk.session(second.actor.userId, second.actor.orgId, "org:admin");
    await expect(
      accept(
        app()(personalModelProviderAccountsByIdContract).activate({
          headers: userHeaders,
          params: { id: second.id },
          body: {},
        }),
        [200],
      ),
    ).resolves.toMatchObject({
      body: {
        id: second.id,
        planType: "pro",
        workspaceName: "Shared Workspace",
      },
    });
    const thirdEnv = await setupSubscriptionRunEnvironment();
    const thirdProvider = await addCodexAccountViaDeviceAuth(
      thirdEnv.actor,
      workspaceId,
      memberEmail,
    );
    expect(thirdProvider).toMatchObject({
      planType: "pro",
      workspaceName: "Shared Workspace",
    });
    mocks.clerk.session(second.actor.userId, second.actor.orgId, "org:admin");
    await accept(
      app()(personalModelProviderAccountsByIdContract).delete({
        headers: userHeaders,
        params: { id: second.id },
      }),
      [204],
    );
    await expect(
      listSubscription(first.actor, first.id),
    ).resolves.toMatchObject({
      planType: "pro",
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
    });
  });

  it("binds a chat reset to one provider receipt across concurrent decisions", async () => {
    const run = await startWorkspaceRun(randomUUID());
    await heartbeat(run);
    await publishUsage(run.execution.firewallToken, {
      accountId: run.id,
      endpoint: "codex_usage",
      observedAtMs: now(),
      httpStatus: 200,
      responseBody: makeChatgptUsageJson({ baseMs: now(), fiveHourUsed: 100 }),
    });
    let consumed = 0;
    server.use(
      http.post(DIRECT_CONSUME_URL, () => {
        consumed++;
        return HttpResponse.json({ code: "reset" });
      }),
    );
    mocks.clerk.session(run.actor.userId, run.actor.orgId, "org:admin");
    const actions = setupApp({ context, routes: chatActionsRoutes })(
      chatActionsContract,
    );
    const created = await accept(
      actions.create({
        headers: userHeaders,
        body: {
          schemaVersion: 1,
          request: {
            actionType: "subscription.reset",
            arguments: { accountId: run.id },
          },
        },
      }),
      [201],
    );
    const params = { actionId: created.body.actionId };
    const read = await accept(
      actions.get({ headers: userHeaders, params }),
      [200],
    );
    expect(read.body.dialog.reviewRequired).toBeTruthy();
    expect(read.body.dialog.details).toStrictEqual(
      expect.arrayContaining([
        memberEmail,
        "Remaining resets: 2",
        "5h remaining: 0%",
        "Weekly remaining: 70%",
      ]),
    );
    expect(read.body.dialog.details.join(" ")).not.toContain(run.id);
    expect(consumed).toBe(0);
    const decide = () => {
      return accept(
        actions.decide({
          headers: userHeaders,
          params,
          body: { choice: "approve" },
        }),
        [200, 409],
      );
    };
    await Promise.all([decide(), decide()]);
    expect((await decide()).body).toMatchObject({
      status: "completed",
      continued: false,
      dialog: { title: "Codex usage reset", actions: [] },
    });
    expect(consumed).toBe(1);
  });

  it("isolates grants, reports, cooldowns and resets between members of one workspace", async () => {
    const start = Date.UTC(2030, 6, 6);
    mockNow(start);
    const workspaceId = randomUUID();
    const first = await startWorkspaceRun(workspaceId);
    const second = await startWorkspaceRun(workspaceId, "other@example.com");
    const grant = { ok: true, fetchSubscriptionUsage: true };
    await expect(
      Promise.all([heartbeat(first), heartbeat(second)]),
    ).resolves.toStrictEqual([grant, grant]);

    const report = (run: typeof first, used: number, balance: number) => {
      return publishUsage(run.execution.firewallToken, {
        accountId: run.id,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({
          baseMs: now(),
          fiveHourUsed: used,
          balance,
        }),
      });
    };
    await report(first, 100, 3);
    mockNow(start + 1000);
    await report(second, 25, 9);
    await expect(subscriptionReminder(first.execution)).resolves.toContain(
      "Wrap up now",
    );
    await expect(subscriptionReminder(second.execution)).resolves.toBeNull();
    await expect(
      listSubscription(first.actor, first.id),
    ).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 100 } },
      subscriptionCredits: { balance: 3 },
      subscriptionUsageCachedAt: new Date(start).toISOString(),
    });
    await publishUsage(
      first.execution.firewallToken,
      {
        accountId: first.id,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 429,
      },
      "1800",
    );
    server.use(
      http.post(DIRECT_CONSUME_URL, () => {
        return HttpResponse.json({ code: "reset" });
      }),
    );
    mocks.clerk.session(first.actor.userId, first.actor.orgId, "org:admin");
    await accept(
      app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers: userHeaders,
        params: { id: first.id },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    await expect(
      listSubscription(first.actor, first.id),
    ).resolves.toMatchObject({
      subscriptionUsage: null,
      subscriptionNextResetAt: null,
    });
    await expect(subscriptionReminder(first.execution)).resolves.toBeNull();
    await expect(
      listSubscription(second.actor, second.id),
    ).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 25 } },
      subscriptionCredits: { balance: 9 },
      subscriptionResetCredits: 2,
      subscriptionUsageCachedAt: new Date(start + 1000).toISOString(),
    });
    mockNow(start + 1000 + FIVE_MINUTES_MS);
    await expect(heartbeat(first)).resolves.toStrictEqual({ ok: true });
    await expect(heartbeat(second)).resolves.toStrictEqual(grant);
  });

  it.each([
    {
      scenario: "the same email in different workspaces",
      email: memberEmail,
      sameWorkspace: false,
    },
    {
      scenario: "blank emails in the same workspace",
      email: " ",
      sameWorkspace: true,
    },
  ])(
    "keeps snapshots separate for $scenario",
    async ({ email, sameWorkspace }) => {
      const workspaceId = randomUUID();
      const first = await startWorkspaceRun(workspaceId, email);
      await publishUsage(first.execution.firewallToken, {
        accountId: first.id,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({ baseMs: now() }),
      });
      const { actor } = await setupSubscriptionRunEnvironment();
      const { id } = await addCodexAccountViaDeviceAuth(
        actor,
        sameWorkspace ? workspaceId : randomUUID(),
        email,
      );
      await expect(
        listSubscription(first.actor, first.id),
      ).resolves.toMatchObject({
        subscriptionUsage: { fiveHour: { usedPercent: 45 } },
      });
      await expect(listSubscription(actor, id)).resolves.toMatchObject({
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
        subscriptionNextResetAt: null,
      });
    },
  );

  it("requires evidence of workspace access before exposing another binding's usage to an import", async () => {
    const start = Date.UTC(2030, 6, 6);
    mockNow(start);
    const workspaceId = randomUUID();
    const first = await startWorkspaceRun(workspaceId);
    await publishUsage(first.execution.firewallToken, {
      accountId: first.id,
      endpoint: "codex_usage",
      observedAtMs: now(),
      httpStatus: 200,
      responseBody: makeChatgptUsageJson({ baseMs: now() }),
    });
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const { providerId } = await createCodexAccount(
      actor,
      workspaceId,
      memberEmail,
    );
    const hidden = {
      planType: "plus",
      subscriptionUsage: null,
      subscriptionNextResetAt: null,
      subscriptionUsageCachedAt: null,
    };
    await expect(listSubscription(actor, providerId)).resolves.toMatchObject(
      hidden,
    );
    await expect(
      listPersonalProvider(actor, providerId),
    ).resolves.toMatchObject({ planType: "plus" });
    const run = await launchCodexRun(
      actor,
      tokens,
      "Confirm the imported workspace",
    );
    // A rate limit does not authenticate the imported token.
    await expect(
      publishUsage(
        run.execution.firewallToken,
        {
          accountId: providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 429,
        },
        "1800",
      ),
    ).resolves.toStrictEqual({ status: "published" });
    mockNow(start + FIVE_MINUTES_MS);
    await expect(heartbeat(first)).resolves.toStrictEqual({ ok: true });
    await expect(listSubscription(actor, providerId)).resolves.toMatchObject(
      hidden,
    );
    await publishUsage(run.execution.firewallToken, {
      accountId: providerId,
      endpoint: "codex_usage",
      observedAtMs: now(),
      httpStatus: 200,
      responseBody: JSON.stringify({ plan_type: "plus" }),
    });
    await expect(listSubscription(actor, providerId)).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
      subscriptionUsageCachedAt: new Date(start).toISOString(),
    });
  });

  it("shares reset invalidation and 429 backoff but only supersedes the resetting credential's 401", async () => {
    const start = Date.UTC(2030, 6, 6);
    mockNow(start);
    const workspaceId = randomUUID();
    const first = await startWorkspaceRun(workspaceId);
    const second = await startWorkspaceRun(workspaceId);
    const report = () => {
      return publishUsage(first.execution.firewallToken, {
        accountId: first.id,
        endpoint: "codex_usage",
        observedAtMs: start,
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({
          baseMs: start,
          planType: "pro",
          workspaceName: "Reset Workspace",
          fiveHourUsed: 100,
        }),
      });
    };
    await report();
    await publishUsage(
      first.execution.firewallToken,
      {
        accountId: first.id,
        endpoint: "codex_reset_credits",
        observedAtMs: start,
        httpStatus: 429,
      },
      "1800",
    );
    mockNow(start + 60_000);
    server.use(
      http.post(DIRECT_CONSUME_URL, () => {
        return HttpResponse.json({ code: "reset" });
      }),
    );
    mocks.clerk.session(second.actor.userId, second.actor.orgId, "org:admin");
    await accept(
      app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers: userHeaders,
        params: { id: second.id },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    await expect(report()).resolves.toStrictEqual({ status: "ignored" });
    // Both failures predate the reset. Only the second credential was used
    // successfully after the 401, so the first still needs token rotation.
    const delayedFailure = (run: typeof first) => {
      return publishUsage(run.execution.firewallToken, {
        accountId: run.id,
        endpoint: "codex_usage",
        observedAtMs: start + 30_000,
        httpStatus: 401,
      });
    };
    await expect(delayedFailure(first)).resolves.toStrictEqual({
      status: "auth_rejected",
    });
    await expect(delayedFailure(second)).resolves.toStrictEqual({
      status: "ignored",
    });
    await expect(
      listSubscription(first.actor, first.id),
    ).resolves.toMatchObject({
      planType: "pro",
      workspaceName: "Reset Workspace",
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
      subscriptionNextResetAt: null,
    });
    await expect(
      listSubscription(second.actor, second.id),
    ).resolves.toMatchObject({
      planType: "pro",
      workspaceName: "Reset Workspace",
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
      subscriptionNextResetAt: null,
    });
    await expect(
      listPersonalProvider(second.actor, second.id),
    ).resolves.toMatchObject({
      planType: "pro",
      workspaceName: "Reset Workspace",
    });
    mockNow(start + FIVE_MINUTES_MS);
    await expect(heartbeat(second)).resolves.toStrictEqual({ ok: true });
    mockNow(start + 30 * 60_000);
    await expect(heartbeat(second)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  async function startPendingReset(actor: ApiTestUser, id: string) {
    const started = createDeferredPromise<void>(context.signal);
    const finish = createDeferredPromise<void>(context.signal);
    server.use(
      http.post(DIRECT_CONSUME_URL, async () => {
        started.resolve();
        await finish.promise;
        return HttpResponse.json({ code: "reset" });
      }),
    );
    mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
    const accounts = app()(personalModelProviderAccountsByIdContract);
    const reset = accounts.resetSubscriptionUsage({
      headers: userHeaders,
      params: { id },
      body: { idempotencyKey: randomUUID() },
    });
    await started.promise;
    return async () => {
      finish.resolve();
      await accept(reset, [200]);
    };
  }

  it("invalidates an in-flight sibling report even if the resetting member disconnects", async () => {
    const start = Date.UTC(2030, 6, 6);
    mockNow(start);
    const workspaceId = randomUUID();
    const sibling = await startWorkspaceRun(workspaceId);
    const { actor } = await setupSubscriptionRunEnvironment();
    const { id } = await addCodexAccountViaDeviceAuth(
      actor,
      workspaceId,
      memberEmail,
    );
    const finishReset = await startPendingReset(actor, id);
    const accounts = app()(personalModelProviderAccountsByIdContract);
    await accept(
      accounts.delete({ headers: userHeaders, params: { id } }),
      [204],
    );
    mockNow(start + 1000);
    await publishUsage(sibling.execution.firewallToken, {
      accountId: sibling.id,
      endpoint: "codex_usage",
      observedAtMs: now(),
      httpStatus: 200,
      responseBody: makeChatgptUsageJson({ baseMs: now() }),
    });
    await expect(
      listSubscription(sibling.actor, sibling.id),
    ).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
    });
    mockNow(start + 2000);
    await finishReset();
    await expect(
      listSubscription(sibling.actor, sibling.id),
    ).resolves.toMatchObject({
      subscriptionUsage: null,
      subscriptionResetCreditsNextExpiresAt: null,
    });
  });

  it("accepts a new member's report observed while the previous member's reset was in flight", async () => {
    const start = Date.UTC(2030, 6, 6);
    mockNow(start);
    const workspaceId = randomUUID();
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const { id } = await addCodexAccountViaDeviceAuth(
      actor,
      workspaceId,
      memberEmail,
    );
    const finishReset = await startPendingReset(actor, id);
    mockNow(start + 1000);
    const next = await addCodexAccountViaDeviceAuth(
      actor,
      workspaceId,
      "new@example.com",
    );
    expect(next.id).toBe(id);
    const run = await launchCodexRun(actor, tokens, "Use the new membership");
    const observedAtMs = now();
    mockNow(start + 2000);
    await finishReset();
    await expect(
      publishUsage(run.execution.firewallToken, {
        accountId: next.id,
        endpoint: "codex_usage",
        observedAtMs,
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({ baseMs: observedAtMs }),
      }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, next.id)).resolves.toMatchObject({
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
      subscriptionUsageCachedAt: new Date(observedAtMs).toISOString(),
    });
  });

  it("merges concurrent Codex responses and expires the reported credit count without hiding quota", async () => {
    const start = Date.UTC(2030, 6, 6);
    mockNow(start);
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const { providerId: accountId } = await createCodexAccount(
      actor,
      randomUUID(),
    );
    const { execution, runId } = await launchCodexRun(
      actor,
      tokens,
      "Observe both Codex responses",
    );
    const token = execution.firewallToken;
    const expiry = new Date(start + 60_000).toISOString();
    const summary = (count: number, observedAtMs = now()) => {
      return publishUsage(token, {
        accountId,
        endpoint: "codex_usage",
        observedAtMs,
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({
          baseMs: observedAtMs,
          availableCount: count,
          balance: 0,
        }),
      });
    };
    const results = await Promise.all([
      summary(2),
      publishDetails(token, accountId, start, expiry),
    ]);
    expect(
      results.map((result) => {
        return result.status;
      }),
    ).toStrictEqual(["published", "published"]);
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionResetCredits: 2,
      subscriptionResetCreditsNextExpiresAt: expiry,
      subscriptionCredits: { balance: 0, unlimited: false },
      subscriptionUsageCachedAt: new Date(start).toISOString(),
    });
    mockNow(start + 60_000);
    const expired = await listSubscription(actor, accountId);
    expect(expired?.subscriptionResetCredits).toBeUndefined();
    expect(expired?.subscriptionResetCreditsNextExpiresAt).toBeNull();
    expect(expired?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
    await expect(summary(1)).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionResetCredits: 1,
      subscriptionResetCreditsNextExpiresAt: null,
    });
    // The next pair can have the same capture time even when the summary
    // reaches us first. Expiring the old date must not suppress the new one.
    const nextExpiry = new Date(start + 61_000).toISOString();
    await expect(
      publishDetails(token, accountId, now(), nextExpiry),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionResetCredits: 1,
      subscriptionResetCreditsNextExpiresAt: nextExpiry,
    });
    mockNow(start + 61_000);
    // A later detail report alone cannot restore the now-expired count.
    const laterExpiry = new Date(start + 3_600_000).toISOString();
    await expect(
      publishDetails(token, accountId, now(), laterExpiry),
    ).resolves.toStrictEqual({ status: "published" });
    const pendingSummary = await listSubscription(actor, accountId);
    expect(pendingSummary?.subscriptionResetCredits).toBeUndefined();
    expect(pendingSummary?.subscriptionResetCreditsNextExpiresAt).toBeNull();

    // Details rolled over first. A summary from just before expiry still
    // updates the quota, but cannot pair the old count with the new date.
    const beforeExpiry = now() - 1;
    await expect(summary(1, beforeExpiry)).resolves.toStrictEqual({
      status: "published",
    });
    const delayed = await listSubscription(actor, accountId);
    expect(delayed?.subscriptionUsageCachedAt).toBe(
      new Date(beforeExpiry).toISOString(),
    );
    expect(delayed?.subscriptionResetCredits).toBeUndefined();
    expect(delayed?.subscriptionResetCreditsNextExpiresAt).toBeNull();

    await expect(summary(3)).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionResetCredits: 3,
      subscriptionResetCreditsNextExpiresAt: laterExpiry,
    });
    await expect(
      publishUsage(token, {
        accountId,
        endpoint: "codex_reset_credits",
        observedAtMs: now(),
        httpStatus: 401,
      }),
    ).resolves.toStrictEqual({ status: "ignored" });
    mockNow(start + 61_000 + FIVE_MINUTES_MS);
    await expect(heartbeat({ runId, execution })).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  it.each(["usage", "balance"])(
    "keeps the latest Codex profile, quota and credits when %s arrives first",
    async (first) => {
      const start = Date.UTC(2030, 6, 8);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();
      const { providerId: accountId } = await createCodexAccount(
        actor,
        randomUUID(),
      );
      const { execution } = await launchCodexRun(
        actor,
        tokens,
        "Observe profile",
      );
      const token = execution.firewallToken;
      const summary = (observedAtMs: number, responseBody: string) => {
        return publishUsage(token, {
          accountId,
          endpoint: "codex_usage",
          observedAtMs,
          httpStatus: 200,
          responseBody,
        });
      };

      mockNow(start + 3000);
      await summary(
        now(),
        JSON.stringify({ plan_type: "pro", workspace_name: "New workspace" }),
      );
      // The newer balance has no quota. Either order must preserve both.
      const usage = () => {
        return summary(
          start + 1000,
          makeChatgptUsageJson({
            baseMs: start,
            planType: "plus",
            availableCount: 2,
          }),
        );
      };
      const balance = () => {
        return summary(
          start + 1500,
          JSON.stringify({
            plan_type: "plus",
            credits: { unlimited: false, balance: "18.5" },
            rate_limit_reset_credits: { available_count: 1 },
          }),
        );
      };
      const reports = first === "usage" ? [usage, balance] : [balance, usage];
      for (const report of reports) {
        await expect(report()).resolves.toStrictEqual({ status: "published" });
      }
      await expect(
        summary(
          start + 2000,
          JSON.stringify({
            plan_type: "plus",
            workspace_name: "Old workspace",
          }),
        ),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
        planType: "pro",
        workspaceName: "New workspace",
        subscriptionUsageCachedAt: new Date(start + 1000).toISOString(),
        subscriptionCredits: { balance: 18.5 },
        subscriptionResetCredits: 1,
      });

      // The profile is newer than the expiry, but the count is older.
      await publishDetails(
        token,
        accountId,
        start,
        new Date(start + 2000).toISOString(),
      );
      const expired = await listSubscription(actor, accountId);
      expect(expired?.subscriptionResetCredits).toBeUndefined();
      expect(expired?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
    },
  );

  it.each(["old", "new"])(
    "retires the old count when %s credit details arrive first",
    async (first) => {
      const start = Date.UTC(2030, 6, 7);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();
      const { providerId: accountId } = await createCodexAccount(
        actor,
        randomUUID(),
      );
      const { execution } = await launchCodexRun(
        actor,
        tokens,
        "Delayed details",
      );
      const token = execution.firewallToken;
      const deadline = start + 1000;
      const expiry = new Date(deadline).toISOString();
      await publishUsage(token, {
        accountId,
        endpoint: "codex_usage",
        observedAtMs: start,
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({
          baseMs: start,
          availableCount: 2,
        }),
      });
      mockNow(deadline);
      const nextExpiry = new Date(deadline + 3_600_000).toISOString();
      const oldDetails = () => {
        return publishDetails(token, accountId, start, expiry);
      };
      const newDetails = () => {
        return publishDetails(token, accountId, deadline, nextExpiry);
      };
      const reports =
        first === "old" ? [oldDetails, newDetails] : [newDetails, oldDetails];
      for (const report of reports) {
        await report();
      }
      const expired = await listSubscription(actor, accountId);
      expect(expired?.subscriptionResetCredits).toBeUndefined();
      expect(expired?.subscriptionResetCreditsNextExpiresAt).toBeNull();
      expect(expired?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);

      // A credits-only summary can renew the count without changing the quota time.
      await publishUsage(token, {
        accountId,
        endpoint: "codex_usage",
        observedAtMs: deadline,
        httpStatus: 200,
        responseBody: JSON.stringify({
          rate_limit_reset_credits: { available_count: 1 },
        }),
      });
      await publishDetails(token, accountId, start + 1, expiry);
      await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
        subscriptionResetCredits: 1,
        subscriptionResetCreditsNextExpiresAt: nextExpiry,
        subscriptionUsageCachedAt: new Date(start).toISOString(),
      });
    },
  );

  it.each(["account", "provider"])(
    "invalidates usage but keeps the shared request interval after an ambiguous %s reset",
    async (route) => {
      const start = Date.UTC(2030, 6, 9);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();
      const { providerId: accountId } = await createCodexAccount(
        actor,
        randomUUID(),
      );
      const run = await launchCodexRun(actor, tokens, "Publish before reset");
      const grant = { ok: true, fetchSubscriptionUsage: true };
      await expect(heartbeat(run)).resolves.toStrictEqual(grant);
      const { execution } = run;
      const expiry = new Date(now() + 3_600_000).toISOString();
      await publishUsage(execution.firewallToken, {
        accountId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({ baseMs: now() }),
      });
      await publishDetails(execution.firewallToken, accountId, now(), expiry);
      await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
        subscriptionResetCredits: 2,
        subscriptionResetCreditsNextExpiresAt: expiry,
      });
      mockNow(start + 60_000);
      server.use(
        http.post(DIRECT_CONSUME_URL, () => {
          return new HttpResponse(null, { status: 503 });
        }),
      );
      const request = {
        headers: userHeaders,
        body: { idempotencyKey: randomUUID() },
      };
      const response =
        route === "account"
          ? await app()(
              personalModelProviderAccountsByIdContract,
            ).resetSubscriptionUsage({ ...request, params: { id: accountId } })
          : await app()(
              personalModelProvidersByTypeContract,
            ).resetSubscriptionUsage({
              ...request,
              params: { type: "codex-oauth-token" },
            });
      expect(response.status).toBe(500);
      const invalidated = await listSubscription(actor, accountId);
      expect(invalidated).toMatchObject({
        subscriptionResetCreditsNextExpiresAt: null,
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
        subscriptionNextResetAt: null,
      });
      expect(invalidated?.subscriptionResetCredits).toBeUndefined();

      const other = await launchCodexRun(actor, tokens, "Run after reset");
      mockNow(start + FIVE_MINUTES_MS - 1);
      await expect(heartbeat(other)).resolves.toStrictEqual({ ok: true });
      mockNow(start + FIVE_MINUTES_MS);
      await expect(heartbeat(other)).resolves.toStrictEqual(grant);
    },
  );

  it("honors Retry-After for automatic reads after a successful Codex reset", async () => {
    const start = Date.UTC(2030, 6, 10);
    mockNow(start);
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const { providerId: accountId } = await createCodexAccount(
      actor,
      randomUUID(),
    );
    const run = await launchCodexRun(actor, tokens, "Limited credit details");
    const token = run.execution.firewallToken;
    await publishUsage(token, {
      accountId,
      endpoint: "codex_usage",
      observedAtMs: start,
      httpStatus: 200,
      responseBody: makeChatgptUsageJson({ baseMs: start, fiveHourUsed: 100 }),
    });
    await publishUsage(
      token,
      {
        accountId,
        endpoint: "codex_reset_credits",
        observedAtMs: start,
        httpStatus: 429,
      },
      "1800",
    );
    mockNow(start + 60_000);
    server.use(
      http.post(DIRECT_CONSUME_URL, () => {
        return HttpResponse.json({ code: "reset" });
      }),
    );
    mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
    await accept(
      app()(personalModelProviderAccountsByIdContract).resetSubscriptionUsage({
        headers: userHeaders,
        params: { id: accountId },
        body: { idempotencyKey: randomUUID() },
      }),
      [200],
    );
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionUsage: null,
      subscriptionUsageCachedAt: null,
    });
    mockNow(start + 30 * 60_000 - 1);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    mockNow(start + 30 * 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  async function setupCodexRotation(expiresInSeconds: number) {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    const start = Date.UTC(2030, 6, 5);
    mockNow(start);
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const refreshToken = `rt_${randomUUID()}`;
    const expSeconds = Math.floor(start / 1000) + expiresInSeconds;
    const { providerId: accountId } = await runsApi.createPersonalModelProvider(
      actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: randomUUID(),
            accessTokenExpiresAt: expSeconds,
            refreshToken,
          }),
        },
      },
    );
    const run = await launchCodexRun(actor, tokens, "Rotate the Codex token");
    let calls = 0;
    server.use(
      codexRefreshHandler([refreshToken], () => {
        calls += 1;
        return calls === 1
          ? new HttpResponse(null, { status: 503 })
          : HttpResponse.json({
              access_token: makeCodexJwt({ exp: expSeconds, jti: "rotated" }),
              refresh_token: "rt_rotated",
              expires_in: 7 * 24 * 3600,
            });
      }),
    );
    const refresh = async () => {
      await accept(
        app()(cronRefreshCodexTokensContract).refresh({
          headers: { authorization: "Bearer codex-cron-secret" },
        }),
        [200],
      );
      return calls;
    };
    return { start, accountId, run, refresh };
  }

  it("falls back to binding planType when a binding requires reconnect", async () => {
    mockEnv("CRON_SECRET", "codex-cron-secret");
    mockOptionalEnv("CODEX_OAUTH_CLIENT_ID", "codex-client-id");
    const start = Date.UTC(2030, 6, 8);
    mockNow(start);
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const refreshToken = `rt_${randomUUID()}`;
    const expSeconds = Math.floor(start / 1000) + 60;
    const { providerId: accountId } = await runsApi.createPersonalModelProvider(
      actor,
      {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: randomUUID(),
            accessTokenExpiresAt: expSeconds,
            refreshToken,
          }),
        },
      },
    );
    const run = await launchCodexRun(actor, tokens, "Reconnect fallback");
    mockNow(start + 1000);
    await expect(
      publishUsage(run.execution.firewallToken, {
        accountId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({
          baseMs: now(),
          planType: "pro",
          workspaceName: "Shared Workspace",
        }),
      }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      planType: "pro",
      workspaceName: "Shared Workspace",
    });

    server.use(
      codexRefreshHandler([refreshToken], () => {
        return HttpResponse.json(
          { error: "invalid_grant", error_description: "revoked" },
          { status: 400 },
        );
      }),
    );
    await accept(
      app()(cronRefreshCodexTokensContract).refresh({
        headers: { authorization: "Bearer codex-cron-secret" },
      }),
      [200],
    );
    const reconnecting = await listSubscription(actor, accountId);
    expect(reconnecting).toMatchObject({
      needsReconnect: true,
      planType: "plus",
      workspaceName: "Acme",
      subscriptionUsageCachedAt: null,
    });
    expect(reconnecting?.subscriptionUsage).toBeUndefined();
    await expect(listPersonalProvider(actor, accountId)).resolves.toMatchObject(
      {
        needsReconnect: true,
        planType: "plus",
        workspaceName: "Acme",
      },
    );
  });

  it("ignores a delayed Codex 401 after a newer profile-only usage response", async () => {
    const { start, accountId, run, refresh } = await setupCodexRotation(WEEK);
    const token = run.execution.firewallToken;
    mockNow(start + 2000);
    await expect(
      publishUsage(token, {
        accountId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: JSON.stringify({ plan_type: "pro" }),
      }),
    ).resolves.toStrictEqual({ status: "published" });
    const delayed = await publishUsage(token, {
      accountId,
      endpoint: "codex_usage",
      observedAtMs: start + 1000,
      httpStatus: 401,
    });
    mockNow(start + FIVE_MINUTES_MS);
    await expect(refresh()).resolves.toBe(0);
    await expect(heartbeat(run)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
    expect(delayed.status).toBe("ignored");
  });

  it("hands a host-observed 401 to scheduled token rotation and clears the cooldown only after recovery", async () => {
    const { start, accountId, run, refresh } = await setupCodexRotation(WEEK);
    await expect(refresh()).resolves.toBe(0);
    await expect(
      publishUsage(run.execution.firewallToken, {
        accountId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 401,
      }),
    ).resolves.toStrictEqual({ status: "auth_rejected" });
    mockNow(start + FIVE_MINUTES_MS);
    await expect(refresh()).resolves.toBe(1);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    mockNow(start + 2 * FIVE_MINUTES_MS);
    await expect(refresh()).resolves.toBe(2);
    await expect(heartbeat(run)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  it.each([
    { statuses: [429] },
    { statuses: [401, 429] },
    { statuses: [429, 401] },
  ])(
    "keeps Retry-After across scheduled Codex rotation after $statuses",
    async ({ statuses }) => {
      // This token enters the 24-hour rotation horizon at the first cron tick.
      const { start, accountId, run, refresh } = await setupCodexRotation(
        24 * 3600 + 300,
      );
      const grant = { ok: true, fetchSubscriptionUsage: true };
      await expect(heartbeat(run)).resolves.toStrictEqual(grant);
      for (const status of statuses) {
        const report = await publishUsage(
          run.execution.firewallToken,
          {
            accountId,
            endpoint: status === 429 ? "codex_reset_credits" : "codex_usage",
            observedAtMs: now(),
            httpStatus: status,
          },
          status === 429 ? "1800" : undefined,
        );
        expect(report.status).toBe(
          status === 429 ? "published" : "auth_rejected",
        );
      }
      mockNow(start + FIVE_MINUTES_MS);
      await expect(refresh()).resolves.toBe(1);
      await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
      mockNow(start + 2 * FIVE_MINUTES_MS);
      await expect(refresh()).resolves.toBe(2);
      await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
      mockNow(start + 30 * 60_000 - 1);
      await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
      mockNow(start + 30 * 60_000);
      await expect(heartbeat(run)).resolves.toStrictEqual(grant);
    },
  );

  it("honors a Retry-After that arrives just after Codex token rotation", async () => {
    const { start, accountId, run, refresh } = await setupCodexRotation(
      24 * 3600 + 300,
    );
    mockNow(start + FIVE_MINUTES_MS);
    await expect(refresh()).resolves.toBe(1);
    mockNow(start + 2 * FIVE_MINUTES_MS);
    const observedAtMs = now() - 1000;
    await expect(refresh()).resolves.toBe(2);
    await publishUsage(
      run.execution.firewallToken,
      {
        accountId,
        endpoint: "codex_reset_credits",
        observedAtMs,
        httpStatus: 429,
      },
      "1800",
    );

    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    mockNow(observedAtMs + 30 * 60_000 - 1);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    mockNow(observedAtMs + 30 * 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual({
      ok: true,
      fetchSubscriptionUsage: true,
    });
  });

  it("honors a host-observed Retry-After across heartbeats and snapshot reads", async () => {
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
    const account = await createCodexAccount(actor, randomUUID());
    const run = await launchCodexRun(actor, tokens, "Throttled account");
    const other = await launchCodexRun(actor, tokens, "Overlapping CLI read");
    const grant = { ok: true, fetchSubscriptionUsage: true };
    await expect(heartbeat(run)).resolves.toStrictEqual(grant);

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
    await listSubscription(actor, account.providerId, true);
    expect(calls).toBe(0);
    mockNow(throttledAt + 30 * 60_000 - 1);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    await listSubscription(actor, account.providerId);
    expect(calls).toBe(0);
    mockNow(throttledAt + 30 * 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual(grant);
  });

  it("honors a delayed Codex details rate limit after a zero reset count", async () => {
    const start = Date.UTC(2030, 6, 8);
    mockNow(start);
    const { actor, tokens } = await setupSubscriptionRunEnvironment();
    const { providerId: accountId } = await createCodexAccount(
      actor,
      randomUUID(),
    );
    const run = await launchCodexRun(actor, tokens, "Throttled details");
    const token = run.execution.firewallToken;
    const grant = { ok: true, fetchSubscriptionUsage: true };
    await expect(heartbeat(run)).resolves.toStrictEqual(grant);

    // The summary finished later, but its webhook arrived first.
    const limitedAt = start + 1000;
    mockNow(limitedAt + 5);
    await publishUsage(token, {
      accountId,
      endpoint: "codex_usage",
      observedAtMs: now(),
      httpStatus: 200,
      responseBody: makeChatgptUsageJson({ baseMs: now(), availableCount: 0 }),
    });
    await publishUsage(
      token,
      {
        accountId,
        endpoint: "codex_reset_credits",
        observedAtMs: limitedAt,
        httpStatus: 429,
      },
      "1800",
    );
    await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
      subscriptionResetCredits: 0,
      subscriptionUsage: { fiveHour: { usedPercent: 45 } },
    });
    mockNow(limitedAt + 30 * 60_000 - 1);
    await expect(heartbeat(run)).resolves.toStrictEqual({ ok: true });
    mockNow(limitedAt + 30 * 60_000);
    await expect(heartbeat(run)).resolves.toStrictEqual(grant);
  });

  it("shares a Guest cooldown across concurrent runs even if a request fails", async () => {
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
    const account = await createCodexAccount(actor, randomUUID());
    const first = await launchCodexRun(actor, tokens, "Shared account first");
    const second = await launchCodexRun(actor, tokens, "Shared account second");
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
    expect(calls).toBe(0);
    mockNow(start + FIVE_MINUTES_MS);
    await listSubscription(actor, account.providerId);
    expect(calls).toBe(0);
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

      const accountA = await createCodexAccount(actor, randomUUID());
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
      const accountB = await addCodexAccountViaDeviceAuth(actor, randomUUID());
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

      await expect(
        publishDetails(
          execution.firewallToken,
          accountB.id,
          now(),
          new Date(start + 60_000).toISOString(),
        ),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(onB.execution.firewallToken, {
          accountId: accountB.id,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: JSON.stringify({
            credits: { unlimited: true },
            rate_limit_reset_credits: { available_count: 2 },
            rate_limit: {
              primary_window: {
                used_percent: 25,
                limit_window_seconds: FIVE_HOURS,
              },
            },
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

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
            weeklyUsed: 100,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      await expect(subscriptionReminder(execution)).resolves.toContain(
        "Wrap up now",
      );
      await expect(subscriptionReminder(onB.execution)).resolves.toBeNull();
      await expect(
        listSubscription(actor, accountA.providerId, true),
      ).resolves.toMatchObject({
        isActive: false,
        subscriptionCredits: { balance: 18.5, unlimited: false },
      });
      await expect(
        listSubscription(actor, accountB.id, true),
      ).resolves.toMatchObject({
        isActive: true,
        subscriptionCredits: { balance: null, unlimited: true },
        subscriptionUsage: { fiveHour: { remainingPercent: 75 } },
        subscriptionResetCredits: 2,
        subscriptionResetCreditsNextExpiresAt: null,
      });

      // After completion, even a newer observation for A is ignored.
      await webhooks.requestAgentComplete(
        { runId, exitCode: 0 },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      tokens.delete(runId);

      mockNow(start + 2000);
      await expect(subscriptionReminder(execution)).resolves.toBeNull();
      await expect(
        publishUsage(execution.firewallToken, {
          ...validBody,
          observedAtMs: now(),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
    },
  );

  it(
    "keeps observed usage across runs and cooldowns until each window resets",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 2, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();

      let directCalls = 0;
      server.use(
        ...[DIRECT_USAGE_URL, DIRECT_DETAILS_URL].map((url) => {
          return http.get(url, () => {
            directCalls += 1;
            return new HttpResponse(null, { status: 503 });
          });
        }),
      );
      const account = await createCodexAccount(actor, randomUUID());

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
      expect(item?.subscriptionUsageBeforeReset).toBeUndefined();
      expect(directCalls).toBe(0);
      expect(item?.planType).toBe("pro");
      expect(item?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
      expect(item?.subscriptionResetCredits).toBe(2);

      mockNow(start + FIVE_MINUTES_MS + 1000);
      await expect(
        listSubscription(actor, account.providerId, true),
      ).resolves.toMatchObject({
        subscriptionUsage: {
          fiveHour: { usedPercent: 45 },
          weekly: { usedPercent: 20 },
        },
        subscriptionUsageCachedAt: new Date(start).toISOString(),
      });
      expect(directCalls).toBe(0);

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
      const duringCooldown = await listSubscription(actor, account.providerId);
      await expect(heartbeat(run2)).resolves.toStrictEqual({ ok: true });
      expect(directCalls).toBe(0);
      expect(duringCooldown?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);

      mockNow(start + 70 * 60_000);
      await expect(heartbeat(run2)).resolves.toStrictEqual({
        ok: true,
        fetchSubscriptionUsage: true,
      });
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionUsage: { fiveHour: null, weekly: { usedPercent: 20 } },
        subscriptionUsageBeforeReset: {
          observedAt: new Date(start).toISOString(),
          fiveHour: { resetAt: new Date(start + 3_600_000).toISOString() },
          weekly: { usedPercent: 20 },
        },
        subscriptionUsageCachedAt: new Date(start).toISOString(),
      });
      mockNow(start + 3 * 24 * 3_600_000);
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionUsage: null,
        subscriptionUsageBeforeReset: {
          observedAt: new Date(start).toISOString(),
          weekly: { resetAt: new Date(now()).toISOString() },
        },
        subscriptionUsageCachedAt: null,
        subscriptionNextResetAt: null,
      });
      expect(directCalls).toBe(0);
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
      const account = await createCodexAccount(actor, randomUUID());
      const { execution } = await launchCodexRun(
        actor,
        tokens,
        "Validation run",
      );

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

      // Details may arrive first and must not advance the quota watermark.
      await expect(
        publishDetails(
          execution.firewallToken,
          account.providerId,
          t,
          initialExpiryIso,
        ),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionUsageCachedAt: null,
        subscriptionResetCreditsNextExpiresAt: null,
      });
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

      await expect(
        publishDetails(
          execution.firewallToken,
          account.providerId,
          t - 1,
          new Date(t + 2000).toISOString(),
        ),
      ).resolves.toStrictEqual({ status: "ignored" });
      for (const responseBody of ["{}", '{"credits":{}}']) {
        await expect(
          publishUsage(execution.firewallToken, {
            accountId: account.providerId,
            endpoint: "codex_reset_credits",
            observedAtMs: t + 1,
            httpStatus: 200,
            responseBody,
          }),
        ).resolves.toStrictEqual({ status: "ignored" });
      }
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionResetCredits: 2,
        subscriptionResetCreditsNextExpiresAt: initialExpiryIso,
        subscriptionUsageCachedAt: new Date(t).toISOString(),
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
      server.use(
        http.post(DIRECT_CONSUME_URL, () => {
          return HttpResponse.json({ code: "reset" });
        }),
      );

      const workspaceId = randomUUID();
      const account = await createCodexAccount(actor, workspaceId);
      const { execution } = await launchCodexRun(
        actor,
        tokens,
        "Race guards run",
      );
      // The summary can also arrive first.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: start,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: start,
            balance: 25,
            availableCount: 3,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionResetCredits: 3,
        subscriptionResetCreditsNextExpiresAt: null,
      });
      await expect(
        publishDetails(
          execution.firewallToken,
          account.providerId,
          start,
          futureExpiry,
        ),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 25 },
        subscriptionResetCredits: 3,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
        subscriptionUsageCachedAt: new Date(start).toISOString(),
      });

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

      // 3. A reset invalidates both parts of the previous observation.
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
      await expect(
        publishDetails(
          execution.firewallToken,
          account.providerId,
          beforeResetMs,
          futureExpiry,
        ),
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
                accountId: workspaceId,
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

  it(
    "ignores delayed 429, post-reconnect reports, and heartbeat claims after a reused Codex binding changes members",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 8);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();
      const workspaceId = randomUUID();
      const firstEmail = "first@example.com";
      const nextEmail = "next@example.com";

      const initial = await createCodexAccount(actor, workspaceId, firstEmail);
      const firstRun = await launchCodexRun(
        actor,
        tokens,
        "Run under member A",
      );
      const observedAtMs = now();

      // Originating identity must not leak the account email to Runner callers
      // or inside signed Run tokens.
      const decodeJwtPayload = (token: string) => {
        const [, payload = ""] = token.split(".");
        return Buffer.from(payload, "base64url").toString("utf8");
      };
      expect(JSON.stringify(firstRun.execution)).not.toContain(firstEmail);
      expect(decodeJwtPayload(firstRun.execution.sandboxToken)).not.toContain(
        firstEmail,
      );
      expect(decodeJwtPayload(firstRun.execution.firewallToken)).not.toContain(
        firstEmail,
      );

      mockNow(start + 1000);
      const rebound = await createCodexAccount(actor, workspaceId, nextEmail);
      expect(rebound.providerId).toBe(initial.providerId);

      // Delayed 429 observed before reconnect cannot suppress member B's refresh.
      await expect(
        publishUsage(
          firstRun.execution.firewallToken,
          {
            accountId: initial.providerId,
            endpoint: "codex_usage",
            observedAtMs,
            httpStatus: 429,
          },
          "1800",
        ),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Even after reconnect (observedAtMs > updatedAt), a still-running Run
      // from member A cannot claim B's refresh grant or publish A's usage/401.
      mockNow(start + 2000);
      await expect(heartbeat(firstRun)).resolves.toStrictEqual({ ok: true });
      await expect(
        publishUsage(firstRun.execution.firewallToken, {
          accountId: initial.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: now(),
            fiveHourUsed: 80,
            balance: 42,
            planType: "pro",
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishDetails(
          firstRun.execution.firewallToken,
          initial.providerId,
          now(),
          new Date(start + 3_600_000).toISOString(),
        ),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(firstRun.execution.firewallToken, {
          accountId: initial.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      await expect(
        listSubscription(actor, initial.providerId),
      ).resolves.toMatchObject({
        accountEmail: nextEmail,
        subscriptionUsage: null,
        subscriptionUsageCachedAt: null,
        subscriptionNextResetAt: null,
        subscriptionCredits: null,
      });

      const nextRun = await launchCodexRun(actor, tokens, "Run under member B");
      await expect(heartbeat(nextRun)).resolves.toStrictEqual({
        ok: true,
        fetchSubscriptionUsage: true,
      });
      await expect(
        publishUsage(nextRun.execution.firewallToken, {
          accountId: initial.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: now(),
            fiveHourUsed: 30,
            balance: 12,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(
        listSubscription(actor, initial.providerId),
      ).resolves.toMatchObject({
        accountEmail: nextEmail,
        subscriptionUsage: { fiveHour: { usedPercent: 30 } },
        subscriptionCredits: { balance: 12 },
      });
    },
  );

  it(
    "isolates delayed 429 across blank-email transitions while preserving same-member reconnect backoff",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 9);
      mockNow(start);
      const { actor, tokens } = await setupSubscriptionRunEnvironment();
      const workspaceId = randomUUID();
      const grant = { ok: true, fetchSubscriptionUsage: true };

      const initial = await createCodexAccount(
        actor,
        workspaceId,
        "first@example.com",
      );
      const runWithEmail = await launchCodexRun(
        actor,
        tokens,
        "Member with email",
      );

      // Reconnect to a blank-email import on the same workspace (same binding ID).
      mockNow(start + 1000);
      const blank = await createCodexAccount(actor, workspaceId, " ");
      expect(blank.providerId).toBe(initial.providerId);
      await expect(
        publishUsage(
          runWithEmail.execution.firewallToken,
          {
            accountId: initial.providerId,
            endpoint: "codex_usage",
            observedAtMs: start,
            httpStatus: 429,
          },
          "1800",
        ),
      ).resolves.toStrictEqual({ status: "ignored" });

      const runWithoutEmail = await launchCodexRun(
        actor,
        tokens,
        "Member without email",
      );
      await expect(heartbeat(runWithoutEmail)).resolves.toStrictEqual(grant);

      // Reconnect from blank email back to a named member on the same binding ID.
      mockNow(start + 2000);
      const named = await createCodexAccount(
        actor,
        workspaceId,
        "next@example.com",
      );
      expect(named.providerId).toBe(initial.providerId);
      await expect(
        publishUsage(
          runWithoutEmail.execution.firewallToken,
          {
            accountId: initial.providerId,
            endpoint: "codex_usage",
            observedAtMs: start + 1000,
            httpStatus: 429,
          },
          "1800",
        ),
      ).resolves.toStrictEqual({ status: "ignored" });

      const runNamed = await launchCodexRun(
        actor,
        tokens,
        "Named member after blank",
      );
      await expect(heartbeat(runNamed)).resolves.toStrictEqual(grant);

      // Same-member reconnect (case/whitespace variation) still honors delayed 429.
      mockNow(start + 3000);
      const sameMember = await createCodexAccount(
        actor,
        workspaceId,
        "  NEXT@example.com  ",
      );
      expect(sameMember.providerId).toBe(initial.providerId);
      await expect(
        publishUsage(
          runNamed.execution.firewallToken,
          {
            accountId: initial.providerId,
            endpoint: "codex_usage",
            observedAtMs: start + 2000,
            httpStatus: 429,
          },
          "1800",
        ),
      ).resolves.toStrictEqual({ status: "published" });

      mockNow(start + 2000 + FIVE_MINUTES_MS);
      await expect(heartbeat(runNamed)).resolves.toStrictEqual({ ok: true });
      mockNow(start + 2000 + 30 * 60_000);
      await expect(heartbeat(runNamed)).resolves.toStrictEqual(grant);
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

async function connectAntigravityProvider(
  actor: ApiTestUser,
  options: {
    readonly googleId: string;
    readonly email: string;
    readonly mode?: "add" | "reconnect";
    readonly modelProviderId?: string;
    readonly failInitialCloudCode?: boolean;
  },
) {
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
  return completed.body.provider;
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
  return (await connectAntigravityProvider(actor, options)).id;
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
      googleId: randomUUID(),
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
      const resetAt = new Date(start + 3 * 3_600_000).toISOString();
      server.use(
        ...[
          ANTIGRAVITY_LOAD_CODE_ASSIST_URL,
          ANTIGRAVITY_QUOTA_SUMMARY_URL,
        ].map((url) => {
          return http.post(url, () => {
            directCalls += 1;
            return new HttpResponse(null, { status: 503 });
          });
        }),
      );

      const accountId = await connectAntigravityAccount(actor, {
        googleId: randomUUID(),
        email: "order@gmail.com",
      });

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

      // A successful plan update keeps both the 403 cooldown and cached quota.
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

      // The collection cooldown does not hide the last measured quota.
      t += FIVE_MINUTES_MS + 10_000;
      mockNow(t);
      const staleDuringCooldown = await listSubscription(actor, accountId);
      await expect(heartbeat(run2)).resolves.toStrictEqual({ ok: true });
      expect(directCalls).toBe(0);
      expect(staleDuringCooldown).toMatchObject({
        planType: "ultra",
        subscriptionUsage: { fiveHour: { usedPercent: 20 } },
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
      mockNow(authRetryAt);
      await expect(heartbeat(run1)).resolves.toStrictEqual({
        ok: true,
        fetchSubscriptionUsage: true,
      });
      await expect(
        listSubscription(actor, accountId, true),
      ).resolves.toMatchObject({
        planType: "ultra",
        subscriptionUsage: { fiveHour: { usedPercent: 20 } },
      });
      expect(directCalls).toBe(0);
    },
  );

  it(
    "enforces cross-provider endpoint isolation, A->B switch isolation, and post-completion rejection for Antigravity",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 7, 2, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupAntigravityRunEnvironment();

      const codexAccount = await createCodexAccount(actor, randomUUID());
      const agyAccountA = await connectAntigravityAccount(actor, {
        googleId: randomUUID(),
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
        googleId: randomUUID(),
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

  it("shares Antigravity planType downgrades across organizations while isolating 403 auth clocks", async () => {
    const start = Date.UTC(2030, 7, 3, 10, 0, 0);
    mockNow(start);
    const googleId = randomUUID();
    const email = `shared-${googleId.slice(0, 8)}@gmail.com`;

    const firstEnv = await setupAntigravityRunEnvironment();
    const secondEnv = await setupAntigravityRunEnvironment();
    const firstAccountId = await connectAntigravityAccount(firstEnv.actor, {
      googleId,
      email,
      failInitialCloudCode: true,
    });
    const secondAccountId = await connectAntigravityAccount(secondEnv.actor, {
      googleId,
      email,
      failInitialCloudCode: true,
    });

    const firstRun = await launchAntigravityRun(
      firstEnv.actor,
      firstEnv.tokens,
      "AGY shared downgrade A",
    );
    const secondRun = await launchAntigravityRun(
      secondEnv.actor,
      secondEnv.tokens,
      "AGY shared downgrade B",
    );

    // Member A first observes ultra -> Member B reads ultra.
    mockNow(start + 1000);
    await expect(
      publishUsage(firstRun.execution.firewallToken, {
        accountId: firstAccountId,
        endpoint: "antigravity_load_code_assist",
        observedAtMs: start + 1000,
        httpStatus: 200,
        responseBody: makeAntigravityLoadCodeAssistJson({
          id: "g1-ultra-tier",
          name: "Google AI Ultra",
        }),
      }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(
      listSubscription(secondEnv.actor, secondAccountId),
    ).resolves.toMatchObject({ planType: "ultra" });

    // Member A observes a downgrade to free -> Member B reads free across endpoints.
    mockNow(start + 2000);
    await expect(
      publishUsage(firstRun.execution.firewallToken, {
        accountId: firstAccountId,
        endpoint: "antigravity_load_code_assist",
        observedAtMs: start + 2000,
        httpStatus: 200,
        responseBody: makeAntigravityLoadCodeAssistJson({
          id: "standard-free-tier",
          name: "Google AI Free",
        }),
      }),
    ).resolves.toStrictEqual({ status: "published" });

    await expect(
      listSubscription(secondEnv.actor, secondAccountId),
    ).resolves.toMatchObject({ planType: "free" });
    await expect(
      listPersonalProvider(secondEnv.actor, secondAccountId),
    ).resolves.toMatchObject({ planType: "free" });

    // A third member connecting without initial Cloud Code metadata receives shared free on upsert.
    const thirdEnv = await setupAntigravityRunEnvironment();
    const thirdProvider = await connectAntigravityProvider(thirdEnv.actor, {
      googleId,
      email,
      failInitialCloudCode: true,
    });
    expect(thirdProvider).toMatchObject({ planType: "free" });
    await expect(
      listPersonalProvider(thirdEnv.actor, thirdProvider.id),
    ).resolves.toMatchObject({ planType: "free" });

    // An older profile report from Member B advances B's auth clock without reverting shared free.
    await expect(
      publishUsage(secondRun.execution.firewallToken, {
        accountId: secondAccountId,
        endpoint: "antigravity_load_code_assist",
        observedAtMs: start + 1500,
        httpStatus: 200,
        responseBody: makeAntigravityLoadCodeAssistJson({
          id: "g1-ultra-tier",
          name: "Google AI Ultra",
        }),
      }),
    ).resolves.toStrictEqual({ status: "published" });
    await expect(
      listSubscription(secondEnv.actor, secondAccountId),
    ).resolves.toMatchObject({ planType: "free" });
    // With no 403 cooldown active, B's own profileObservedAtMs suppresses an older 403...
    await expect(
      publishUsage(secondRun.execution.firewallToken, {
        accountId: secondAccountId,
        endpoint: "antigravity_load_code_assist",
        observedAtMs: start + 1200,
        httpStatus: 403,
      }),
    ).resolves.toStrictEqual({ status: "ignored" });
    // ...while Member A's fresher loadCodeAssist success (start + 2000) must not suppress B's 403.
    await expect(
      publishUsage(secondRun.execution.firewallToken, {
        accountId: secondAccountId,
        endpoint: "antigravity_load_code_assist",
        observedAtMs: start + 1800,
        httpStatus: 403,
      }),
    ).resolves.toStrictEqual({ status: "auth_rejected" });

    // Ineligible payloads do not clear the shared planType.
    mockNow(start + 3000);
    await expect(
      publishUsage(firstRun.execution.firewallToken, {
        accountId: firstAccountId,
        endpoint: "antigravity_load_code_assist",
        observedAtMs: start + 3000,
        httpStatus: 200,
        responseBody: JSON.stringify({}),
      }),
    ).resolves.toStrictEqual({ status: "ignored" });
    await expect(
      listSubscription(firstEnv.actor, firstAccountId),
    ).resolves.toMatchObject({ planType: "free" });
  });
});
