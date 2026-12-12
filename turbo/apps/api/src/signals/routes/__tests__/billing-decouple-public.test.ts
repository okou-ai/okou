import { randomUUID } from "node:crypto";
import { chatThreadUsageContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  cronCleanupSandboxesContract,
  cronCompactUsageEventsContract,
  cronProactiveContract,
} from "@okouai/api-contracts/contracts/cron";
import { morningBriefPreferenceContract } from "@okouai/api-contracts/contracts/morning-brief-preference";
import { onboardingCompleteContract } from "@okouai/api-contracts/contracts/onboarding";
import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import {
  runWebhookContract,
  webhookClerkContract,
} from "@okouai/api-contracts/contracts/webhooks";
import {
  AUTO_RUN_PROVIDER,
  PROACTIVE_USAGE_PRICING_PROVIDER,
} from "@okouai/core/auto-run-model";
import { MODEL_PROVIDER_TYPES } from "../../../lib/model-provider-config";
import { createStore } from "ccstate";
import { expect, onTestFinished, test } from "vitest";
import { boolean, object, string, uuid } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadUsageRoutes } from "../chat-threads-usage";
import { cronCleanupSandboxesRoutes } from "../cron-cleanup-sandboxes";
import { cronCompactUsageEventsRoutes } from "../cron-compact-usage-events";
import { cronProactiveRoutes } from "../cron-proactive";
import { morningBriefPreferenceRoutes } from "../morning-brief-preference";
import { onboardingCompleteRoutes } from "../onboarding-complete";
import { usageRecordRoutes } from "../usage-record";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { webhooksClerkRoutes } from "../webhooks-clerk";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const callbacks = createWebhookCallbackApi(context);
const firewall = createFirewallApi(context);

const sandboxBillingClaimsSchema = object({
  threadId: uuid().nullable(),
  modelBillable: boolean(),
  modelUsageProvider: string().min(1),
});

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function decodeSandboxClaims(token: string): unknown {
  const prefix = "vm0_sandbox_";
  if (!token.startsWith(prefix)) {
    throw new Error("Expected sandbox token prefix");
  }
  const payload = token.slice(prefix.length).split(".")[1];
  if (!payload) {
    throw new Error("Expected JWT payload segment");
  }
  return JSON.parse(Buffer.from(payload, "base64url").toString("utf8"));
}

test(
  "compacts hot usage events by thread hour, preserves usage records, and omits per-turn details after compaction",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    onTestFinished(() => {
      clearMockNow();
    });
    // Compaction deletes expired rows across every tenant.
    const compactApi = (
      await setupApp({
        context,
        routes: cronCompactUsageEventsRoutes,
        isolatePg: true,
      })
    )(cronCompactUsageEventsContract);
    const startAt = Date.parse("2026-11-10T10:15:00Z");
    mockNow(startAt);

    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      clockTime: now,
    });
    const turn1 = await owner.sendChatRun(owner.actor, {
      prompt: "First turn in thread A",
      model: null,
    });
    const exec1 = await owner.executionInput(turn1.runId);

    const usageApi = setupApp({ context, routes: chatThreadUsageRoutes })(
      chatThreadUsageContract,
    );
    const telemetryApi = setupApp({
      context,
      routes: webhooksAgentHealthUsageTelemetryRoutes,
    })(runWebhookContract);
    const usageRecordApi = setupApp({ context, routes: usageRecordRoutes })(
      usageRecordContract,
    );

    const reportModelOutput = (
      runId: string,
      sandboxToken: string,
      quantity: number,
    ) => {
      return accept(
        telemetryApi.usageEvent({
          headers: { authorization: `Bearer ${sandboxToken}` },
          body: {
            runId,
            events: [
              {
                kind: "model",
                provider: "gpt-6-astra",
                category: "tokens.output",
                quantity,
                idempotencyKey: randomUUID(),
              },
            ],
          },
        }),
        [200],
      );
    };

    const finishRun = (
      runId: string,
      sandboxToken: string,
      framework: string,
      sessionId: string,
    ) => {
      return callbacks.requestAgentComplete(
        {
          runId,
          exitCode: 0,
          completion: {
            cliAgentType: framework,
            cliAgentSessionId: sessionId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        { authorization: `Bearer ${sandboxToken}` },
        [200],
      );
    };

    await reportModelOutput(turn1.runId, exec1.sandboxToken, 10_000);
    await reportModelOutput(turn1.runId, exec1.sandboxToken, 20_000);
    await finishRun(
      turn1.runId,
      exec1.sandboxToken,
      exec1.cliAgentType,
      exec1.piSessionId ?? `s-${turn1.runId}`,
    );
    await flushWaitUntilForTest();

    // Verify per-turn hot usage before compaction
    const hotUsage = await accept(
      usageApi.read({
        headers: session(owner.actor),
        params: { id: turn1.threadId },
        body: { chatEventIds: [turn1.runId] },
      }),
      [200],
    );
    expect(hotUsage.body.runs).toStrictEqual([
      {
        runId: turn1.runId,
        usage: expect.objectContaining({
          totalCredits: 30,
        }),
      },
    ]);

    // Advance clock past the 4-day hot compaction window and compact
    mockNow(startAt + 5 * 24 * 60 * 60 * 1000);
    const compacted = await accept(
      compactApi.compact({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    expect(compacted.body.rawRowsDeleted).toBeGreaterThanOrEqual(2);
    expect(compacted.body.hourlyRowsInserted).toBeGreaterThanOrEqual(1);
    expect(compacted.body.hourlyRowsInserted).toBeLessThan(
      compacted.body.rawRowsDeleted,
    );

    // Settings -> Usage Records still reports the compacted thread row
    const recordAfter = await accept(
      usageRecordApi.get({
        headers: session(owner.actor),
        query: { range: "7d", tz: "UTC" },
      }),
      [200],
    );
    expect(recordAfter.body.totalCredits).toBe(30);
    expect(recordAfter.body.rows).toStrictEqual([
      expect.objectContaining({
        threadId: turn1.threadId,
        tokens: 30_000,
        credits: 30,
      }),
    ]);

    // Compacted (>4d) turns no longer return per-turn in-thread breakdowns
    const compactedThreadUsage = await accept(
      usageApi.read({
        headers: session(owner.actor),
        params: { id: turn1.threadId },
        body: { chatEventIds: [turn1.runId] },
      }),
      [200],
    );
    expect(compactedThreadUsage.body.runs).toStrictEqual([]);
  },
);

test(
  "keeps unpriced usage inside the compaction window and deletes it after the window",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    onTestFinished(() => {
      clearMockNow();
    });
    // Compaction deletes expired rows across every tenant.
    const compactApi = (
      await setupApp({
        context,
        routes: cronCompactUsageEventsRoutes,
        isolatePg: true,
      })
    )(cronCompactUsageEventsContract);
    const usageApi = setupApp({ context, routes: chatThreadUsageRoutes })(
      chatThreadUsageContract,
    );
    const telemetryApi = setupApp({
      context,
      routes: webhooksAgentHealthUsageTelemetryRoutes,
    })(runWebhookContract);

    const settleUnpricedTurn = async (prompt: string) => {
      const owner = await publicChatActor(context, {
        stripeTransport: "http",
        clockTime: now,
      });
      const turn = await owner.sendChatRun(owner.actor, {
        prompt,
        model: null,
      });
      const execution = await owner.executionInput(turn.runId);
      await accept(
        telemetryApi.usageEvent({
          headers: { authorization: `Bearer ${execution.sandboxToken}` },
          body: {
            runId: turn.runId,
            events: [
              {
                kind: "connector",
                provider: "fixture-unpriced-connector",
                category: "invocation",
                quantity: 1,
                idempotencyKey: randomUUID(),
              },
            ],
          },
        }),
        [200],
      );
      await callbacks.requestAgentComplete(
        {
          runId: turn.runId,
          exitCode: 0,
          completion: {
            cliAgentType: execution.cliAgentType,
            cliAgentSessionId: execution.piSessionId ?? `s-${turn.runId}`,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      return { ...turn, actor: owner.actor };
    };
    const readTurnUsage = async (turn: {
      readonly actor: ApiTestUser;
      readonly threadId: string;
      readonly runId: string;
    }) => {
      const read = await accept(
        usageApi.read({
          headers: session(turn.actor),
          params: { id: turn.threadId },
          body: { chatEventIds: [turn.runId] },
        }),
        [200],
      );
      return read.body.runs;
    };
    const unpricedUsage = (runId: string) => {
      return [
        {
          runId,
          usage: expect.objectContaining({
            totalCredits: 0,
            breakdown: [
              expect.objectContaining({ kind: "connector", credits: 0 }),
            ],
          }),
        },
      ];
    };

    // Settle this turn ten days before the database clock, past the window.
    mockNow(now() - 10 * 24 * 60 * 60 * 1000);
    const expired = await settleUnpricedTurn("Unpriced usage past the window");
    clearMockNow();
    const recent = await settleUnpricedTurn("Unpriced usage inside the window");
    await expect(readTurnUsage(expired)).resolves.toStrictEqual(
      unpricedUsage(expired.runId),
    );
    await expect(readTurnUsage(recent)).resolves.toStrictEqual(
      unpricedUsage(recent.runId),
    );

    const compacted = await accept(
      compactApi.compact({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    // The held-row signal still reports the error row it removes.
    expect(compacted.body).toMatchObject({
      billingErrorHeldRows: 1,
      billingErrorRowsDeleted: 1,
    });

    await expect(readTurnUsage(expired)).resolves.toStrictEqual([]);
    await expect(readTurnUsage(recent)).resolves.toStrictEqual(
      unpricedUsage(recent.runId),
    );
  },
);

test(
  "embeds billing claims in sandbox JWTs and settles runner usage from JWT claims",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, {
      stripeTransport: "http",
      clockTime: now,
    });
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Check JWT billing claims and settlement",
      model: null,
    });
    const execution = await owner.executionInput(launched.runId);

    const claims = sandboxBillingClaimsSchema.parse(
      decodeSandboxClaims(execution.sandboxToken),
    );
    expect(claims).toStrictEqual({
      threadId: launched.threadId,
      modelBillable: true,
      modelUsageProvider: "@preset/okou-1-0",
    });

    const telemetryApi = setupApp({
      context,
      routes: webhooksAgentHealthUsageTelemetryRoutes,
    })(runWebhookContract);
    await accept(
      telemetryApi.usageEvent({
        headers: { authorization: `Bearer ${execution.sandboxToken}` },
        body: {
          runId: launched.runId,
          events: [
            {
              kind: "model",
              provider: "gpt-6-astra",
              category: "tokens.output",
              quantity: 10_000,
              idempotencyKey: randomUUID(),
            },
          ],
        },
      }),
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: launched.runId,
        exitCode: 0,
        completion: {
          cliAgentType: execution.cliAgentType,
          cliAgentSessionId: execution.piSessionId ?? `jwt-${launched.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();

    const usageApi = setupApp({ context, routes: chatThreadUsageRoutes })(
      chatThreadUsageContract,
    );
    const settled = await accept(
      usageApi.read({
        headers: session(owner.actor),
        params: { id: launched.threadId },
        body: { chatEventIds: [launched.runId] },
      }),
      [200],
    );
    expect(settled.body.runs).toStrictEqual([
      {
        runId: launched.runId,
        usage: expect.objectContaining({
          totalCredits: 10,
          breakdown: [
            expect.objectContaining({
              kind: "model",
              credits: 10,
              providers: [
                expect.objectContaining({
                  provider: "@preset/okou-1-0",
                  credits: 10,
                }),
              ],
            }),
          ],
        }),
      },
    ]);
  },
);

test(
  "prices proactive runs at 0 credits via @preset/okou-proactive while enforcing credit checks on non-model paid tools",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    onTestFinished(() => {
      clearMockNow();
    });
    // Compaction deletes expired rows across every tenant.
    const compactApi = (
      await setupApp({
        context,
        routes: cronCompactUsageEventsRoutes,
        isolatePg: true,
      })
    )(cronCompactUsageEventsContract);
    const bdd = createBddApi(context);
    const runs = createRunsApi(context);
    const chatCallbacks = createChatCallbacksApi(context);
    bdd.acceptStorageWrites();
    chatCallbacks.acceptChatObjectStorage();
    chatCallbacks.disableVapid();
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-proactive-openrouter-key");
    mockEnv(
      "OKOU_DATA_ROUTER_URL",
      "https://router-proactive.example.test/mcp",
    );
    mockEnv("OKOU_DATA_TOKEN", "proactive-data-token");

    mockNow(Date.parse("2020-01-01T00:00:00Z"));
    const actor = bdd.user({ orgRole: "org:admin" });
    if (!actor.orgId) {
      throw new Error("Expected organization member");
    }
    const orgCreatedData = {
      id: actor.orgId,
      createdBy: actor.userId,
      createdAt: Date.parse("2020-01-01T00:00:00Z"),
    };
    context.mocks.clerk.verifyWebhook.mockResolvedValue({
      type: "organization.created",
      data: orgCreatedData,
    });
    const chats = createChatFilesBddApi(context);
    const [group] = await Promise.all([
      runs.configureRunnerGroup(),
      runs.ensurePersonalSubscriptionModel(actor),
      accept(
        setupApp({ context, routes: webhooksClerkRoutes })(
          webhookClerkContract,
        ).post({
          body: JSON.stringify({
            type: "organization.created",
            data: orgCreatedData,
          }),
          extraHeaders: {
            "svix-id": `msg_${randomUUID()}`,
            "svix-timestamp": String(Math.floor(now() / 1000)),
            "svix-signature": "v1,signed-by-clerk",
          },
        }),
        [200],
      ),
      createStore().set(
        seedOrgMembership$,
        { orgId: actor.orgId, userId: actor.userId, role: "admin" },
        context.signal,
      ),
    ]);

    const headers = session(actor);
    await accept(
      setupApp({ context, routes: onboardingCompleteRoutes })(
        onboardingCompleteContract,
      ).complete({
        headers,
        body: { timezone: "UTC" },
      }),
      [200],
    );
    const enabled = await accept(
      setupApp({ context, routes: morningBriefPreferenceRoutes })(
        morningBriefPreferenceContract,
      ).update({
        headers,
        body: { enabled: true },
      }),
      [200],
    );
    expect(enabled.body).toMatchObject({
      enabled: true,
      unavailableReason: null,
    });

    // Establish recent member activity so proactive dispatch considers the owner active
    await accept(
      chats.requestSendEvent(
        actor,
        {
          prompt: "Check active workspace status",
          clientEventId: randomUUID(),
          model: "claude-fable-5-1",
        },
        [201],
      ),
      [201],
    );
    await flushWaitUntilForTest();
    const activityRun = await runs.nextReceivedExecution(group);
    const telemetryApi = setupApp({
      context,
      routes: webhooksAgentHealthUsageTelemetryRoutes,
    })(runWebhookContract);
    // Drain starter onboarding usage-pack credits to 0 before proactive dispatch
    await accept(
      telemetryApi.usageEvent({
        headers: { authorization: `Bearer ${activityRun.sandboxToken}` },
        body: {
          runId: activityRun.runId,
          events: [
            {
              kind: "image",
              provider: "gpt-image-1",
              category: "output_image.low.standard",
              quantity: 500,
              idempotencyKey: randomUUID(),
            },
          ],
        },
      }),
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: activityRun.runId,
        exitCode: 0,
        completion: {
          cliAgentType: activityRun.cliAgentType,
          cliAgentSessionId: `activity-${activityRun.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${activityRun.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();

    expect((await runs.readBillingStatus(actor)).credits).toBeLessThanOrEqual(
      0,
    );

    mockNow(Date.parse("2020-01-01T07:00:00Z"));
    await runs.registerDirectRunner(group);
    const cronRes = await accept(
      setupApp({ context, routes: cronProactiveRoutes })(
        cronProactiveContract,
      ).dispatch({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    expect(cronRes.body.enqueued).toBeGreaterThanOrEqual(1);
    await accept(
      setupApp({ context, routes: cronCleanupSandboxesRoutes })(
        cronCleanupSandboxesContract,
      ).cleanup({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    await flushWaitUntilForTest();

    const claimed = await runs.nextReceivedExecution(group);

    // 1. Sandbox JWT carries @preset/okou-proactive
    const claims = sandboxBillingClaimsSchema.parse(
      decodeSandboxClaims(claimed.sandboxToken),
    );
    expect(claims.modelBillable).toBeTruthy();
    expect(claims.modelUsageProvider).toBe(PROACTIVE_USAGE_PRICING_PROVIDER);

    // 2. At 0 credits, managed built-in OpenRouter model auth succeeds
    const managedSecret = MODEL_PROVIDER_TYPES[AUTO_RUN_PROVIDER].secretName;
    const modelAuth = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${claimed.firewallToken}` },
      {
        authHeaders: {
          Authorization: `Bearer ${secretTemplate(managedSecret)}`,
        },
        firewallBillable: true,
      },
      [200],
    );
    expect(modelAuth.body).toMatchObject({
      resolvedSecrets: [managedSecret],
    });

    // 3. At 0 credits, non-model paid tools enforce credit checks (402) and Data Router stays forbidden on proactive runs (403)
    const billableToolAuth = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${claimed.firewallToken}` },
      {
        authHeaders: {},
        firewallBillable: true,
      },
      [402],
    );
    expect(billableToolAuth.body).toMatchObject({
      error: { code: "INSUFFICIENT_CREDITS" },
    });

    const dataAuth = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${claimed.firewallToken}` },
      {
        authHeaders: {
          Authorization: `Bearer ${secretTemplate("OKOU_DATA_TOKEN")}`,
        },
        firewallBillable: true,
      },
      [403],
    );
    expect(dataAuth.body).toMatchObject({
      error: { code: "FORBIDDEN" },
    });

    // 4. Reporting massive model token usage on the proactive run settles at 0 credits
    const balanceBeforeProactive = (await runs.readBillingStatus(actor))
      .credits;
    const categories = [
      "tokens.output",
      "tokens.input.fast",
      "tokens.output.fast",
      "tokens.cache_read.fast",
      "tokens.cache_creation.fast",
      "tokens.input.long_context.fast",
      "tokens.output.long_context.fast",
      "tokens.cache_read.long_context.fast",
      "tokens.cache_creation.long_context.fast",
    ];
    await accept(
      telemetryApi.usageEvent({
        headers: { authorization: `Bearer ${claimed.sandboxToken}` },
        body: {
          runId: claimed.runId,
          events: categories.map((category) => {
            return {
              kind: "model" as const,
              provider: "gpt-6-astra",
              category,
              quantity: 500_000,
              idempotencyKey: randomUUID(),
            };
          }),
        },
      }),
      [200],
    );
    await callbacks.requestAgentComplete(
      {
        runId: claimed.runId,
        exitCode: 0,
        completion: {
          cliAgentType: claimed.cliAgentType,
          cliAgentSessionId:
            claimed.piSessionId ?? `proactive-${claimed.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${claimed.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();

    expect((await runs.readBillingStatus(actor)).credits).toBe(
      balanceBeforeProactive,
    );

    // The zero-price fallback also preserves the balance but loses usage at compaction.
    mockNow(Date.parse("2020-01-06T07:00:00Z"));
    const compacted = await accept(
      compactApi.compact({
        headers: { authorization: `Bearer ${env("CRON_SECRET")}` },
      }),
      [200],
    );
    expect(compacted.body.billingErrorRowsDeleted).toBe(0);
    expect(compacted.body.hourlyRowsInserted).toBeGreaterThanOrEqual(
      categories.length,
    );
  },
);
