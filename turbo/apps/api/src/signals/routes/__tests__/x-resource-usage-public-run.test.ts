import { randomUUID } from "node:crypto";
import { chatThreadUsageContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  runWebhookContract,
  type webhookUsageEventContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { expect, test } from "vitest";
import type { infer as zInfer } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadUsageRoutes } from "../chat-threads-usage";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

type UsageEvent = zInfer<
  (typeof webhookUsageEventContract.send)["body"]
>["events"][number];

const context = testContext();
const callbacks = createWebhookCallbackApi(context);
const MINUTE_MS = 60_000;

type Owner = Awaited<ReturnType<typeof publicChatActor>>;

async function launch(owner: Owner, prompt: string) {
  const run = await owner.sendChatRun(owner.actor, { prompt });
  const execution = await owner.executionInput(run.runId);
  return {
    actor: owner.actor,
    run,
    framework: execution.cliAgentType,
    nativeSessionId: execution.piSessionId ?? `x-usage-${run.runId}`,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

type Scene = Awaited<ReturnType<typeof launch>>;

function resourceId(): string {
  // Each case owns its global X resource identities.
  return BigInt(
    `0x${randomUUID().replaceAll("-", "").slice(0, 24)}`,
  ).toString();
}

function observation(observedAt: number): UsageEvent {
  return {
    protocol: "x-resource-v1",
    idempotencyKey: randomUUID(),
    kind: "connector",
    provider: "x",
    category: "posts.read",
    quantity: 1,
    observedAt: new Date(observedAt).toISOString(),
    resources: [{ id: resourceId(), occurrences: 1 }],
    remainder: [],
  };
}

function report(scene: Scene, observedAt: number) {
  return setupApp({ context, routes: webhooksAgentHealthUsageTelemetryRoutes })(
    runWebhookContract,
  ).usageEvent({
    headers: scene.headers,
    body: { runId: scene.run.runId, events: [observation(observedAt)] },
  });
}

async function complete(scene: Scene) {
  await expect(
    callbacks.requestAgentComplete(
      {
        runId: scene.run.runId,
        exitCode: 0,
        completion: {
          cliAgentType: scene.framework,
          cliAgentSessionId: scene.nativeSessionId,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      scene.headers,
      [200],
    ),
  ).resolves.toMatchObject({ body: { success: true, status: "completed" } });
  await flushWaitUntilForTest();
}

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function settledUsage(scene: Scene) {
  const response = await accept(
    setupApp({ context, routes: chatThreadUsageRoutes })(
      chatThreadUsageContract,
    ).read({
      headers: session(scene.actor),
      params: { id: scene.run.threadId },
      body: { chatEventIds: [scene.run.runId] },
    }),
    [200],
  );
  return response.body.runs;
}

const xConnectorUsage = (runId: string) => {
  return [
    {
      runId,
      usage: expect.objectContaining({
        breakdown: [
          expect.objectContaining({
            kind: "connector",
            providers: [expect.objectContaining({ provider: "x" })],
          }),
        ],
      }),
    },
  ];
};

test("x-resource-usage-001 admits X reads during a Run and within five minutes after it ends", async () => {
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    clockTime: now,
  });
  const base = now();

  mockNow(base - 20 * MINUTE_MS);
  const finished = await launch(owner, "Read the release thread on X");
  mockNow(base - 10 * MINUTE_MS);
  await complete(finished);

  // Reported after the Run ended, observed within five minutes of its end.
  await expect(
    accept(report(finished, base - 6 * MINUTE_MS), [200]),
  ).resolves.toMatchObject({ body: { success: true } });
  // Observed after that window closed.
  await expect(
    accept(report(finished, base - 4 * MINUTE_MS), [400]),
  ).resolves.toMatchObject({
    body: {
      error: expect.objectContaining({
        message: "X resource observation time is outside the admitted window",
      }),
    },
  });

  mockNow(base);
  const running = await launch(owner, "Read the launch replies on X");
  await expect(accept(report(running, base), [200])).resolves.toMatchObject({
    body: { success: true },
  });
  // This completion settles the workspace's pending usage, including the
  // late batch admitted for the finished Run.
  await complete(running);

  await expect(settledUsage(finished)).resolves.toStrictEqual(
    xConnectorUsage(finished.run.runId),
  );
  await expect(settledUsage(running)).resolves.toStrictEqual(
    xConnectorUsage(running.run.runId),
  );
});
