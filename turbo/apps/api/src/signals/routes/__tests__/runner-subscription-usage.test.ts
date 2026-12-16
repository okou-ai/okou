import { randomUUID } from "node:crypto";
import { antigravityDeviceAuthContract } from "@okouai/api-contracts/contracts/antigravity-device-auth";
import { claudeCodeDeviceAuthContract } from "@okouai/api-contracts/contracts/claude-code-device-auth";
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
import { flushWaitUntilForTest } from "../../context/wait-until";
import { settleIncludingAbort } from "../../utils";
import { featureSwitchesRoutes } from "../feature-switches";
import {
  antigravityDeviceAuthRoutes,
  claudeCodeDeviceAuthRoutes,
} from "../model-provider-device-auth";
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
const CLAUDE_TOKEN_URL = "https://platform.claude.com/v1/oauth/token";
const CLAUDE_PROFILE_URL = "https://api.anthropic.com/api/oauth/profile";
const CLAUDE_USAGE_URL = "https://api.anthropic.com/api/oauth/usage";

const routes = Object.freeze([
  ...antigravityDeviceAuthRoutes,
  ...claudeCodeDeviceAuthRoutes,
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

async function publishUsage(
  token: string,
  body: WebhookSubscriptionUsageRequest,
) {
  const res = await accept(
    app()(webhookSubscriptionUsageContract).publish({
      headers: { authorization: `Bearer ${token}` },
      body,
    }),
    [200],
  );
  return res.body;
}

async function listSubscription(actor: ApiTestUser, accountId: string) {
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  const listed = await accept(
    app()(thirdPartySubscriptionsMainContract).list({ headers: userHeaders }),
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

function completeEphemeralTask(
  body: {
    readonly taskId: string;
    readonly egress?: {
      readonly rules: readonly Record<string, unknown>[];
    };
  },
  options: { readonly usedPercent: number; readonly availableCount: number },
) {
  expect(body.egress).toBeDefined();
  expect(body.egress).not.toHaveProperty("observationToken");
  for (const rule of body.egress?.rules ?? []) {
    expect(rule).toMatchObject({ captureResponseBody: true });
  }

  return HttpResponse.json({
    taskId: body.taskId,
    status: "completed",
    exitCode: 0,
    stdout: "",
    stderr: "",
    stdoutTruncated: false,
    stderrTruncated: false,
    files: [],
    egress: {
      requests: [
        {
          host: "chatgpt.com",
          method: "GET",
          path: "/backend-api/wham/usage",
          status: 200,
          responseBody: JSON.stringify({
            plan_type: "pro",
            rate_limit: {
              primary_window: {
                used_percent: options.usedPercent,
                limit_window_seconds: FIVE_HOURS,
                reset_at: Math.floor((now() + 3_600_000) / 1000),
              },
            },
            credits: { balance: "10", unlimited: false },
            rate_limit_reset_credits: {
              available_count: options.availableCount,
            },
          }),
        },
        {
          host: "chatgpt.com",
          method: "GET",
          path: "/backend-api/wham/rate-limit-reset-credits",
          status: 200,
          responseBody: JSON.stringify({ credits: [] }),
        },
      ],
      requestsTruncated: false,
      deniedCount: 0,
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
    await settleIncludingAbort(flushWaitUntilForTest);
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
): Promise<string> {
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
  return completed.body.provider.id;
}

async function setupCodexRunEnvironment(options: {
  readonly enableSubscriptionUsage: boolean;
}) {
  const actor = bdd.user({ orgRole: "org:admin" });
  chatCallbacks.acceptChatObjectStorage();
  runsApi.acceptStorageDownloads();
  runsApi.acceptTelemetryIngest();
  chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  const runnerId = randomUUID();
  const runnerHostname = `sandbox-usage-${runnerId.slice(0, 8)}.runner.vm0.ai`;
  let heartbeatSequence = 1;
  const runnerGroup = await runsApi.configureRunnerGroup({
    runnerIdentity: { runnerId, heartbeatGeneration: 1 },
    hostname: runnerHostname,
    heartbeat: { snapshotSequence: heartbeatSequence },
  });
  await runsApi.grantProEntitlement(actor, { stripeTransport: "http" });
  await setFeatureSwitches(actor, {
    [FeatureSwitchKey.SandboxSubscriptionUsage]:
      options.enableSubscriptionUsage,
  });
  const tokens = new Map<string, string>();
  registerRunCleanup(actor, tokens);
  return {
    actor,
    tokens,
    ephemeralUrl: `https://${runnerHostname}/runners/${runnerId}/control/ephemeral-tasks`,
    refreshRunnerHeartbeat: async () => {
      heartbeatSequence += 1;
      await runsApi.registerDirectRunner(runnerGroup, {
        runnerIdentity: { runnerId, heartbeatGeneration: 1 },
        hostname: runnerHostname,
        heartbeat: { snapshotSequence: heartbeatSequence },
      });
    },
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

describe("Unified MITM subscription usage webhook", () => {
  afterEach(() => {
    clearMockNow();
  });

  it(
    "enforces host firewall-token auth, feature switch, active Run status, and A->B switch isolation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 1, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupCodexRunEnvironment({
        enableSubscriptionUsage: false,
      });

      const accountA = await createCodexAccount(actor, "ws-account-a");
      const { runId, execution } = await launchCodexRun(
        actor,
        tokens,
        "Run on Codex Account A",
      );
      expect(execution.featureFlags).toBeUndefined();
      const validBody: WebhookSubscriptionUsageRequest = {
        accountId: accountA.providerId,
        endpoint: "codex_usage",
        observedAtMs: now(),
        httpStatus: 200,
        responseBody: makeChatgptUsageJson({ baseMs: now() }),
      };

      // Non-firewall/non-ephemeral tokens (including sandbox & official runner tokens) are rejected with 401.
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

      // Feature switch disabled ignores observations.
      await expect(
        publishUsage(execution.firewallToken, validBody),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Enable flag and switch active default to Account B.
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });
      const accountBId = await addCodexAccountViaDeviceAuth(
        actor,
        "ws-account-b",
      );
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      await accept(
        app()(personalModelProviderAccountsByIdContract).activate({
          headers: userHeaders,
          params: { id: accountBId },
          body: {},
        }),
        [200],
      );

      // Run bound to A cannot publish to B even though B is now default.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: accountBId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: now(),
            fiveHourUsed: 99,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Non-usage endpoints and missing required accountId are rejected by the
      // strict webhook schema with 400.
      const malformedSchemaBodies: readonly Record<string, unknown>[] = [
        {
          accountId: accountA.providerId,
          endpoint: "reset_credit_details",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: JSON.stringify({ credits: [] }),
        },
        {
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
        },
      ];
      for (const badBody of malformedSchemaBodies) {
        await accept(
          app()(webhookSubscriptionUsageContract).publish({
            headers: { authorization: `Bearer ${execution.firewallToken}` },
            body: badBody as WebhookSubscriptionUsageRequest,
          }),
          [400],
        );
      }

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

      // After Run completion, post-end observations are ignored.
      await webhooks.requestAgentComplete(
        { runId, exitCode: 0 },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      tokens.delete(runId);
      await flushWaitUntilForTest();

      await expect(
        publishUsage(execution.firewallToken, validBody),
      ).resolves.toStrictEqual({ status: "ignored" });
    },
  );

  it(
    "emits _sandboxSubscriptionUsage only when cache is due, populates fresh cache with zero EphemeralTasks, falls back to EphemeralTask after TTL, and rolls back cleanly when disabled",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 2, 10, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl, refreshRunnerHeartbeat } =
        await setupCodexRunEnvironment({
          enableSubscriptionUsage: true,
        });

      let ephemeralCalls = 0;
      let directCalls = 0;
      let ephemeralSucceeds = false;
      let directSucceeds = false;
      server.use(
        http.post(ephemeralUrl, async ({ request }) => {
          ephemeralCalls += 1;
          if (!ephemeralSucceeds) {
            return HttpResponse.json({}, { status: 500 });
          }
          const body = (await request.json()) as {
            readonly taskId: string;
            readonly egress?: {
              readonly rules: readonly Record<string, unknown>[];
            };
          };
          return completeEphemeralTask(body, {
            usedPercent: 12,
            availableCount: 1,
          });
        }),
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
      ephemeralCalls = 0;
      directCalls = 0;

      // Empty cache -> Run admission emits _sandboxSubscriptionUsage.
      const run1 = await launchCodexRun(actor, tokens, "First Codex run");
      expect(run1.execution.featureFlags).toStrictEqual({
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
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

      // Fresh cache -> next Run admission omits _sandboxSubscriptionUsage.
      const run2 = await launchCodexRun(actor, tokens, "Second Codex run");
      expect(run2.execution.featureFlags).toBeUndefined();

      // List reads receive fresh snapshot with 0 EphemeralTask and 0 direct reads.
      const item = await listSubscription(actor, account.providerId);
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(0);
      expect(item?.planType).toBe("pro");
      expect(item?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
      expect(item?.subscriptionResetCredits).toBe(2);

      // After 5m TTL, a stale list read without a newer running-sandbox publish
      // falls back to an isolated EphemeralTask read returning responseBody synchronously.
      mockNow(start + FIVE_MINUTES_MS + 1000);
      ephemeralSucceeds = true;
      ephemeralCalls = 0;
      await refreshRunnerHeartbeat();
      const ephemeralFallback = await listSubscription(
        actor,
        account.providerId,
      );
      expect(ephemeralCalls).toBe(1);
      expect(directCalls).toBe(0);
      expect(ephemeralFallback?.subscriptionUsage?.fiveHour?.usedPercent).toBe(
        12,
      );

      // Host-observed 401 arms 60m cooldown -> Run admission omits _sandboxSubscriptionUsage
      // even after the 5m cache TTL expires.
      mockNow(start + FIVE_MINUTES_MS + 2000);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      mockNow(start + 2 * FIVE_MINUTES_MS + 2000);
      await refreshRunnerHeartbeat();
      const run3 = await launchCodexRun(actor, tokens, "Cooldown Codex run");
      expect(run3.execution.featureFlags).toBeUndefined();

      // Disabling the flag ignores running-sandbox webhooks and rolls back
      // immediately to direct API reads.
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
      });
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: now() }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      directSucceeds = true;
      ephemeralCalls = 0;
      directCalls = 0;
      mockNow(start + 70 * 60_000);
      const directRollback = await listSubscription(actor, account.providerId);
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(1);
      expect(directRollback?.subscriptionUsage?.fiveHour?.usedPercent).toBe(22);
    },
  );

  it(
    "enforces raw JSON validation, freshness monotonicity, expiry preservation vs zero clear, and 401 cooldown",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 3, 10, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl } = await setupCodexRunEnvironment({
        enableSubscriptionUsage: false,
      });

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

      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });
      server.use(
        http.post(ephemeralUrl, () => {
          return HttpResponse.json({}, { status: 500 });
        }),
      );
      const { execution } = await launchCodexRun(
        actor,
        tokens,
        "Validation run",
      );
      upstream.disable();

      let t = start + 121_000;
      mockNow(t);

      // Missing/invalid/empty responseBody on 200, expired-only windows, non-200/401,
      // stale (>5m) and future (>60s) timestamps are ignored.
      const invalidPayloads: readonly WebhookSubscriptionUsageRequest[] = [
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
        },
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: "not-json",
        },
        {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: "[1,2,3]",
        },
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
          observedAtMs: t,
          httpStatus: 500,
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
      const { actor, tokens, ephemeralUrl } = await setupCodexRunEnvironment({
        enableSubscriptionUsage: false,
      });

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

      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });
      server.use(
        http.post(ephemeralUrl, () => {
          return HttpResponse.json({}, { status: 500 });
        }),
      );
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

      // 1b. A subsequent measured Codex quota observation clears stale metadataObservedAtMs
      //     so visible credits track the fresh subscriptionUsageCachedAt instead of expiring early.
      const metadataTimestamp = t;
      t = metadataTimestamp + 120_000;
      mockNow(t);
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: t,
            planType: "pro",
            fiveHourUsed: 40,
            balance: 19,
            availableCount: 2,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      mockNow(metadataTimestamp + FIVE_MINUTES_MS + 1000);
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionUsage: { fiveHour: { usedPercent: 40 } },
        subscriptionCredits: { unlimited: false, balance: 19 },
        subscriptionResetCredits: 2,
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

      // 5. Concurrent Codex webhooks cannot clobber newer credits/resetCredits with a stale snapshot.
      t += FIVE_MINUTES_MS + 10_000;
      mockNow(t);
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: t,
            planType: "pro",
            fiveHourUsed: 20,
            balance: 25,
            availableCount: 3,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      t += 5000;
      mockNow(t + 3000);
      const [creditsClearResult, ...planOnlyResults] = await Promise.all([
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({
            plan_type: "pro",
            credits: { unlimited: false, balance: "10" },
            rate_limit_reset_credits: { available_count: 0 },
          }),
        }),
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t + 1000,
          httpStatus: 200,
          responseBody: JSON.stringify({ plan_type: "pro" }),
        }),
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "codex_usage",
          observedAtMs: t + 2000,
          httpStatus: 200,
          responseBody: JSON.stringify({ plan_type: "pro" }),
        }),
      ]);
      expect(
        [creditsClearResult, ...planOnlyResults].map((result) => {
          return result.status;
        }),
      ).toContain("published");
      if (creditsClearResult.status === "published") {
        await expect(
          listSubscription(actor, account.providerId),
        ).resolves.toMatchObject({
          subscriptionCredits: { unlimited: false, balance: 10 },
          subscriptionResetCredits: 0,
          subscriptionResetCreditsNextExpiresAt: null,
        });
      } else {
        await expect(
          listSubscription(actor, account.providerId),
        ).resolves.toMatchObject({
          subscriptionCredits: { unlimited: false, balance: 25 },
          subscriptionResetCredits: 3,
        });
      }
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

async function setupAntigravityRunEnvironment(options: {
  readonly enableSandboxSubscriptionUsage: boolean;
}) {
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
  let heartbeatSequence = 1;
  const runnerGroup = await runsApi.configureRunnerGroup({
    runnerIdentity: { runnerId, heartbeatGeneration: 1 },
    hostname: runnerHostname,
    heartbeat: { snapshotSequence: heartbeatSequence },
  });
  await runsApi.grantProEntitlement(actor, { stripeTransport: "http" });
  await setFeatureSwitches(actor, {
    [FeatureSwitchKey.GeminiAntigravity]: true,
    [FeatureSwitchKey.SandboxSubscriptionUsage]:
      options.enableSandboxSubscriptionUsage,
  });
  const tokens = new Map<string, string>();
  registerRunCleanup(actor, tokens);
  return {
    actor,
    tokens,
    ephemeralUrl: `https://${runnerHostname}/runners/${runnerId}/control/ephemeral-tasks`,
    refreshRunnerHeartbeat: async () => {
      heartbeatSequence += 1;
      await runsApi.registerDirectRunner(runnerGroup, {
        runnerIdentity: { runnerId, heartbeatGeneration: 1 },
        hostname: runnerHostname,
        heartbeat: { snapshotSequence: heartbeatSequence },
      });
    },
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

describe("Antigravity running-sandbox subscription usage webhooks", () => {
  afterEach(() => {
    clearMockNow();
  });

  it(
    "handles both arrival orders, concurrent startup webhooks, due-only admission, 403 cooldown preservation, and rollback",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 7, 1, 10, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl, refreshRunnerHeartbeat } =
        await setupAntigravityRunEnvironment({
          enableSandboxSubscriptionUsage: true,
        });

      let ephemeralCalls = 0;
      let directCalls = 0;
      let directSucceeds = false;
      const resetAt = new Date(start + 3 * 3_600_000).toISOString();
      server.use(
        http.post(ephemeralUrl, () => {
          ephemeralCalls += 1;
          return HttpResponse.json({}, { status: 500 });
        }),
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
      ephemeralCalls = 0;
      directCalls = 0;

      // Empty cache -> due-only admission grants antigravity:quota-summary and sets _sandboxSubscriptionUsage.
      const run1 = await launchAntigravityRun(
        actor,
        tokens,
        "Antigravity run 1",
      );
      expect(
        run1.execution.networkPolicies?.["model-provider:antigravity"],
      ).toMatchObject({
        allow: expect.arrayContaining(["antigravity:quota-summary"]),
      });
      expect(run1.execution.featureFlags).toStrictEqual({
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });

      // Order A: load_code_assist arrives first (updates plan without marking quota fresh), then quota_summary.
      let t = start + 1000;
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
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(0);
      expect(afterOrderA).toMatchObject({
        planType: "pro",
        subscriptionUsage: {
          fiveHour: { usedPercent: 35, remainingPercent: 65, resetAt },
        },
        subscriptionUsageCachedAt: new Date(t + 200).toISOString(),
      });

      // Fresh cache -> next Run admission keeps antigravity:quota-summary in deny and omits _sandboxSubscriptionUsage.
      const run2 = await launchAntigravityRun(
        actor,
        tokens,
        "Antigravity run 2",
      );
      expect(
        run2.execution.networkPolicies?.["model-provider:antigravity"]?.deny,
      ).toContain("antigravity:quota-summary");
      expect(run2.execution.featureFlags).toBeUndefined();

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

      // Concurrent startup webhooks (load_code_assist + quota_summary) both succeed via disjoint atomic cache patches.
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

      // Unrecognized tier is ignored and preserves verified planType; 401 is ignored (never arms cooldown).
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
          endpoint: "antigravity_quota_summary",
          observedAtMs: t,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // 403 on quota_summary arms 60m cooldown without clearing cached quota; duplicate 403 is ignored.
      t += 1000;
      mockNow(t);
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
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(0);
      expect(freshDuringCooldown).toMatchObject({
        planType: "ultra",
        subscriptionUsage: { fiveHour: { usedPercent: 20 } },
      });

      // Even after 5m TTL, cooldown suppresses both Run admission quota-summary and list EphemeralTask calls.
      t += FIVE_MINUTES_MS + 10_000;
      mockNow(t);
      await refreshRunnerHeartbeat();
      const runCooldown = await launchAntigravityRun(
        actor,
        tokens,
        "Cooldown Antigravity run",
      );
      expect(
        runCooldown.execution.networkPolicies?.["model-provider:antigravity"]
          ?.deny,
      ).toContain("antigravity:quota-summary");
      expect(runCooldown.execution.featureFlags).toBeUndefined();

      const staleDuringCooldown = await listSubscription(actor, accountId);
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(0);
      expect(staleDuringCooldown).toMatchObject({
        planType: "ultra",
        subscriptionUsage: null,
      });

      // Disabling _sandboxSubscriptionUsage ignores webhooks and rolls back immediately to direct reads.
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
      });
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "antigravity_quota_summary",
          observedAtMs: t + 1000,
          httpStatus: 200,
          responseBody: makeAntigravityQuotaSummaryJson({
            remainingFraction: 0.9,
            resetTime: resetAt,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      directSucceeds = true;
      mockNow(t + 65 * 60_000);
      const rolledBack = await listSubscription(actor, accountId);
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(2);
      expect(rolledBack).toMatchObject({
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
      const { actor, tokens, ephemeralUrl } =
        await setupAntigravityRunEnvironment({
          enableSandboxSubscriptionUsage: true,
        });
      server.use(
        http.post(ephemeralUrl, () => {
          return HttpResponse.json({}, { status: 500 });
        }),
      );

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
      await flushWaitUntilForTest();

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

function makeClaudeUsageJson(options: {
  readonly sessionPercent: number;
  readonly weeklyPercent: number;
  readonly fiveHourResetAt: string;
  readonly weeklyResetAt: string;
  readonly modelPercent?: number;
  readonly legacyOnly?: boolean;
}): string {
  if (options.legacyOnly) {
    return JSON.stringify({
      five_hour: {
        utilization: options.sessionPercent,
        resets_at: options.fiveHourResetAt,
      },
      seven_day: {
        utilization: options.weeklyPercent,
        resets_at: options.weeklyResetAt,
      },
    });
  }
  return JSON.stringify({
    five_hour: {
      utilization: options.sessionPercent,
      resets_at: options.fiveHourResetAt,
    },
    seven_day: {
      utilization: options.weeklyPercent,
      resets_at: options.weeklyResetAt,
    },
    limits: [
      {
        kind: "session",
        percent: options.sessionPercent,
        resets_at: options.fiveHourResetAt,
      },
      {
        kind: "weekly_all",
        percent: options.weeklyPercent,
        resets_at: options.weeklyResetAt,
      },
      ...(options.modelPercent === undefined
        ? []
        : [
            {
              kind: "weekly_scoped",
              is_active: false,
              percent: options.modelPercent,
              resets_at: options.weeklyResetAt,
              scope: {
                model: {
                  id: "claude-opus-5",
                  display_name: "Opus",
                },
              },
            },
          ]),
    ],
  });
}

async function setupClaudeRunEnvironment(options: {
  readonly enableSandboxSubscriptionUsage: boolean;
}) {
  mockSecretKmsHttp();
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
  const runnerHostname = `claude-sandbox-usage-${runnerId.slice(0, 8)}.runner.vm0.ai`;
  let heartbeatSequence = 1;
  const runnerGroup = await runsApi.configureRunnerGroup({
    runnerIdentity: { runnerId, heartbeatGeneration: 1 },
    hostname: runnerHostname,
    heartbeat: { snapshotSequence: heartbeatSequence },
  });
  await runsApi.grantProEntitlement(actor, { stripeTransport: "http" });
  await setFeatureSwitches(actor, {
    [FeatureSwitchKey.SandboxSubscriptionUsage]:
      options.enableSandboxSubscriptionUsage,
  });
  const tokens = new Map<string, string>();
  registerRunCleanup(actor, tokens);
  return {
    actor,
    tokens,
    ephemeralUrl: `https://${runnerHostname}/runners/${runnerId}/control/ephemeral-tasks`,
    refreshRunnerHeartbeat: async () => {
      heartbeatSequence += 1;
      await runsApi.registerDirectRunner(runnerGroup, {
        runnerIdentity: { runnerId, heartbeatGeneration: 1 },
        hostname: runnerHostname,
        heartbeat: { snapshotSequence: heartbeatSequence },
      });
    },
  };
}

async function connectClaudeAccount(
  actor: ApiTestUser,
  options: {
    readonly accountUuid: string;
    readonly email: string;
    readonly orgUuid?: string;
    readonly orgName?: string;
    readonly rateLimitTier?: string;
    readonly mode?: "add" | "reconnect";
    readonly modelProviderId?: string;
  },
): Promise<string> {
  server.use(
    http.post(CLAUDE_TOKEN_URL, () => {
      return HttpResponse.json({
        access_token: `sk-ant-oat01-${options.accountUuid}`,
      });
    }),
    http.get(CLAUDE_PROFILE_URL, () => {
      return HttpResponse.json({
        account: {
          uuid: options.accountUuid,
          email: options.email,
          has_claude_max: true,
          has_claude_pro: false,
        },
        organization: {
          uuid: options.orgUuid ?? `org-${options.accountUuid}`,
          name: options.orgName ?? "Ultra Workspace",
          organization_type: "claude_max",
          rate_limit_tier: options.rateLimitTier ?? "default_claude_max_20x",
        },
      });
    }),
  );
  mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
  const deviceApi = app()(claudeCodeDeviceAuthContract);
  const started = await accept(
    deviceApi.start({
      headers: userHeaders,
      body: {
        scope: "personal",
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
  const completed = await accept(
    deviceApi.complete({
      headers: userHeaders,
      body: {
        sessionToken: started.body.sessionToken,
        authorizationCode: `code-${options.accountUuid}#${state}`,
      },
    }),
    [200],
  );
  return completed.body.provider.id;
}

async function launchClaudeRun(
  actor: ApiTestUser,
  tokens: Map<string, string>,
  prompt: string,
) {
  const launched = await chat.sendAndLaunch(actor, {
    prompt,
    model: "claude-fable-5-1",
  });
  const execution = await runsApi.executionInput(launched.runId);
  tokens.set(launched.runId, execution.sandboxToken);
  return { runId: launched.runId, execution };
}

describe("Claude Code running-sandbox subscription usage webhooks", () => {
  afterEach(() => {
    clearMockNow();
  });

  it(
    "handles due-only separate usage firewall admission, verified plan preservation, CAS staleness, 401/403 cooldown, and rollback",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 8, 1, 10, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl, refreshRunnerHeartbeat } =
        await setupClaudeRunEnvironment({
          enableSandboxSubscriptionUsage: true,
        });

      let ephemeralCalls = 0;
      let directUsageCalls = 0;
      let directUsageSucceeds = false;
      const fiveHourResetAt = new Date(start + 3 * 3_600_000).toISOString();
      const weeklyResetAt = new Date(start + 4 * 24 * 3_600_000).toISOString();

      server.use(
        http.post(ephemeralUrl, () => {
          ephemeralCalls += 1;
          return HttpResponse.json({}, { status: 500 });
        }),
        http.get(CLAUDE_USAGE_URL, () => {
          directUsageCalls += 1;
          if (!directUsageSucceeds) {
            return HttpResponse.json({}, { status: 500 });
          }
          return HttpResponse.json({
            five_hour: {
              utilization: 60,
              resets_at: new Date(now() + 3_600_000).toISOString(),
            },
            seven_day: {
              utilization: 35,
              resets_at: new Date(now() + 2 * 24 * 3_600_000).toISOString(),
            },
          });
        }),
      );

      const accountId = await connectClaudeAccount(actor, {
        accountUuid: "claude-acct-1",
        email: "ultra@example.com",
        orgName: "Ultra Workspace",
        rateLimitTier: "default_claude_max_20x",
      });
      ephemeralCalls = 0;
      directUsageCalls = 0;

      // Empty cache -> due-only admission attaches separate model-provider:claude-code-oauth-usage
      // firewall while keeping model-provider:claude-code-oauth-token untouched.
      const run1 = await launchClaudeRun(actor, tokens, "Claude usage run 1");
      expect(run1.execution.cliAgentType).toBe("claude-code");
      expect(
        run1.execution.networkPolicies?.[
          "model-provider:claude-code-oauth-usage"
        ],
      ).toStrictEqual({
        allow: ["claude-code:oauth-usage"],
        ask: [],
        deny: [],
        unknownPolicy: "deny",
      });
      expect(
        run1.execution.networkPolicies?.[
          "model-provider:claude-code-oauth-token"
        ],
      ).toMatchObject({
        unknownPolicy: "allow",
      });
      expect(
        run1.execution.networkPolicies?.[
          "model-provider:claude-code-oauth-token"
        ]?.allow,
      ).not.toContain("claude-code:oauth-usage");
      expect(run1.execution.featureFlags).toStrictEqual({
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });

      // Publish structured 200 -> updates quota and preserves verified planType/email/workspace.
      let t = start + 1000;
      mockNow(t);
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId,
          endpoint: "claude_code_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeClaudeUsageJson({
            sessionPercent: 25,
            weeklyPercent: 40,
            fiveHourResetAt,
            weeklyResetAt,
            modelPercent: 15,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });

      const afterFirstPublish = await listSubscription(actor, accountId);
      expect(ephemeralCalls).toBe(0);
      expect(directUsageCalls).toBe(0);
      expect(afterFirstPublish).toMatchObject({
        planType: "ultra",
        accountEmail: "ultra@example.com",
        workspaceName: "Ultra Workspace",
        subscriptionUsage: {
          fiveHour: {
            usedPercent: 25,
            remainingPercent: 75,
            resetAt: fiveHourResetAt,
          },
          weekly: {
            usedPercent: 40,
            remainingPercent: 60,
            resetAt: weeklyResetAt,
          },
          modelWindows: [
            {
              key: "claude-opus-5",
              label: "Opus",
              usedPercent: 15,
              remainingPercent: 85,
            },
          ],
        },
        subscriptionUsageCachedAt: new Date(t).toISOString(),
      });

      // Fresh cache -> next run omits model-provider:claude-code-oauth-usage and _sandboxSubscriptionUsage.
      const run2 = await launchClaudeRun(actor, tokens, "Claude usage run 2");
      expect(
        run2.execution.networkPolicies?.[
          "model-provider:claude-code-oauth-usage"
        ],
      ).toBeUndefined();
      expect(run2.execution.featureFlags).toBeUndefined();

      // Stale delivery older than published observedAtMs is ignored via CAS.
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId,
          endpoint: "claude_code_usage",
          observedAtMs: t - 500,
          httpStatus: 200,
          responseBody: makeClaudeUsageJson({
            sessionPercent: 99,
            weeklyPercent: 99,
            fiveHourResetAt,
            weeklyResetAt,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Newer legacy-only 0% payload updates quota and still preserves verified planType.
      t += 10_000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "claude_code_usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: makeClaudeUsageJson({
            sessionPercent: 0,
            weeklyPercent: 0,
            fiveHourResetAt,
            weeklyResetAt,
            legacyOnly: true,
          }),
        }),
      ).resolves.toStrictEqual({ status: "published" });
      await expect(listSubscription(actor, accountId)).resolves.toMatchObject({
        planType: "ultra",
        subscriptionUsage: {
          fiveHour: { usedPercent: 0, remainingPercent: 100 },
          weekly: { usedPercent: 0, remainingPercent: 100 },
        },
      });

      // 401 arms 60m cooldown without clearing cached quota or verified planType; duplicate 403 is ignored.
      t += 2000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "claude_code_usage",
          observedAtMs: t,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      t += 1000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "claude_code_usage",
          observedAtMs: t,
          httpStatus: 403,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Still fresh within 5m: returns preserved cached quota & ultra plan without any reads.
      const freshDuringCooldown = await listSubscription(actor, accountId);
      expect(ephemeralCalls).toBe(0);
      expect(directUsageCalls).toBe(0);
      expect(freshDuringCooldown).toMatchObject({
        planType: "ultra",
        subscriptionUsage: { fiveHour: { usedPercent: 0 } },
      });

      // Past 5m TTL during 60m cooldown: suppresses both Run usage admission and list EphemeralTask calls.
      t += FIVE_MINUTES_MS + 10_000;
      mockNow(t);
      await refreshRunnerHeartbeat();
      const runCooldown = await launchClaudeRun(
        actor,
        tokens,
        "Claude cooldown run",
      );
      expect(
        runCooldown.execution.networkPolicies?.[
          "model-provider:claude-code-oauth-usage"
        ],
      ).toBeUndefined();
      expect(runCooldown.execution.featureFlags).toBeUndefined();

      const staleDuringCooldown = await listSubscription(actor, accountId);
      expect(ephemeralCalls).toBe(0);
      expect(directUsageCalls).toBe(0);
      expect(staleDuringCooldown).toMatchObject({
        planType: "ultra",
        subscriptionUsage: null,
      });

      // After 60m cooldown expires, 403 also arms cooldown cleanly.
      t += 65 * 60_000;
      mockNow(t);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "claude_code_usage",
          observedAtMs: t,
          httpStatus: 403,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });

      // Disabling _sandboxSubscriptionUsage ignores webhooks and rolls back immediately to direct reads.
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
      });
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId,
          endpoint: "claude_code_usage",
          observedAtMs: t + 1000,
          httpStatus: 200,
          responseBody: makeClaudeUsageJson({
            sessionPercent: 50,
            weeklyPercent: 50,
            fiveHourResetAt,
            weeklyResetAt,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      directUsageSucceeds = true;
      mockNow(t + 65 * 60_000);
      const rolledBack = await listSubscription(actor, accountId);
      expect(ephemeralCalls).toBe(0);
      expect(directUsageCalls).toBe(1);
      expect(rolledBack).toMatchObject({
        planType: "ultra",
        subscriptionUsage: {
          fiveHour: { usedPercent: 60, remainingPercent: 40 },
          weekly: { usedPercent: 35, remainingPercent: 65 },
        },
      });
    },
  );

  it(
    "enforces cross-provider endpoint isolation, A->B switch isolation, and post-completion rejection for Claude Code",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 8, 2, 10, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl } = await setupClaudeRunEnvironment({
        enableSandboxSubscriptionUsage: true,
      });
      mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_ID", "agy-client.example");
      mockOptionalEnv("ANTIGRAVITY_OAUTH_CLIENT_SECRET", "agy-client-secret");
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.GeminiAntigravity]: true,
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });
      server.use(
        http.post(ephemeralUrl, () => {
          return HttpResponse.json({}, { status: 500 });
        }),
      );

      const codexAccount = await createCodexAccount(
        actor,
        "ws-claude-cross-check",
      );
      const agyAccount = await connectAntigravityAccount(actor, {
        googleId: "agy-claude-cross-1",
        email: "agy-cross@gmail.com",
        failInitialCloudCode: true,
      });
      const claudeAccountA = await connectClaudeAccount(actor, {
        accountUuid: "claude-iso-a",
        email: "a@claude.example",
        orgName: "Org A",
      });

      const [codexRun, agyRun, claudeRun] = await Promise.all([
        launchCodexRun(actor, tokens, "Cross-provider Codex run"),
        launchAntigravityRun(actor, tokens, "Cross-provider Antigravity run"),
        launchClaudeRun(actor, tokens, "Cross-provider Claude run"),
      ]);

      const fiveHourResetAt = new Date(start + 3 * 3_600_000).toISOString();
      const weeklyResetAt = new Date(start + 4 * 24 * 3_600_000).toISOString();
      const claudeBody = makeClaudeUsageJson({
        sessionPercent: 20,
        weeklyPercent: 30,
        fiveHourResetAt,
        weeklyResetAt,
      });

      // Cross-provider endpoints are rejected cleanly in both directions.
      await expect(
        publishUsage(codexRun.execution.firewallToken, {
          accountId: codexAccount.providerId,
          endpoint: "claude_code_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: claudeBody,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(agyRun.execution.firewallToken, {
          accountId: agyAccount,
          endpoint: "claude_code_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: claudeBody,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(claudeRun.execution.firewallToken, {
          accountId: claudeAccountA,
          endpoint: "codex_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: now() }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(claudeRun.execution.firewallToken, {
          accountId: claudeAccountA,
          endpoint: "antigravity_load_code_assist",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeAntigravityLoadCodeAssistJson({
            id: "g1-pro-tier",
            name: "Google AI Pro",
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
      await expect(
        publishUsage(claudeRun.execution.firewallToken, {
          accountId: claudeAccountA,
          endpoint: "antigravity_quota_summary",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeAntigravityQuotaSummaryJson({
            remainingFraction: 0.5,
            resetTime: fiveHourResetAt,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Connect Account B and activate it -> Run bound to A cannot publish to B.
      const claudeAccountB = await connectClaudeAccount(actor, {
        accountUuid: "claude-iso-b",
        email: "b@claude.example",
        orgName: "Org B",
        mode: "add",
      });
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      await accept(
        app()(personalModelProviderAccountsByIdContract).activate({
          headers: userHeaders,
          params: { id: claudeAccountB },
          body: {},
        }),
        [200],
      );
      await expect(
        publishUsage(claudeRun.execution.firewallToken, {
          accountId: claudeAccountB,
          endpoint: "claude_code_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: claudeBody,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Bound run publishes strictly to Account A, then rejects post-completion deliveries.
      await expect(
        publishUsage(claudeRun.execution.firewallToken, {
          accountId: claudeAccountA,
          endpoint: "claude_code_usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: claudeBody,
        }),
      ).resolves.toStrictEqual({ status: "published" });

      await webhooks.requestAgentComplete(
        { runId: claudeRun.runId, exitCode: 0 },
        { authorization: `Bearer ${claudeRun.execution.sandboxToken}` },
        [200],
      );
      tokens.delete(claudeRun.runId);
      await flushWaitUntilForTest();

      await expect(
        publishUsage(claudeRun.execution.firewallToken, {
          accountId: claudeAccountA,
          endpoint: "claude_code_usage",
          observedAtMs: now() + 1000,
          httpStatus: 200,
          responseBody: claudeBody,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });
    },
  );
});
