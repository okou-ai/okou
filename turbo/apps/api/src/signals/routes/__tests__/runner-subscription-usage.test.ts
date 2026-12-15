import { randomUUID } from "node:crypto";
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
import { flushWaitUntilForTest } from "../../context/wait-until";
import { settleIncludingAbort } from "../../utils";
import { featureSwitchesRoutes } from "../feature-switches";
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

const routes = Object.freeze([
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
        endpoint: "usage",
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
          endpoint: "usage",
          observedAtMs: now(),
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({
            baseMs: now(),
            fiveHourUsed: 99,
          }),
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Non-usage endpoints are rejected by the strict webhook schema.
      await accept(
        app()(webhookSubscriptionUsageContract).publish({
          headers: { authorization: `Bearer ${execution.firewallToken}` },
          body: {
            accountId: accountA.providerId,
            endpoint: "reset_credit_details" as "usage",
            observedAtMs: now(),
            httpStatus: 200,
            responseBody: JSON.stringify({ credits: [] }),
          },
        }),
        [400],
      );

      // Run bound to A publishes strictly to A.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: accountA.providerId,
          endpoint: "usage",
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
    "emits _refreshSubscriptionUsage only when cache is due, populates fresh cache with zero EphemeralTasks, falls back to EphemeralTask after TTL, and rolls back cleanly when disabled",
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

      // Empty cache -> Run admission emits both _sandboxSubscriptionUsage and _refreshSubscriptionUsage.
      const run1 = await launchCodexRun(actor, tokens, "First Codex run");
      expect(run1.execution.featureFlags).toStrictEqual({
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
        _refreshSubscriptionUsage: true,
      });

      const published = await publishUsage(run1.execution.firewallToken, {
        accountId: account.providerId,
        endpoint: "usage",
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

      // Fresh cache -> next Run admission enables host MITM observation without triggering a background probe.
      const run2 = await launchCodexRun(actor, tokens, "Second Codex run");
      expect(run2.execution.featureFlags).toStrictEqual({
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });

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

      // Host-observed 401 arms 60m cooldown -> Run admission omits _refreshSubscriptionUsage
      // even after the 5m cache TTL expires.
      mockNow(start + FIVE_MINUTES_MS + 2000);
      await expect(
        publishUsage(run2.execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "usage",
          observedAtMs: now(),
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      mockNow(start + 2 * FIVE_MINUTES_MS + 2000);
      await refreshRunnerHeartbeat();
      const run3 = await launchCodexRun(actor, tokens, "Cooldown Codex run");
      expect(run3.execution.featureFlags).toStrictEqual({
        [FeatureSwitchKey.SandboxSubscriptionUsage]: true,
      });

      // Disabling the flag ignores running-sandbox webhooks and rolls back
      // immediately to direct API reads.
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
      });
      await expect(
        publishUsage(run1.execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "usage",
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
          endpoint: "usage",
          observedAtMs: t,
          httpStatus: 200,
        },
        {
          accountId: account.providerId,
          endpoint: "usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: "not-json",
        },
        {
          accountId: account.providerId,
          endpoint: "usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: "[1,2,3]",
        },
        {
          accountId: account.providerId,
          endpoint: "usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: "{}",
        },
        {
          accountId: account.providerId,
          endpoint: "usage",
          observedAtMs: t,
          httpStatus: 200,
          responseBody: JSON.stringify({ rate_limit: { primary_window: {} } }),
        },
        {
          accountId: account.providerId,
          endpoint: "usage",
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
          endpoint: "usage",
          observedAtMs: t,
          httpStatus: 500,
        },
        {
          accountId: account.providerId,
          endpoint: "usage",
          observedAtMs: t - FIVE_MINUTES_MS - 1,
          httpStatus: 200,
          responseBody: makeChatgptUsageJson({ baseMs: t }),
        },
        {
          accountId: account.providerId,
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
          observedAtMs: t,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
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
          endpoint: "usage",
          observedAtMs: beforeReconnectMs,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "ignored" });

      // Post-reconnect 401 is NOT suppressed by the ignored pre-reconnect 401.
      await expect(
        publishUsage(execution.firewallToken, {
          accountId: account.providerId,
          endpoint: "usage",
          observedAtMs: t + 1000,
          httpStatus: 401,
        }),
      ).resolves.toStrictEqual({ status: "auth_rejected" });
    },
  );
});
