import { randomUUID } from "node:crypto";
import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import { cronExecuteWorkflowAutomationsContract } from "@okouai/api-contracts/contracts/cron";
import {
  workflowAutomationsContract,
  type WorkflowSchedule,
} from "@okouai/api-contracts/contracts/workflows";
import { afterEach, expect, onTestFinished, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronExecuteWorkflowAutomationsRoutes } from "../cron-execute-workflow-automations";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { postTaskInvoicePaid } from "./helpers/stripe-billing-webhook";

const context = testContext();

afterEach(() => {
  clearMockNow();
});

async function verifyUnfundedLoopHeldUntilFunded(options: {
  readonly funding: "organization renewal" | "member bonus";
  readonly startIso: string;
  readonly dueIso: string;
}) {
  const { funding, startIso, dueIso } = options;
  const app = setupApp({
    context,
    routes: [
      ...cronExecuteWorkflowAutomationsRoutes,
      ...workflowAutomationsRoutes,
    ],
  });
  mockEnv("CRON_SECRET", "loop-credit-test");
  mockNow(Date.parse(startIso));
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const workflows = createWorkflowsBddApi(context);
  const actor = bdd.user();
  const { customerId, subscriptionId } = await runs.grantProEntitlement(actor, {
    stripeTransport: "http",
  });
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const group = await runs.configureRunnerGroup();
  const workflowId = await workflows.createWorkflow(actor, {
    name: `loop-credit-${randomUUID()}`,
    visibility: "private",
    instruction: "Summarize the latest changes.",
  });
  const headers = { authorization: "Bearer clerk-session" };
  const automations = app(workflowAutomationsContract);
  const { body: loop } = await accept(
    automations.create({
      headers,
      params: { workflowId },
      body: { schedule: { type: "loop", intervalSeconds: 300 } },
    }),
    [201],
  );

  let dispatchedRunId: string | null = null;
  onTestFinished(async () => {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    await accept(
      automations.delete({ headers, params: { id: loop.id } }),
      [204, 404],
    );
    if (dispatchedRunId) {
      await runs.requestCancelRun(actor, dispatchedRunId, [200, 404]);
    }
  });

  const tick = () => {
    return accept(
      app(cronExecuteWorkflowAutomationsContract).execute({
        headers: { authorization: "Bearer loop-credit-test" },
      }),
      [200],
    );
  };

  // Let the invoice grant expire without another wallet mutation.
  mockNow(Date.parse(dueIso));
  expect((await tick()).body.executed).toBe(0);
  expect((await tick()).body).toMatchObject({ executed: 0, skipped: 0 });
  const read = () => {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return accept(automations.get({ headers, params: { id: loop.id } }), [200]);
  };
  const { body: held } = await read();
  expect(held).toMatchObject({
    enabled: true,
    lastRunAt: null,
    nextRunAt: loop.nextRunAt,
  });

  if (!held.chatThreadId) {
    throw new Error("Expected the loop's destination thread");
  }
  const events = await workflows.readThreadEvents(held.chatThreadId);
  expect(
    events.filter((event) => {
      return (
        event.eventType === "input.prompt" || event.eventType === "output.error"
      );
    }),
  ).toHaveLength(0);

  if (funding === "organization renewal") {
    await runs.grantProEntitlement(actor, {
      stripeTransport: "http",
      customerId,
      subscriptionId,
    });
  } else {
    if (!actor.orgId) {
      throw new Error("Expected an organization actor");
    }
    await postTaskInvoicePaid(context.signal, {
      orgId: actor.orgId,
      userId: actor.userId,
      customerId,
    });
  }
  await runs.registerDirectRunner(group);
  const [first, second] = await Promise.all([tick(), tick()]);
  expect(first.body.executed + second.body.executed).toBe(1);
  await flushWaitUntilForTest();
  const execution = await runs.nextReceivedExecution(group);
  dispatchedRunId = execution.runId;
  return (await read()).body;
}

test(
  "pf-352 (1/2) holds an unfunded loop until an organization renewal funds one occurrence",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const dueIso = "2019-05-01T12:00:00.000Z";
    await expect(
      verifyUnfundedLoopHeldUntilFunded({
        funding: "organization renewal",
        startIso: "2019-01-01T12:00:00.000Z",
        dueIso,
      }),
    ).resolves.toMatchObject({ enabled: true, lastRunAt: dueIso });
  },
);

test(
  "pf-352 (2/2) holds an unfunded loop until a member bonus funds one occurrence",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const dueIso = "2019-11-01T12:00:00.000Z";
    await expect(
      verifyUnfundedLoopHeldUntilFunded({
        funding: "member bonus",
        startIso: "2019-07-01T12:00:00.000Z",
        dueIso,
      }),
    ).resolves.toMatchObject({ enabled: true, lastRunAt: dueIso });
  },
);

async function recurringSchedule(schedule: WorkflowSchedule) {
  const start = Date.parse("2019-01-01T12:00:00.000Z");
  mockNow(start);
  const owner = await publicChatActor(context);
  const { actor } = owner;
  const workflows = createWorkflowsBddApi(context);
  const runs = createRunsApi(context);
  const callbacks = createWebhookCallbackApi(context);
  const workflowId = await workflows.createWorkflow(actor, {
    name: `schedule-${randomUUID()}`,
    visibility: "private",
    instruction: "Summarize the latest changes.",
  });
  const app = setupApp({
    context,
    routes: [
      ...cronExecuteWorkflowAutomationsRoutes,
      ...workflowAutomationsRoutes,
    ],
  });
  const client = app(workflowAutomationsContract);
  function session() {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return { authorization: "Bearer clerk-session" };
  }
  const created = await accept(
    client.create({
      headers: session(),
      params: { workflowId },
      body: { schedule },
    }),
    [201],
  );
  const params = { id: created.body.id };
  onTestFinished(async () => {
    await accept(client.delete({ headers: session(), params }), [204, 404]);
  });
  async function tick() {
    await runs.registerDirectRunner(owner.runnerGroup);
    await accept(
      app(cronExecuteWorkflowAutomationsContract).execute({
        headers: { authorization: "Bearer test-cron-secret" },
      }),
      [200],
    );
    await flushWaitUntilForTest();
  }
  async function nextRun() {
    const execution = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return async () => {
      await callbacks.requestAgentComplete(
        { runId: execution.runId, exitCode: 0, completion: {} },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
    };
  }
  return {
    tick,
    nextRun,
    at(minute: number) {
      mockNow(start + minute * 60_000);
    },
    async read() {
      return (await accept(client.get({ headers: session(), params }), [200]))
        .body;
    },
    async disable() {
      await accept(client.disable({ headers: session(), params }), [200]);
    },
    async edit(replacement: WorkflowSchedule) {
      return (
        await accept(
          client.update({
            headers: session(),
            params,
            body: { schedule: replacement },
          }),
          [200],
        )
      ).body;
    },
    async startManual() {
      const response = await accept(
        client.run({ headers: session(), params }),
        [201],
      );
      const finish = await nextRun();
      return { threadId: response.body.chatThreadId, finish };
    },
    async pending(threadId: string) {
      session();
      const events = await workflows.readThreadEvents(threadId);
      const revoked = revokedChatEventIds(events);
      const queued = events.find((event) => {
        return event.eventType === "input.automation" && !revoked.has(event.id);
      });
      if (!queued) {
        throw new Error("Expected a scheduled input behind the active Run");
      }
      return async () => {
        await owner.requestSendEvent(
          actor,
          { threadId, revokesEventId: queued.id },
          [201],
        );
      };
    },
  };
}

const loop = { type: "loop", intervalSeconds: 300 } as const;
const cron = {
  type: "cron",
  cronExpression: "*/5 * * * *",
  timezone: "UTC",
} as const;

test.each([
  { schedule: loop, next: "2019-01-01T12:11:00.000Z" },
  { schedule: cron, next: "2019-01-01T12:10:00.000Z" },
])(
  "skipping the queued $schedule.type occurrence schedules just one successor",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ schedule, next }) => {
    const scene = await recurringSchedule(schedule);
    const active = await scene.startManual();
    scene.at(5);
    await scene.tick();
    const skip = await scene.pending(active.threadId);
    scene.at(6);
    await scene.tick();
    expect((await scene.read()).nextRunAt).toBeNull();
    await skip();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      nextRunAt: next,
    });
    scene.at(7);
    await skip();
    expect((await scene.read()).nextRunAt).toBe(next);
    scene.at(11);
    await scene.tick();
    await active.finish();
    const finish = await scene.nextRun();
    expect((await scene.read()).nextRunAt).toBeNull();
    scene.at(12);
    await finish();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      nextRunAt:
        schedule.type === "loop"
          ? "2019-01-01T12:17:00.000Z"
          : "2019-01-01T12:15:00.000Z",
    });
  },
);

test(
  "a late skip and the following scheduler tick leave a disabled loop stopped",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    const active = await scene.startManual();
    await scene.tick();
    const skip = await scene.pending(active.threadId);
    await scene.disable();
    scene.at(1);
    await skip();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: false,
      nextRunAt: null,
    });
    await active.finish();
    scene.at(10);
    await scene.tick();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: false,
      nextRunAt: null,
    });
  },
);

test(
  "an older scheduled Run cannot replace the next occurrence published by an edit",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    await scene.tick();
    const finish = await scene.nextRun();
    scene.at(1);
    await scene.tick();
    expect((await scene.read()).nextRunAt).toBeNull();
    const edited = await scene.edit({ type: "loop", intervalSeconds: 600 });
    expect(edited.nextRunAt).toBe("2019-01-01T12:10:00.000Z");
    scene.at(2);
    await finish();
    expect((await scene.read()).nextRunAt).toBe(edited.nextRunAt);
  },
);

test(
  "only the new queued occurrence can advance a resaved loop with identical settings",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    await scene.tick();
    const finishOriginal = await scene.nextRun();
    scene.at(1);
    const edited = await scene.edit(loop);
    expect(edited.nextRunAt).toBe("2019-01-01T12:05:00.000Z");
    scene.at(5);
    await scene.tick();
    expect((await scene.read()).nextRunAt).toBeNull();
    scene.at(6);
    await finishOriginal();
    const finishReplacement = await scene.nextRun();
    expect((await scene.read()).nextRunAt).toBeNull();
    scene.at(7);
    await finishReplacement();
    expect((await scene.read()).nextRunAt).toBe("2019-01-01T12:12:00.000Z");
  },
);
