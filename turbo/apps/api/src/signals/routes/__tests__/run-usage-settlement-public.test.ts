import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { randomUUID } from "node:crypto";
import {
  chatThreadByIdContract,
  chatThreadUsageContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { usageMembersContract } from "@okouai/api-contracts/contracts/usage";
import { usageRecordContract } from "@okouai/api-contracts/contracts/usage-record";
import {
  runWebhookContract,
  type webhookUsageEventContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { chatThreadUsageRoutes } from "../chat-threads-usage";
import { usageMembersRoutes } from "../usage-members";
import { usageRecordRoutes } from "../usage-record";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicChatActor } from "./helpers/public-chat-actor";
import { registerPublicDataUsage } from "./helpers/public-data-charge";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const callbacks = createWebhookCallbackApi(context);
const runs = createRunsApi(context);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function startRun(auto = false) {
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    clockTime: now,
  });
  return await launchUsageRun(owner, "Summarize the active release work", auto);
}

async function launchUsageRun(
  owner: Awaited<ReturnType<typeof publicChatActor>>,
  prompt: string,
  auto = false,
) {
  const run = await owner.sendChatRun(owner.actor, {
    prompt,
    ...(auto ? { model: null } : {}),
  });
  const execution = await owner.executionInput(run.runId);
  return {
    owner,
    actor: owner.actor,
    run,
    sandboxToken: execution.sandboxToken,
    framework: execution.cliAgentType,
    nativeSessionId: execution.piSessionId ?? `usage-${run.runId}`,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

type Scene = Awaited<ReturnType<typeof startRun>>;

function usage(scene: Scene, chatEventId = scene.run.runId) {
  return accept(
    setupApp({ context, routes: chatThreadUsageRoutes })(
      chatThreadUsageContract,
    ).read({
      headers: session(scene.actor),
      params: { id: scene.run.threadId },
      body: { chatEventIds: [chatEventId] },
    }),
    [200],
  );
}

function report(
  scene: Scene,
  events: import("zod").infer<
    typeof webhookUsageEventContract.send.body
  >["events"],
) {
  return accept(
    setupApp({ context, routes: webhooksAgentHealthUsageTelemetryRoutes })(
      runWebhookContract,
    ).usageEvent({
      headers: scene.headers,
      body: { runId: scene.run.runId, events },
    }),
    [200],
  );
}

function modelOutput(quantity: number) {
  return {
    kind: "model" as const,
    provider: "gpt-6-astra",
    category: "tokens.output",
    quantity,
    idempotencyKey: randomUUID(),
  };
}

function complete(scene: Scene, lastEventSequence?: number) {
  return callbacks.requestAgentComplete(
    {
      runId: scene.run.runId,
      exitCode: 0,
      ...(lastEventSequence === undefined ? {} : { lastEventSequence }),
      completion: {
        cliAgentType: scene.framework,
        cliAgentSessionId: scene.nativeSessionId,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    scene.headers,
    [200],
  );
}

test(
  "billing-model-reporting-001 settles overlapping duplicate usage and completion exactly once",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await startRun(true);
    await callbacks.requestAgentEvents(
      {
        runId: scene.run.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 0,
            message: { content: [{ type: "text", text: "Two tasks remain." }] },
          },
          { type: "result", sequenceNumber: 1, result: "Two tasks remain." },
        ],
      },
      scene.headers,
      [200],
    );
    const settledAt = new Date(now() + 60_000);
    mockNow(settledAt);
    const events = [modelOutput(1000), modelOutput(2000), modelOutput(7000)];
    const [ended, first, second] = await Promise.all([
      complete(scene, 1),
      report(scene, events),
      report(scene, events),
    ]);
    expect(ended.body).toStrictEqual({ success: true, status: "completed" });
    expect(first.body).toStrictEqual({ success: true });
    expect(second.body).toStrictEqual({ success: true });
    await flushWaitUntilForTest();
    const beforeReplay = await usage(scene);
    expect(beforeReplay.body.runs).toStrictEqual([
      {
        runId: scene.run.runId,
        usage: expect.objectContaining({
          version: 1,
          totalCredits: 10,
          settledAt: settledAt.toISOString(),
          breakdown: [
            expect.objectContaining({
              kind: "model",
              providers: [
                {
                  provider: "@preset/okou-1-0",
                  displayName: "Okou",
                  credits: 10,
                },
              ],
              credits: 10,
            }),
          ],
        }),
      },
    ]);
    expect((await report(scene, events)).body).toStrictEqual({ success: true });
    expect((await usage(scene)).body).toStrictEqual(beforeReplay.body);
  },
);

test(
  "chat-threads.bdd-022 shows settled zero-credit usage only in the Chat that earned it",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const reported = await startRun();
    const provider = "fixture-unpriced-connector";
    await report(reported, [
      {
        kind: "connector",
        provider,
        category: "invocation",
        quantity: 1,
        idempotencyKey: randomUUID(),
      },
    ]);
    await expect(complete(reported)).resolves.toMatchObject({
      body: { success: true, status: "completed" },
    });
    await flushWaitUntilForTest();

    const quiet = await launchUsageRun(
      reported.owner,
      "Finish without emitting usage",
    );
    expect(quiet.run.threadId).not.toBe(reported.run.threadId);
    await expect(complete(quiet)).resolves.toMatchObject({
      body: { success: true, status: "completed" },
    });
    await flushWaitUntilForTest();

    const [settled, noUsage, wrongChat] = await Promise.all([
      usage(reported),
      usage(quiet),
      usage(quiet, reported.run.runId),
    ]);
    expect(settled.body.runs).toStrictEqual([
      {
        runId: reported.run.runId,
        usage: expect.objectContaining({
          version: 1,
          totalCredits: 0,
          breakdown: [
            expect.objectContaining({
              kind: "connector",
              credits: 0,
            }),
          ],
        }),
      },
    ]);
    expect(noUsage.body.runs).toStrictEqual([]);
    expect(wrongChat.body.runs).toStrictEqual([]);
  },
);

test(
  "data-router-004 debits the reported usage once across cancellation and its replay",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await startRun();
    const before = (await runs.readBillingStatus(scene.actor)).credits;
    await registerPublicDataUsage(
      context,
      scene.run.runId,
      scene.sandboxToken,
      3,
    );
    await runs.requestCancelRun(scene.actor, scene.run.runId, [200]);
    await flushWaitUntilForTest();
    expect((await runs.readBillingStatus(scene.actor)).credits).toBe(
      before - 3,
    );
    await runs.requestCancelRun(scene.actor, scene.run.runId, [200]);
    await callbacks.requestAgentComplete(
      { runId: scene.run.runId, exitCode: 137, error: "Run cancelled" },
      scene.headers,
      [200],
    );
    await flushWaitUntilForTest();
    expect((await runs.readBillingStatus(scene.actor)).credits).toBe(
      before - 3,
    );
  },
);

test(
  "billing-model-reporting-004 retains captured providers and settled totals after thread deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await startRun(true);
    expect((await usage(scene)).body.runs).toStrictEqual([]);

    const settledAt = new Date(now() + 60_000);
    mockNow(settledAt);
    await report(scene, [
      modelOutput(10_000),
      {
        kind: "image",
        provider: "gpt-image-1",
        category: "output_image.low.standard",
        quantity: 2,
        idempotencyKey: randomUUID(),
      },
    ]);
    await expect(complete(scene)).resolves.toMatchObject({
      body: { success: true, status: "completed" },
    });
    await flushWaitUntilForTest();

    const usageRecordApi = setupApp({ context, routes: usageRecordRoutes })(
      usageRecordContract,
    );
    const usageMembersApi = setupApp({ context, routes: usageMembersRoutes })(
      usageMembersContract,
    );
    const chatThreadsByIdApi = setupApp({ context, routes: chatThreadRoutes })(
      chatThreadByIdContract,
    );

    const expectedRecordBreakdown = [
      {
        kind: "model",
        credits: 10,
        providers: [
          expect.objectContaining({
            provider: "@preset/okou-1-0",
            credits: 10,
          }),
        ],
      },
      {
        kind: "image",
        credits: 22,
        providers: [
          expect.objectContaining({
            provider: "gpt-image-1",
            credits: 22,
          }),
        ],
      },
    ];
    const expectedThreadBreakdown = [
      expect.objectContaining({
        kind: "image",
        credits: 22,
        providers: [{ provider: "gpt-image-1", credits: 22 }],
      }),
      expect.objectContaining({
        kind: "model",
        credits: 10,
        providers: [
          {
            provider: "@preset/okou-1-0",
            displayName: "Okou",
            credits: 10,
          },
        ],
      }),
    ];

    const recordBefore = (
      await accept(
        usageRecordApi.get({
          headers: session(scene.actor),
          query: { range: "7d", tz: "UTC" },
        }),
        [200],
      )
    ).body;
    expect(recordBefore.totalCredits).toBe(32);
    expect(recordBefore.rows).toStrictEqual([
      expect.objectContaining({
        threadId: scene.run.threadId,
        tokens: 10_000,
        credits: 32,
        breakdown: expectedRecordBreakdown,
      }),
    ]);

    const membersBefore = (
      await accept(
        usageMembersApi.get({
          headers: session(scene.actor),
          query: { range: "7d", tz: "UTC" },
        }),
        [200],
      )
    ).body;
    expect(membersBefore.members).toStrictEqual([
      expect.objectContaining({
        userId: scene.actor.userId,
        outputTokens: 10_000,
        creditsCharged: 32,
        breakdown: expectedRecordBreakdown,
      }),
    ]);

    const threadUsage = (await usage(scene)).body;
    expect(threadUsage.runs).toStrictEqual([
      {
        runId: scene.run.runId,
        usage: expect.objectContaining({
          version: 1,
          totalCredits: 32,
          settledAt: settledAt.toISOString(),
          breakdown: expectedThreadBreakdown,
        }),
      },
    ]);

    expect(context.mocks.ably.publish).toHaveBeenCalledWith(
      `chatThreadUsageChanged:${scene.run.threadId}`,
      null,
    );

    await accept(
      chatThreadsByIdApi.delete({
        headers: session(scene.actor),
        params: { id: scene.run.threadId },
      }),
      [204],
    );

    const recordAfter = (
      await accept(
        usageRecordApi.get({
          headers: session(scene.actor),
          query: { range: "7d", tz: "UTC" },
        }),
        [200],
      )
    ).body;
    expect(recordAfter).toStrictEqual({
      ...recordBefore,
      rows: recordBefore.rows.map((row) => {
        return {
          ...row,
          threadId: null,
          title: "Unavailable thread",
        };
      }),
    });

    const membersAfter = (
      await accept(
        usageMembersApi.get({
          headers: session(scene.actor),
          query: { range: "7d", tz: "UTC" },
        }),
        [200],
      )
    ).body;
    expect(membersAfter).toStrictEqual(membersBefore);

    const cancel = await runs.requestCancelRun(
      scene.actor,
      scene.run.runId,
      [404],
    );
    expect(cancel.body).toMatchObject({
      error: { code: "NOT_FOUND" },
    });
  },
);

test("completion publishes run diagnostics only for the owning thread during the seven day window", async () => {
  const owner = await publicChatActor(context, { clockTime: now });
  owner.ownsFeatureSwitches();
  const { actor } = owner;
  if (!actor.orgId) {
    throw new Error("Expected organization");
  }
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: actor.orgId },
    {
      [FeatureSwitchKey.LiveAgentContext]: true,
      [FeatureSwitchKey.SandboxNode]: true,
    },
  );
  const scene = await launchUsageRun(owner, "Check the release");
  const diagnostics = {
    usage: {
      input: 200,
      cacheRead: 100,
      cacheCreation: 0,
      output: 60,
      requests: 2,
      partial: false,
      timing: {
        generated: 60,
        generationMs: 1500,
        firstTokenMs: 325,
        toolCalls: 1,
      },
    },
  };
  const client = setupApp({ context, routes: chatThreadUsageRoutes })(
    chatThreadUsageContract,
  );
  const read = (id: string) => {
    return accept(
      client.diagnostics({
        params: { id },
        headers: session(scene.actor),
        body: { runIds: [scene.run.runId] },
      }),
      [200],
    );
  };
  await callbacks.requestAgentComplete(
    {
      runId: scene.run.runId,
      exitCode: 0,
      diagnostics,
      completion: {
        cliAgentType: scene.framework,
        cliAgentSessionId: scene.nativeSessionId,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    scene.headers,
    [200],
  );
  expect((await read(scene.run.threadId)).body.runs).toStrictEqual([
    { runId: scene.run.runId, diagnostics },
  ]);
  expect((await read(randomUUID())).body.runs).toStrictEqual([]);
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: actor.orgId },
    { [FeatureSwitchKey.LiveAgentContext]: false },
  );
  await accept(
    client.diagnostics({
      params: { id: scene.run.threadId },
      headers: session(scene.actor),
      body: { runIds: [scene.run.runId] },
    }),
    [404],
  );
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: actor.orgId },
    {
      [FeatureSwitchKey.LiveAgentContext]: true,
      [FeatureSwitchKey.SandboxNode]: true,
    },
  );
  mockNow(now() + 7 * 86_400_000);
  expect((await read(scene.run.threadId)).body.runs).toStrictEqual([]);
});
