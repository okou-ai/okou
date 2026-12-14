import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  runnersSubscriptionUsageContract,
  type RunnerSubscriptionUsageHostObservation,
  type RunnerSubscriptionUsagePublishRequest,
} from "@okouai/api-contracts/contracts/runners";
import { thirdPartySubscriptionsMainContract } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { afterEach, describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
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
import { runnersRoutes } from "../runners";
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

const routes = Object.freeze([
  ...featureSwitchesRoutes,
  ...meModelProvidersListRoutes,
  ...meThirdPartySubscriptionsListRoutes,
  ...meModelProviderAccountRoutes,
  ...meModelProvidersUpsertRoutes,
  ...runnersRoutes,
]);

function officialRunnerHeaders() {
  return {
    authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
  };
}

function app() {
  return setupApp({ context, routes });
}

async function claimUsage(runId: string, accountId: string) {
  const res = await accept(
    app()(runnersSubscriptionUsageContract).claim({
      headers: officialRunnerHeaders(),
      params: { runId },
      body: { accountId },
    }),
    [200],
  );
  return res.body;
}

async function claimCollect(runId: string, accountId: string) {
  const body = await claimUsage(runId, accountId);
  expect(body.action).toBe("collect");
  if (body.action !== "collect") {
    throw new Error(`Expected collect, got ${body.action}`);
  }
  return body;
}

async function publishUsage(
  runId: string,
  body: RunnerSubscriptionUsagePublishRequest,
) {
  const res = await accept(
    app()(runnersSubscriptionUsageContract).publish({
      headers: officialRunnerHeaders(),
      params: { runId },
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

function completedEphemeralTaskResponse(
  taskId: string,
  options: { readonly usedPercent: number; readonly availableCount: number },
) {
  return HttpResponse.json({
    taskId,
    status: "completed",
    exitCode: 0,
    stdout: JSON.stringify({
      provider: "codex",
      status: "ok",
      snapshot: {
        planType: "pro",
        usage: {
          fiveHour: {
            usedPercent: options.usedPercent,
            remainingPercent: 100 - options.usedPercent,
            resetAt: new Date(now() + 3_600_000).toISOString(),
            windowSeconds: FIVE_HOURS,
          },
          weekly: null,
        },
        credits: { balance: 10, unlimited: false },
        resetCredits: {
          availableCount: options.availableCount,
          nextExpiresAt: null,
          detailsStatus: "fetched",
        },
      },
      failure: null,
    }),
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

function makeHostObservation(options: {
  readonly baseMs: number;
  readonly planType?: string;
  readonly fiveHourUsed?: number;
  readonly weeklyUsed?: number;
  readonly balance?: number;
  readonly availableCount?: number;
}): RunnerSubscriptionUsageHostObservation {
  const planType = options.planType ?? "pro";
  const fiveHourUsed = options.fiveHourUsed ?? 45;
  const weeklyUsed = options.weeklyUsed ?? 30;
  const balance = options.balance ?? 18.5;
  const availableCount = options.availableCount ?? 2;
  const fiveHourResetSec = Math.floor((options.baseMs + 3_600_000) / 1000);
  const weeklyResetSec = Math.floor(
    (options.baseMs + 3 * 24 * 3_600_000) / 1000,
  );

  return {
    observedAtMs: options.baseMs,
    httpStatus: 200,
    body: {
      planType,
      primaryWindow: {
        usedPercent: fiveHourUsed,
        limitWindowSeconds: FIVE_HOURS,
        resetAtEpochSeconds: fiveHourResetSec,
        resetAfterSeconds: 3600,
      },
      secondaryWindow: {
        usedPercent: weeklyUsed,
        limitWindowSeconds: WEEK,
        resetAtEpochSeconds: weeklyResetSec,
        resetAfterSeconds: 3 * 24 * 3600,
      },
      credits: {
        unlimited: false,
        balance,
      },
      resetCreditsAvailableCount: availableCount,
    },
  };
}

async function setupCodexRunEnvironment(options: {
  readonly enableSandboxUsage: boolean;
  readonly enableEphemeralUsage?: boolean;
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
  await runsApi.grantProEntitlement(actor);
  await setFeatureSwitches(actor, {
    [FeatureSwitchKey.SandboxSubscriptionUsage]: options.enableSandboxUsage,
    ...(options.enableEphemeralUsage !== undefined
      ? {
          [FeatureSwitchKey.EphemeralSubscriptionUsage]:
            options.enableEphemeralUsage,
        }
      : {}),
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

describe("Runner running-sandbox Codex subscription usage routes", () => {
  afterEach(() => {
    clearMockNow();
  });

  it(
    "enforces Official Runner auth, feature switch, active Run status, concrete account binding, and A->B switch isolation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 1, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupCodexRunEnvironment({
        enableSandboxUsage: false,
      });

      const accountA = await createCodexAccount(actor, "ws-account-a");
      const { runId, execution } = await launchCodexRun(
        actor,
        tokens,
        "Run on Codex Account A",
      );

      // Non-Official Runner auth is rejected.
      await accept(
        app()(runnersSubscriptionUsageContract).claim({
          headers: { authorization: "Bearer not-official" },
          params: { runId },
          body: { accountId: accountA.providerId },
        }),
        [401, 403],
      );

      // Feature switch disabled stops the claim cleanly.
      await expect(
        claimUsage(runId, accountA.providerId),
      ).resolves.toStrictEqual({
        action: "stop",
        reason: "feature_disabled",
      });

      // Enable the feature switch and add Account B as the new active default.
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

      // Run bound to Account A cannot claim for Account B even though B is now default.
      await expect(claimUsage(runId, accountBId)).resolves.toStrictEqual({
        action: "stop",
        reason: "account_mismatch",
      });

      // Run bound to Account A still claims & publishes strictly for Account A.
      const claimA = await claimCollect(runId, accountA.providerId);
      const pubA = await publishUsage(runId, {
        readId: claimA.readId,
        accountId: accountA.providerId,
        outcome: "collected",
        hostObservation: makeHostObservation({
          baseMs: now(),
          planType: "plus",
          fiveHourUsed: 33,
        }),
      });
      expect(pubA.reason).toBe("published");

      // After the Run completes, further claims stop with run_inactive.
      await webhooks.requestAgentComplete(
        { runId, exitCode: 0 },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      tokens.delete(runId);
      await flushWaitUntilForTest();

      await expect(
        claimUsage(runId, accountA.providerId),
      ).resolves.toStrictEqual({
        action: "stop",
        reason: "run_inactive",
      });
    },
  );

  it(
    "shares one lease across overlapping Runs, populates fresh cache with zero EphemeralTasks, and reschedules after TTL on long Runs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 2, 10, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl } = await setupCodexRunEnvironment({
        enableSandboxUsage: true,
        enableEphemeralUsage: true,
      });

      let ephemeralCalls = 0;
      let directCalls = 0;
      server.use(
        http.post(ephemeralUrl, () => {
          ephemeralCalls += 1;
          return HttpResponse.json({}, { status: 500 });
        }),
        http.get(DIRECT_USAGE_URL, () => {
          directCalls += 1;
          return HttpResponse.json({}, { status: 500 });
        }),
      );

      const account = await createCodexAccount(actor, "ws-shared-lease");
      // Reset counts after initial connect-time attempt so we assert zero
      // EphemeralTask / direct reads during the Run and post-Run list read.
      ephemeralCalls = 0;
      directCalls = 0;
      const run1 = await launchCodexRun(
        actor,
        tokens,
        "First concurrent Codex run",
      );
      expect(
        run1.execution.featureFlags?.[
          FeatureSwitchKey.SandboxSubscriptionUsage
        ],
      ).toBeTruthy();

      const run2 = await launchCodexRun(
        actor,
        tokens,
        "Second concurrent Codex run",
      );

      // Run 1 claims the single account lease; overlapping Run 2 skips with in_progress.
      const claim1 = await claimCollect(run1.runId, account.providerId);
      await expect(
        claimUsage(run2.runId, account.providerId),
      ).resolves.toMatchObject({
        action: "skip",
        reason: "in_progress",
      });

      // Run 1 publishes host-observed usage.
      const published = await publishUsage(run1.runId, {
        readId: claim1.readId,
        accountId: account.providerId,
        outcome: "collected",
        hostObservation: makeHostObservation({
          baseMs: now(),
          planType: "pro",
          fiveHourUsed: 45,
          weeklyUsed: 20,
          balance: 18.5,
          availableCount: 2,
        }),
      });
      expect(published.reason).toBe("published");
      expect(published.nextCheckAtMs).toBeGreaterThanOrEqual(
        start + FIVE_MINUTES_MS,
      );

      // Subsequent list reads get the fresh snapshot with 0 EphemeralTasks and 0 direct reads.
      const item = await listSubscription(actor, account.providerId);
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(0);
      expect(item?.planType).toBe("pro");
      expect(item?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
      expect(item?.subscriptionResetCredits).toBe(2);

      // Before TTL expires, claiming again skips as fresh.
      await expect(
        claimUsage(run1.runId, account.providerId),
      ).resolves.toMatchObject({
        action: "skip",
        reason: "fresh",
      });

      // Advancing past TTL on a long Run allows another claim.
      mockNow(start + FIVE_MINUTES_MS + 1000);
      expect((await claimUsage(run1.runId, account.providerId)).action).toBe(
        "collect",
      );
    },
  );

  it(
    "enforces host-MITM-only publication, fail-closed missing body, host-only 401 cooldown, and reset-credit expiry preservation vs zero clear",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 3, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupCodexRunEnvironment({
        enableSandboxUsage: true,
        enableEphemeralUsage: false,
      });

      const initialExpiryIso = new Date(start + 7_200_000).toISOString();
      let directAvailable = true;
      server.use(
        http.get(DIRECT_USAGE_URL, () => {
          if (!directAvailable) {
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
          if (!directAvailable) {
            return new HttpResponse(null, { status: 503 });
          }
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: initialExpiryIso }],
          });
        }),
      );

      const account = await createCodexAccount(actor, "ws-host-only");
      // Seed durable planType="team", credits=25, resetCredits={availableCount:3, nextExpiresAt}.
      const seededSub = await listSubscription(actor, account.providerId);
      expect(seededSub?.planType).toBe("team");
      expect(seededSub?.subscriptionResetCredits).toBe(3);
      expect(seededSub?.subscriptionResetCreditsNextExpiresAt).toBe(
        initialExpiryIso,
      );

      const { runId } = await launchCodexRun(
        actor,
        tokens,
        "Host observation run",
      );
      directAvailable = false;

      async function claimAt(atMs: number) {
        mockNow(atMs);
        return (await claimCollect(runId, account.providerId)).readId;
      }

      // 1. Missing host observation fails closed without writing cache.
      let t = start + 121_000;
      const missingRes = await publishUsage(runId, {
        readId: await claimAt(t),
        accountId: account.providerId,
        outcome: "collected",
        hostObservation: null,
      });
      expect(missingRes.reason).toBe("missing_observation");

      // 2. HTTP 200 without verified body fails closed (no display-only write)
      //    and preserves seeded plan/credits/resetCredits untouched.
      t += 61_000;
      const unverifiedRes = await publishUsage(runId, {
        readId: await claimAt(t),
        accountId: account.providerId,
        outcome: "collected",
        hostObservation: { observedAtMs: t, httpStatus: 200 },
      });
      expect(unverifiedRes.reason).toBe("missing_observation");

      const subAfterUnverified = await listSubscription(
        actor,
        account.providerId,
      );
      expect(subAfterUnverified?.planType).toBe("team");
      expect(subAfterUnverified?.subscriptionCredits).toStrictEqual({
        balance: 25,
        unlimited: false,
      });
      expect(subAfterUnverified?.subscriptionResetCredits).toBe(3);
      expect(subAfterUnverified?.subscriptionResetCreditsNextExpiresAt).toBe(
        initialExpiryIso,
      );

      // 3. Host-observed body with availableCount>0 updates windows/plan/credits
      //    while preserving live future reset-credit expiry.
      t += 61_000;
      const preserveRes = await publishUsage(runId, {
        readId: await claimAt(t),
        accountId: account.providerId,
        outcome: "collected",
        hostObservation: makeHostObservation({
          baseMs: t,
          planType: "pro",
          fiveHourUsed: 65,
          availableCount: 2,
        }),
      });
      expect(preserveRes.reason).toBe("published");
      const subAfterPreserve = await listSubscription(
        actor,
        account.providerId,
      );
      expect(subAfterPreserve?.planType).toBe("pro");
      expect(subAfterPreserve?.subscriptionUsage?.fiveHour?.usedPercent).toBe(
        65,
      );
      expect(subAfterPreserve?.subscriptionResetCredits).toBe(2);
      expect(subAfterPreserve?.subscriptionResetCreditsNextExpiresAt).toBe(
        initialExpiryIso,
      );

      // 4. Host-observed availableCount === 0 clears stale reset-credit expiry.
      t += FIVE_MINUTES_MS + 1000;
      const zeroRes = await publishUsage(runId, {
        readId: await claimAt(t),
        accountId: account.providerId,
        outcome: "collected",
        hostObservation: makeHostObservation({
          baseMs: t,
          planType: "pro",
          fiveHourUsed: 75,
          availableCount: 0,
        }),
      });
      expect(zeroRes.reason).toBe("published");
      const subAfterZero = await listSubscription(actor, account.providerId);
      expect(subAfterZero?.subscriptionResetCredits).toBe(0);
      expect(subAfterZero?.subscriptionResetCreditsNextExpiresAt).toBeNull();

      // 5. Failed outcome without host-observed 401 does NOT enter auth cooldown.
      t += FIVE_MINUTES_MS + 1000;
      const failed500Res = await publishUsage(runId, {
        readId: await claimAt(t),
        accountId: account.providerId,
        outcome: "failed",
        hostObservation: { observedAtMs: t, httpStatus: 500 },
      });
      expect(failed500Res.reason).toBe("failed");

      // 6. Host-observed 401 enters auth cooldown.
      t += 61_000;
      const host401Res = await publishUsage(runId, {
        readId: await claimAt(t),
        accountId: account.providerId,
        outcome: "failed",
        hostObservation: { observedAtMs: t, httpStatus: 401 },
      });
      expect(host401Res.reason).toBe("auth_rejected");
      await expect(
        claimUsage(runId, account.providerId),
      ).resolves.toMatchObject({
        action: "skip",
        reason: "cooldown",
      });
    },
  );

  it(
    "handles replay rejection, cancellation release, lease expiry, grant change invalidation, and feature-switch rollback to isolated reads",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 4, 10, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl, refreshRunnerHeartbeat } =
        await setupCodexRunEnvironment({
          enableSandboxUsage: true,
          enableEphemeralUsage: true,
        });

      let ephemeralCalls = 0;
      server.use(
        http.post(ephemeralUrl, async ({ request }) => {
          ephemeralCalls += 1;
          const body = (await request.json()) as { readonly taskId: string };
          return completedEphemeralTaskResponse(body.taskId, {
            usedPercent: 12,
            availableCount: 1,
          });
        }),
      );

      const account = await createCodexAccount(actor, "ws-lifecycle");
      const { runId } = await launchCodexRun(actor, tokens, "Lifecycle run");

      // Move past connect-time ephemeral refresh TTL so the first claim collects.
      mockNow(start + FIVE_MINUTES_MS + 1000);

      // 1. Cancellation release immediately frees the lease; replay is rejected.
      const claimCancel = await claimCollect(runId, account.providerId);
      const cancelled = await publishUsage(runId, {
        readId: claimCancel.readId,
        accountId: account.providerId,
        outcome: "cancelled",
      });
      expect(cancelled.reason).toBe("cancelled");

      const replayCancel = await publishUsage(runId, {
        readId: claimCancel.readId,
        accountId: account.providerId,
        outcome: "cancelled",
      });
      expect(replayCancel.reason).toBe("claim_not_owned");

      // 2. Lease expiry allows takeover and rejects expired publish.
      const claimExpire = await claimCollect(runId, account.providerId);
      mockNow(claimExpire.expiresAtMs + 1000);
      const claimAfterExpire = await claimCollect(runId, account.providerId);
      const expiredPublish = await publishUsage(runId, {
        readId: claimExpire.readId,
        accountId: account.providerId,
        outcome: "cancelled",
      });
      expect(expiredPublish.reason).toBe("claim_not_owned");

      // 3. Reconnecting credentials invalidates the in-flight claim (grant change).
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      await accept(
        app()(personalModelProvidersMainContract).upsert({
          headers: userHeaders,
          body: {
            type: "codex-oauth-token",
            authMethod: "auth_json",
            secrets: {
              CODEX_AUTH_JSON: makeCodexAuthJson({
                accountId: "ws-lifecycle",
              }),
            },
          },
        }),
        [200, 201],
      );
      const staleGrantPublish = await publishUsage(runId, {
        readId: claimAfterExpire.readId,
        accountId: account.providerId,
        outcome: "collected",
        hostObservation: makeHostObservation({
          baseMs: now(),
          fiveHourUsed: 90,
        }),
      });
      expect(staleGrantPublish.reason).toBe("claim_not_owned");

      // 4. Disabling _sandboxSubscriptionUsage immediately rolls back to isolated EphemeralTask reads.
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
      });
      await expect(
        claimUsage(runId, account.providerId),
      ).resolves.toStrictEqual({
        action: "stop",
        reason: "feature_disabled",
      });

      ephemeralCalls = 0;
      mockNow(now() + FIVE_MINUTES_MS + 1000);
      await refreshRunnerHeartbeat();
      const item = await listSubscription(actor, account.providerId);
      expect(ephemeralCalls).toBe(1);
      expect(item?.subscriptionUsage?.fiveHour?.usedPercent).toBe(12);
    },
  );

  it.each(["collected", "cancelled"] as const)(
    "strips the owned pendingRead lease when a post-termination %s publish arrives after active_agent_runs deletion",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (outcome) => {
      const start = Date.UTC(2030, 6, 4, 14, 0, 0);
      mockNow(start);
      const { actor, tokens, ephemeralUrl, refreshRunnerHeartbeat } =
        await setupCodexRunEnvironment({
          enableSandboxUsage: true,
          enableEphemeralUsage: true,
        });

      let ephemeralCalls = 0;
      server.use(
        http.post(ephemeralUrl, async ({ request }) => {
          ephemeralCalls += 1;
          const body = (await request.json()) as { readonly taskId: string };
          return completedEphemeralTaskResponse(body.taskId, {
            usedPercent: 100,
            availableCount: 2,
          });
        }),
      );

      const account = await createCodexAccount(
        actor,
        `ws-terminal-race-${outcome}`,
      );
      const { runId, execution } = await launchCodexRun(
        actor,
        tokens,
        "Terminal race run",
      );

      // Expire the connect-time cache so the running sandbox claims a live read.
      mockNow(start + FIVE_MINUTES_MS + 1000);
      await refreshRunnerHeartbeat();
      const claimBeforeEnd = await claimCollect(runId, account.providerId);

      // Run terminates (e.g. usage_limit failure) and deletes active_agent_runs
      // before Runner publishes the in-flight attempt or teardown cancellation.
      await webhooks.requestAgentComplete(
        { runId, exitCode: 1 },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      tokens.delete(runId);

      const postEndPublish = await publishUsage(
        runId,
        outcome === "cancelled"
          ? {
              readId: claimBeforeEnd.readId,
              accountId: account.providerId,
              outcome: "cancelled",
            }
          : {
              readId: claimBeforeEnd.readId,
              accountId: account.providerId,
              outcome: "collected",
              hostObservation: makeHostObservation({
                baseMs: now(),
                fiveHourUsed: 100,
              }),
            },
      );
      expect(postEndPublish.reason).toBe(
        outcome === "cancelled" ? "cancelled" : "run_inactive",
      );

      // Immediate post-run detail read (same timestamp, no 30s wait) runs
      // isolated EphemeralTask right away instead of seeing a stuck lease.
      ephemeralCalls = 0;
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const immediateDetail = await accept(
        app()(personalSubscriptionsContract).get({
          headers: userHeaders,
          params: { id: account.providerId },
        }),
        [200],
      );
      expect(ephemeralCalls).toBe(1);
      expect(
        immediateDetail.body.subscriptionUsage?.fiveHour?.usedPercent,
      ).toBe(100);
    },
  );

  it(
    "updates credits/reset-credits and preserves live expiry on metadata-only host observations without advancing quota freshness",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 5, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupCodexRunEnvironment({
        enableSandboxUsage: true,
        enableEphemeralUsage: false,
      });

      const futureExpiry = new Date(start + 7_200_000).toISOString();
      let directAvailable = true;
      server.use(
        http.get(DIRECT_USAGE_URL, () => {
          if (!directAvailable) {
            return new HttpResponse(null, { status: 503 });
          }
          return HttpResponse.json({
            plan_type: "pro",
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
          if (!directAvailable) {
            return new HttpResponse(null, { status: 503 });
          }
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: futureExpiry }],
          });
        }),
      );

      const account = await createCodexAccount(actor, "ws-meta-only");
      await expect(
        listSubscription(actor, account.providerId),
      ).resolves.toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 25 },
        subscriptionResetCredits: 3,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      const { runId } = await launchCodexRun(
        actor,
        tokens,
        "Metadata-only host observation run",
      );
      directAvailable = false;

      async function claimAndPublishMetadataOnly(
        atMs: number,
        fields: {
          readonly credits: {
            readonly unlimited: boolean;
            readonly balance: number | null;
          } | null;
          readonly availableCount: number | null;
        },
      ) {
        mockNow(atMs);
        const claimed = await claimCollect(runId, account.providerId);
        const published = await publishUsage(runId, {
          readId: claimed.readId,
          accountId: account.providerId,
          outcome: "collected",
          hostObservation: {
            observedAtMs: atMs,
            httpStatus: 200,
            body: {
              planType: "pro",
              primaryWindow: null,
              secondaryWindow: null,
              credits: fields.credits,
              resetCreditsAvailableCount: fields.availableCount,
            },
          },
        });
        expect(published.reason).toBe("published");
        return await listSubscription(actor, account.providerId);
      }

      // 1. Metadata-only publish with credits + resetCredits > 0 updates both
      //    and preserves live future expiry without advancing quota freshness.
      const afterMeta = await claimAndPublishMetadataOnly(start + 121_000, {
        credits: { unlimited: false, balance: 18.5 },
        availableCount: 1,
      });
      expect(afterMeta).toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 18.5 },
        subscriptionResetCredits: 1,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      // 2. Plan-only metadata publish within TTL preserves fresh prior credits
      //    and reset-credit count/expiry (matching direct Codex reads).
      const afterPlanOnly = await claimAndPublishMetadataOnly(start + 182_000, {
        credits: null,
        availableCount: null,
      });
      expect(afterPlanOnly).toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 18.5 },
        subscriptionResetCredits: 1,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      // 3. Explicit absent resetCredits alongside fresh credits clears resetCredits
      //    and expiry instead of orphaning an expiry with no count.
      const afterCreditsWithoutReset = await claimAndPublishMetadataOnly(
        start + 182_000 + FIVE_MINUTES_MS + 1000,
        {
          credits: { unlimited: false, balance: 15 },
          availableCount: null,
        },
      );
      expect(afterCreditsWithoutReset?.subscriptionCredits).toStrictEqual({
        unlimited: false,
        balance: 15,
      });
      expect(
        afterCreditsWithoutReset?.subscriptionResetCredits,
      ).toBeUndefined();
      expect(
        afterCreditsWithoutReset?.subscriptionResetCreditsNextExpiresAt,
      ).toBeNull();
    },
  );
});
