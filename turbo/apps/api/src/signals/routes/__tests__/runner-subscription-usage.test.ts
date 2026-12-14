import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import {
  personalModelProviderAccountsByIdContract,
  personalModelProvidersMainContract,
  personalSubscriptionsContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  runnersSubscriptionUsageContract,
  type RunnerSubscriptionUsageGuestResult,
  type RunnerSubscriptionUsageHostObservation,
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

function makeMatchedPair(options: {
  readonly baseMs: number;
  readonly planType?: string;
  readonly fiveHourUsed?: number;
  readonly weeklyUsed?: number;
  readonly balance?: number;
  readonly availableCount?: number;
}): {
  readonly guestResult: RunnerSubscriptionUsageGuestResult;
  readonly hostObservation: RunnerSubscriptionUsageHostObservation;
} {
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
    guestResult: {
      provider: "codex",
      status: "ok",
      snapshot: {
        planType,
        usage: {
          fiveHour: {
            usedPercent: fiveHourUsed,
            remainingPercent: 100 - fiveHourUsed,
            resetAt: new Date(fiveHourResetSec * 1000).toISOString(),
            windowSeconds: FIVE_HOURS,
          },
          weekly: {
            usedPercent: weeklyUsed,
            remainingPercent: 100 - weeklyUsed,
            resetAt: new Date(weeklyResetSec * 1000).toISOString(),
            windowSeconds: WEEK,
          },
        },
        credits: {
          balance,
          unlimited: false,
        },
        resetCredits: {
          availableCount,
          nextExpiresAt: null,
          detailsStatus: "excluded",
        },
      },
      failure: null,
    },
    hostObservation: {
      observedAtMs: options.baseMs,
      httpStatus: 200,
      bodyVerified: true,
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

      const accountA = await runsApi.createPersonalModelProvider(actor, {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: "ws-account-a",
          }),
        },
      });
      const launched = await chat.sendAndLaunch(actor, {
        prompt: "Run on Codex Account A",
        model: "gpt-6-sol",
      });
      const execution = await runsApi.executionInput(launched.runId);
      tokens.set(launched.runId, execution.sandboxToken);

      const subApi = app()(runnersSubscriptionUsageContract);

      // Non-Official Runner auth is rejected.
      await accept(
        subApi.claim({
          headers: { authorization: "Bearer not-official" },
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: accountA.providerId,
          },
        }),
        [401, 403],
      );

      // Feature switch disabled stops the claim cleanly.
      const disabledClaim = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: accountA.providerId,
          },
        }),
        [200],
      );
      expect(disabledClaim.body).toStrictEqual({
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
      const wrongAccountClaim = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: accountBId,
          },
        }),
        [200],
      );
      expect(wrongAccountClaim.body).toStrictEqual({
        action: "stop",
        reason: "account_mismatch",
      });

      // Run bound to Account A still claims & publishes strictly for Account A.
      const claimA = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: accountA.providerId,
          },
        }),
        [200],
      );
      expect(claimA.body.action).toBe("collect");
      if (claimA.body.action !== "collect") {
        throw new Error("Expected collect action");
      }
      const pair = makeMatchedPair({
        baseMs: now(),
        planType: "plus",
        fiveHourUsed: 33,
      });
      const pubA = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: claimA.body.readId,
            providerType: "codex-oauth-token",
            accountId: accountA.providerId,
            outcome: "collected",
            guestResult: pair.guestResult,
            hostObservation: pair.hostObservation,
          },
        }),
        [200],
      );
      expect(pubA.body.published).toBeTruthy();
      expect(pubA.body.reason).toBe("published");

      // After the Run completes, further claims stop with run_inactive.
      await webhooks.requestAgentComplete(
        { runId: launched.runId, exitCode: 0 },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      tokens.delete(launched.runId);
      await flushWaitUntilForTest();

      const inactiveClaim = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: accountA.providerId,
          },
        }),
        [200],
      );
      expect(inactiveClaim.body).toStrictEqual({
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

      const account = await runsApi.createPersonalModelProvider(actor, {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: "ws-shared-lease",
          }),
        },
      });
      // Reset counts after initial connect-time attempt so we assert zero
      // EphemeralTask / direct reads during the Run and post-Run list read.
      ephemeralCalls = 0;
      directCalls = 0;
      const run1 = await chat.sendAndLaunch(actor, {
        prompt: "First concurrent Codex run",
        model: "gpt-6-sol",
      });
      const exec1 = await runsApi.executionInput(run1.runId);
      tokens.set(run1.runId, exec1.sandboxToken);
      expect(
        exec1.featureFlags?.[FeatureSwitchKey.SandboxSubscriptionUsage],
      ).toBeTruthy();

      const run2 = await chat.sendAndLaunch(actor, {
        prompt: "Second concurrent Codex run",
        model: "gpt-6-sol",
      });
      const exec2 = await runsApi.executionInput(run2.runId);
      tokens.set(run2.runId, exec2.sandboxToken);

      const subApi = app()(runnersSubscriptionUsageContract);

      // Run 1 claims the single account lease.
      const claim1 = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: run1.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(claim1.body.action).toBe("collect");
      if (claim1.body.action !== "collect") {
        throw new Error("Expected collect for run1");
      }
      expect(claim1.body.excludeResetCreditDetails).toBeTruthy();

      // Run 2 overlapping on the same account skips with in_progress.
      const claim2 = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: run2.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(claim2.body).toMatchObject({
        action: "skip",
        reason: "in_progress",
      });

      // Run 1 publishes corroborated usage.
      const pair = makeMatchedPair({
        baseMs: now(),
        planType: "pro",
        fiveHourUsed: 45,
        weeklyUsed: 20,
        balance: 18.5,
        availableCount: 2,
      });
      const published = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: run1.runId },
          body: {
            readId: claim1.body.readId,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "collected",
            guestResult: pair.guestResult,
            hostObservation: pair.hostObservation,
          },
        }),
        [200],
      );
      expect(published.body.published).toBeTruthy();
      expect(published.body.reason).toBe("published");
      expect(published.body.nextCheckAtMs).toBeGreaterThanOrEqual(
        start + FIVE_MINUTES_MS,
      );

      // Subsequent list reads get the fresh snapshot with 0 EphemeralTasks and 0 direct reads.
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const listed = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers: userHeaders,
        }),
        [200],
      );
      expect(ephemeralCalls).toBe(0);
      expect(directCalls).toBe(0);
      const item = listed.body.subscriptions.find((sub) => {
        return sub.id === account.providerId;
      });
      expect(item?.planType).toBe("pro");
      expect(item?.subscriptionUsage?.fiveHour?.usedPercent).toBe(45);
      expect(item?.subscriptionResetCredits).toBe(2);

      // Before TTL expires, claiming again skips as fresh.
      const freshSkip = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: run1.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(freshSkip.body).toMatchObject({
        action: "skip",
        reason: "fresh",
      });

      // Advancing past TTL on a long Run allows another claim.
      mockNow(start + FIVE_MINUTES_MS + 1000);
      const nextClaim = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: run1.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(nextClaim.body.action).toBe("collect");
    },
  );

  it(
    "enforces MITM corroboration, display-only preservation, host-only 401 cooldown, and reset-credit expiry preservation vs zero clear",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const start = Date.UTC(2030, 6, 3, 10, 0, 0);
      mockNow(start);
      const { actor, tokens } = await setupCodexRunEnvironment({
        enableSandboxUsage: true,
        enableEphemeralUsage: false,
      });

      const initialExpiryIso = new Date(start + 7_200_000).toISOString();
      server.use(
        http.get(DIRECT_USAGE_URL, () => {
          return HttpResponse.json({
            plan_type: "team",
            rate_limit: {
              primary_window: {
                used_percent: 10,
                limit_window_seconds: FIVE_HOURS,
                // Expires after 2 minutes so the display-only step runs while
                // the seeded credit/reset-credit metadata is still within TTL.
                reset_at: Math.floor((start + 120_000) / 1000),
              },
            },
            credits: { unlimited: false, balance: "25.0" },
            rate_limit_reset_credits: { available_count: 3 },
          });
        }),
        http.get(DIRECT_DETAILS_URL, () => {
          return HttpResponse.json({
            credits: [{ status: "available", expires_at: initialExpiryIso }],
          });
        }),
      );

      const account = await runsApi.createPersonalModelProvider(actor, {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: "ws-corroboration",
          }),
        },
      });
      // Seed durable planType="team", credits=25, resetCredits={availableCount:3, nextExpiresAt}.
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const seeded = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers: userHeaders,
        }),
        [200],
      );
      const seededSub = seeded.body.subscriptions.find((sub) => {
        return sub.id === account.providerId;
      });
      expect(seededSub?.planType).toBe("team");
      expect(seededSub?.subscriptionResetCredits).toBe(3);
      expect(seededSub?.subscriptionResetCreditsNextExpiresAt).toBe(
        initialExpiryIso,
      );

      const launched = await chat.sendAndLaunch(actor, {
        prompt: "Corroboration run",
        model: "gpt-6-sol",
      });
      const execution = await runsApi.executionInput(launched.runId);
      tokens.set(launched.runId, execution.sandboxToken);
      const subApi = app()(runnersSubscriptionUsageContract);

      async function claimFresh(atMs: number) {
        mockNow(atMs);
        const res = await accept(
          subApi.claim({
            headers: officialRunnerHeaders(),
            params: { runId: launched.runId },
            body: {
              providerType: "codex-oauth-token",
              accountId: account.providerId,
            },
          }),
          [200],
        );
        expect(res.body.action).toBe("collect");
        if (res.body.action !== "collect") {
          throw new Error(`Expected collect, got ${res.body.action}`);
        }
        return res.body.readId;
      }

      // 1. Missing host observation fails closed.
      let t = start + 121_000;
      const readMissing = await claimFresh(t);
      const pair1 = makeMatchedPair({ baseMs: t, fiveHourUsed: 80 });
      const missingRes = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: readMissing,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "collected",
            guestResult: pair1.guestResult,
            hostObservation: null,
          },
        }),
        [200],
      );
      expect(missingRes.body.published).toBeFalsy();
      expect(missingRes.body.reason).toBe("missing_corroboration");

      // 2. Forged guest window vs MITM body is rejected.
      t += 61_000;
      const readForged = await claimFresh(t);
      const forgedPair = makeMatchedPair({ baseMs: t, fiveHourUsed: 85 });
      const forgedGuest: RunnerSubscriptionUsageGuestResult = {
        ...forgedPair.guestResult,
        snapshot: {
          ...forgedPair.guestResult.snapshot!,
          usage: {
            ...forgedPair.guestResult.snapshot!.usage!,
            fiveHour: {
              ...forgedPair.guestResult.snapshot!.usage!.fiveHour!,
              usedPercent: 0,
              remainingPercent: 100,
            },
          },
        },
      };
      const forgedRes = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: readForged,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "collected",
            guestResult: forgedGuest,
            hostObservation: forgedPair.hostObservation,
          },
        }),
        [200],
      );
      expect(forgedRes.body.published).toBeFalsy();
      expect(forgedRes.body.reason).toBe("forged_mismatch");

      // 3. bodyVerified=false updates display windows while preserving durable plan/credits/resetCredits.
      t += 61_000;
      const readDisplayOnly = await claimFresh(t);
      const displayPair = makeMatchedPair({
        baseMs: t,
        planType: "free",
        fiveHourUsed: 55,
        balance: 0,
        availableCount: 0,
      });
      const displayRes = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: readDisplayOnly,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "collected",
            guestResult: displayPair.guestResult,
            hostObservation: {
              observedAtMs: t,
              httpStatus: 200,
              bodyVerified: false,
            },
          },
        }),
        [200],
      );
      expect(displayRes.body.published).toBeTruthy();
      expect(displayRes.body.reason).toBe("published_display_only");

      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const afterDisplay = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers: userHeaders,
        }),
        [200],
      );
      const subAfterDisplay = afterDisplay.body.subscriptions.find((sub) => {
        return sub.id === account.providerId;
      });
      expect(subAfterDisplay?.subscriptionUsage?.fiveHour?.usedPercent).toBe(
        55,
      );
      // Durable fields preserved!
      expect(subAfterDisplay?.planType).toBe("team");
      expect(subAfterDisplay?.subscriptionCredits).toStrictEqual({
        balance: 25,
        unlimited: false,
      });
      expect(subAfterDisplay?.subscriptionResetCredits).toBe(3);
      expect(subAfterDisplay?.subscriptionResetCreditsNextExpiresAt).toBe(
        initialExpiryIso,
      );

      // 4. Corroborated bodyVerified=true with excluded reset-credit details & availableCount>0 preserves future expiry.
      t += FIVE_MINUTES_MS + 1000;
      const readPreserve = await claimFresh(t);
      const preservePair = makeMatchedPair({
        baseMs: t,
        planType: "pro",
        fiveHourUsed: 65,
        availableCount: 2,
      });
      const preserveRes = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: readPreserve,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "collected",
            guestResult: preservePair.guestResult,
            hostObservation: preservePair.hostObservation,
          },
        }),
        [200],
      );
      expect(preserveRes.body.published).toBeTruthy();
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const afterPreserve = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers: userHeaders,
        }),
        [200],
      );
      const subAfterPreserve = afterPreserve.body.subscriptions.find((sub) => {
        return sub.id === account.providerId;
      });
      expect(subAfterPreserve?.planType).toBe("pro");
      expect(subAfterPreserve?.subscriptionResetCredits).toBe(2);
      expect(subAfterPreserve?.subscriptionResetCreditsNextExpiresAt).toBe(
        initialExpiryIso,
      );

      // 5. Corroborated availableCount === 0 clears stale reset-credit expiry.
      t += FIVE_MINUTES_MS + 1000;
      const readZero = await claimFresh(t);
      const zeroPair = makeMatchedPair({
        baseMs: t,
        planType: "pro",
        fiveHourUsed: 75,
        availableCount: 0,
      });
      const zeroRes = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: readZero,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "collected",
            guestResult: zeroPair.guestResult,
            hostObservation: zeroPair.hostObservation,
          },
        }),
        [200],
      );
      expect(zeroRes.body.published).toBeTruthy();
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const afterZero = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers: userHeaders,
        }),
        [200],
      );
      const subAfterZero = afterZero.body.subscriptions.find((sub) => {
        return sub.id === account.providerId;
      });
      expect(subAfterZero?.subscriptionResetCredits).toBe(0);
      expect(subAfterZero?.subscriptionResetCreditsNextExpiresAt).toBeNull();

      // 6. Guest-only 401 without host-observed 401 does NOT enter auth cooldown.
      t += FIVE_MINUTES_MS + 1000;
      const readGuest401 = await claimFresh(t);
      const guest401Res = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: readGuest401,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "failed",
            guestResult: {
              provider: "codex",
              status: "error",
              snapshot: null,
              failure: { code: "upstream_auth", upstreamStatus: 401 },
            },
            hostObservation: {
              observedAtMs: t,
              httpStatus: 500,
              bodyVerified: false,
            },
          },
        }),
        [200],
      );
      expect(guest401Res.body.reason).toBe("failed");

      // 7. Host-observed 401 enters auth cooldown.
      t += 61_000;
      const readHost401 = await claimFresh(t);
      const host401Res = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: readHost401,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "failed",
            guestResult: {
              provider: "codex",
              status: "error",
              snapshot: null,
              failure: { code: "upstream_auth", upstreamStatus: 401 },
            },
            hostObservation: {
              observedAtMs: t,
              httpStatus: 401,
              bodyVerified: false,
            },
          },
        }),
        [200],
      );
      expect(host401Res.body.reason).toBe("auth_rejected");

      const cooldownClaim = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(cooldownClaim.body).toMatchObject({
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
          return HttpResponse.json({
            taskId: body.taskId,
            status: "completed",
            exitCode: 0,
            stdout: JSON.stringify({
              provider: "codex",
              status: "ok",
              snapshot: {
                planType: "pro",
                usage: {
                  fiveHour: {
                    usedPercent: 12,
                    remainingPercent: 88,
                    resetAt: new Date(now() + 3_600_000).toISOString(),
                    windowSeconds: FIVE_HOURS,
                  },
                  weekly: null,
                },
                credits: { balance: 10, unlimited: false },
                resetCredits: {
                  availableCount: 1,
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
        }),
      );

      const account = await runsApi.createPersonalModelProvider(actor, {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: "ws-lifecycle",
          }),
        },
      });
      const launched = await chat.sendAndLaunch(actor, {
        prompt: "Lifecycle run",
        model: "gpt-6-sol",
      });
      const execution = await runsApi.executionInput(launched.runId);
      tokens.set(launched.runId, execution.sandboxToken);
      const subApi = app()(runnersSubscriptionUsageContract);

      // Move past connect-time ephemeral refresh TTL so the first claim collects.
      mockNow(start + FIVE_MINUTES_MS + 1000);

      // 1. Cancellation release immediately frees the lease.
      const claimCancel = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(claimCancel.body.action).toBe("collect");
      if (claimCancel.body.action !== "collect") {
        throw new Error("Expected collect");
      }
      const cancelled = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: claimCancel.body.readId,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "cancelled",
          },
        }),
        [200],
      );
      expect(cancelled.body.published).toBeFalsy();
      expect(cancelled.body.reason).toBe("cancelled");

      // Replaying cancelled readId is rejected.
      const replayCancel = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: claimCancel.body.readId,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "cancelled",
          },
        }),
        [200],
      );
      expect(replayCancel.body.reason).toBe("claim_not_owned");

      // 2. Lease expiry allows takeover and rejects expired publish.
      const claimExpire = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(claimExpire.body.action).toBe("collect");
      if (claimExpire.body.action !== "collect") {
        throw new Error("Expected collect");
      }
      mockNow(claimExpire.body.expiresAtMs + 1000);
      const claimAfterExpire = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(claimAfterExpire.body.action).toBe("collect");
      const expiredPublish = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: claimExpire.body.readId,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "cancelled",
          },
        }),
        [200],
      );
      expect(expiredPublish.body.reason).toBe("claim_not_owned");

      // 3. Reconnecting credentials invalidates the in-flight claim (grant change).
      if (claimAfterExpire.body.action !== "collect") {
        throw new Error("Expected collect");
      }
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
      const staleGrantPair = makeMatchedPair({
        baseMs: now(),
        fiveHourUsed: 90,
      });
      const staleGrantPublish = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            readId: claimAfterExpire.body.readId,
            providerType: "codex-oauth-token",
            accountId: account.providerId,
            outcome: "collected",
            guestResult: staleGrantPair.guestResult,
            hostObservation: staleGrantPair.hostObservation,
          },
        }),
        [200],
      );
      expect(staleGrantPublish.body.published).toBeFalsy();
      expect(staleGrantPublish.body.reason).toBe("claim_not_owned");

      // 4. Disabling _sandboxSubscriptionUsage immediately rolls back to isolated EphemeralTask reads.
      await setFeatureSwitches(actor, {
        [FeatureSwitchKey.SandboxSubscriptionUsage]: false,
      });
      const rolledBackClaim = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(rolledBackClaim.body).toStrictEqual({
        action: "stop",
        reason: "feature_disabled",
      });

      ephemeralCalls = 0;
      mockNow(now() + FIVE_MINUTES_MS + 1000);
      await refreshRunnerHeartbeat();
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const listed = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers: userHeaders,
        }),
        [200],
      );
      expect(ephemeralCalls).toBe(1);
      const item = listed.body.subscriptions.find((sub) => {
        return sub.id === account.providerId;
      });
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
          return HttpResponse.json({
            taskId: body.taskId,
            status: "completed",
            exitCode: 0,
            stdout: JSON.stringify({
              provider: "codex",
              status: "ok",
              snapshot: {
                planType: "pro",
                usage: {
                  fiveHour: {
                    usedPercent: 100,
                    remainingPercent: 0,
                    resetAt: new Date(now() + 3_600_000).toISOString(),
                    windowSeconds: FIVE_HOURS,
                  },
                  weekly: null,
                },
                credits: { balance: 10, unlimited: false },
                resetCredits: {
                  availableCount: 2,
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
        }),
      );

      const account = await runsApi.createPersonalModelProvider(actor, {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({
            accountId: `ws-terminal-race-${outcome}`,
          }),
        },
      });
      const launched = await chat.sendAndLaunch(actor, {
        prompt: "Terminal race run",
        model: "gpt-6-sol",
      });
      const execution = await runsApi.executionInput(launched.runId);
      tokens.set(launched.runId, execution.sandboxToken);
      const subApi = app()(runnersSubscriptionUsageContract);

      // Expire the connect-time cache so the running sandbox claims a live read.
      mockNow(start + FIVE_MINUTES_MS + 1000);
      await refreshRunnerHeartbeat();

      // Claim an in-flight read while the Run is running.
      const claimBeforeEnd = await accept(
        subApi.claim({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body: {
            providerType: "codex-oauth-token",
            accountId: account.providerId,
          },
        }),
        [200],
      );
      expect(claimBeforeEnd.body.action).toBe("collect");
      if (claimBeforeEnd.body.action !== "collect") {
        throw new Error("Expected collect");
      }

      // Run terminates (e.g. usage_limit failure) and deletes active_agent_runs
      // before Runner publishes the in-flight attempt or teardown cancellation.
      await webhooks.requestAgentComplete(
        { runId: launched.runId, exitCode: 1 },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      tokens.delete(launched.runId);

      const postEndPair = makeMatchedPair({
        baseMs: now(),
        fiveHourUsed: 100,
      });
      const postEndPublish = await accept(
        subApi.publish({
          headers: officialRunnerHeaders(),
          params: { runId: launched.runId },
          body:
            outcome === "cancelled"
              ? {
                  readId: claimBeforeEnd.body.readId,
                  providerType: "codex-oauth-token",
                  accountId: account.providerId,
                  outcome: "cancelled",
                }
              : {
                  readId: claimBeforeEnd.body.readId,
                  providerType: "codex-oauth-token",
                  accountId: account.providerId,
                  outcome: "collected",
                  guestResult: postEndPair.guestResult,
                  hostObservation: postEndPair.hostObservation,
                },
        }),
        [200],
      );
      expect(postEndPublish.body.published).toBeFalsy();
      expect(postEndPublish.body.reason).toBe(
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
    "preserves fresh omitted credits/reset-credits on verified metadata-only sandbox publishes without tearing expiry",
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

      const account = await runsApi.createPersonalModelProvider(actor, {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({ accountId: "ws-meta-partial" }),
        },
      });
      mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
      const seeded = await accept(
        app()(thirdPartySubscriptionsMainContract).list({
          headers: userHeaders,
        }),
        [200],
      );
      expect(
        seeded.body.subscriptions.find((sub) => {
          return sub.id === account.providerId;
        }),
      ).toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 25 },
        subscriptionResetCredits: 3,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      const launched = await chat.sendAndLaunch(actor, {
        prompt: "Metadata-only partial credits run",
        model: "gpt-6-sol",
      });
      const execution = await runsApi.executionInput(launched.runId);
      tokens.set(launched.runId, execution.sandboxToken);
      const subApi = app()(runnersSubscriptionUsageContract);

      // Disable direct upstream so subsequent list reads observe persisted
      // sandbox cache without overwriting it.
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
        const claimed = await accept(
          subApi.claim({
            headers: officialRunnerHeaders(),
            params: { runId: launched.runId },
            body: {
              providerType: "codex-oauth-token",
              accountId: account.providerId,
            },
          }),
          [200],
        );
        expect(claimed.body.action).toBe("collect");
        if (claimed.body.action !== "collect") {
          throw new Error(`Expected collect, got ${claimed.body.action}`);
        }
        const published = await accept(
          subApi.publish({
            headers: officialRunnerHeaders(),
            params: { runId: launched.runId },
            body: {
              readId: claimed.body.readId,
              providerType: "codex-oauth-token",
              accountId: account.providerId,
              outcome: "collected",
              guestResult: {
                provider: "codex",
                status: "ok",
                snapshot: {
                  planType: "pro",
                  usage: null,
                  credits: fields.credits,
                  resetCredits:
                    fields.availableCount === null
                      ? null
                      : {
                          availableCount: fields.availableCount,
                          nextExpiresAt: null,
                          detailsStatus: "excluded",
                        },
                },
                failure: null,
              },
              hostObservation: {
                observedAtMs: atMs,
                httpStatus: 200,
                bodyVerified: true,
                body: {
                  planType: "pro",
                  primaryWindow: null,
                  secondaryWindow: null,
                  credits: fields.credits,
                  resetCreditsAvailableCount: fields.availableCount,
                },
              },
            },
          }),
          [200],
        );
        expect(published.body.published).toBeTruthy();
        mocks.clerk.session(actor.userId, actor.orgId, "org:admin");
        const listed = await accept(
          app()(thirdPartySubscriptionsMainContract).list({
            headers: userHeaders,
          }),
          [200],
        );
        return listed.body.subscriptions.find((sub) => {
          return sub.id === account.providerId;
        });
      }

      // 1. Credits present, resetCredits omitted within TTL: preserves fresh
      //    resetCredits (3) and its live expiry without tearing them apart.
      const afterCreditsOnly = await claimAndPublishMetadataOnly(
        start + 121_000,
        {
          credits: { unlimited: false, balance: 18.5 },
          availableCount: null,
        },
      );
      expect(afterCreditsOnly).toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 18.5 },
        subscriptionResetCredits: 3,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      // 2. ResetCredits present, credits omitted within TTL: preserves fresh
      //    subscriptionCredits (18.5) and live expiry.
      const afterResetOnly = await claimAndPublishMetadataOnly(
        start + 182_000,
        {
          credits: null,
          availableCount: 1,
        },
      );
      expect(afterResetOnly).toMatchObject({
        subscriptionCredits: { unlimited: false, balance: 18.5 },
        subscriptionResetCredits: 1,
        subscriptionResetCreditsNextExpiresAt: futureExpiry,
      });

      // 3. Once prior metadata is stale (> 5m), omitted resetCredits is not
      //    carried and expiry is not orphaned alongside an absent count.
      const afterStaleCreditsOnly = await claimAndPublishMetadataOnly(
        start + 182_000 + FIVE_MINUTES_MS + 1000,
        {
          credits: { unlimited: false, balance: 15 },
          availableCount: null,
        },
      );
      expect(afterStaleCreditsOnly?.subscriptionCredits).toStrictEqual({
        unlimited: false,
        balance: 15,
      });
      expect(afterStaleCreditsOnly?.subscriptionResetCredits).toBeUndefined();
      expect(
        afterStaleCreditsOnly?.subscriptionResetCreditsNextExpiresAt,
      ).toBeNull();
    },
  );
});
