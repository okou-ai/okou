import { randomUUID } from "node:crypto";
import { HttpResponse } from "msw";
import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import { cronExecuteWorkflowAutomationsContract } from "@okouai/api-contracts/contracts/cron";
import {
  workflowAutomationsContract,
  type WorkflowSchedule,
} from "@okouai/api-contracts/contracts/workflows";
import {
  afterEach,
  beforeEach,
  describe,
  expect,
  it,
  onTestFinished,
  test,
} from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { createDeferredPromise } from "../../utils";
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

async function setupSchedule(
  startIso: string,
  schedule: WorkflowSchedule,
  periodEndUnix?: number,
) {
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
    periodEndUnix,
  });
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const group = await runs.configureRunnerGroup();
  const workflowId = await workflows.createWorkflow(actor, {
    name: `schedule-credit-${randomUUID()}`,
    visibility: "private",
    instruction: "Summarize the latest changes.",
  });
  const headers = { authorization: "Bearer clerk-session" };
  const automations = app(workflowAutomationsContract);
  const { body: automation } = await accept(
    automations.create({
      headers,
      params: { workflowId },
      body: { schedule },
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
      automations.delete({ headers, params: { id: automation.id } }),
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

  const read = () => {
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    return accept(
      automations.get({ headers, params: { id: automation.id } }),
      [200],
    );
  };

  async function nextExecution() {
    const { runId, sandboxToken } = await runs.nextReceivedExecution(group);
    dispatchedRunId = runId;
    return {
      runId,
      sandboxToken,
      async cancel() {
        await runs.requestCancelRun(actor, runId, [200]);
        dispatchedRunId = null;
      },
    };
  }
  return {
    actor,
    runs,
    group,
    workflows,
    customerId,
    subscriptionId,
    automation,
    runNow() {
      return accept(
        automations.run({ headers, params: { id: automation.id } }),
        [201],
      );
    },
    tick,
    read,
    nextExecution,
  };
}

async function startLoopAfterFunding(options: {
  readonly funding: "organization renewal" | "member bonus";
  readonly startIso: string;
  readonly dueIso: string;
}) {
  const { funding, startIso, dueIso } = options;
  const {
    actor,
    runs,
    group,
    workflows,
    customerId,
    subscriptionId,
    automation: loop,
    tick,
    read,
    nextExecution,
  } = await setupSchedule(startIso, { type: "loop", intervalSeconds: 300 });
  // Let the invoice grant expire without another wallet mutation.
  mockNow(Date.parse(dueIso));
  expect((await tick()).body.executed).toBe(0);
  expect((await tick()).body).toMatchObject({ executed: 0, skipped: 0 });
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
  const { cancel } = await nextExecution();
  return { read, cancel };
}

test(
  "pf-352 (1/2) resumes a loop after renewal and schedules from cancellation of the started Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const dueIso = "2019-05-01T12:00:00.000Z";
    const { read, cancel } = await startLoopAfterFunding({
      funding: "organization renewal",
      startIso: "2019-01-01T12:00:00.000Z",
      dueIso,
    });
    expect((await read()).body).toMatchObject({
      enabled: true,
      lastRunAt: dueIso,
    });

    mockNow(Date.parse("2019-05-01T12:04:00.000Z"));
    await cancel();
    expect((await read()).body).toMatchObject({
      lastOccurrence: {
        triggeredAt: dueIso,
        status: "cancelled",
        started: true,
      },
      lastRunAt: dueIso,
      nextRunAt: "2019-05-01T12:09:00.000Z",
    });
  },
);

test(
  "pf-352 (2/2) holds an unfunded loop until a member bonus funds one occurrence",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const dueIso = "2019-11-01T12:00:00.000Z";
    const { read } = await startLoopAfterFunding({
      funding: "member bonus",
      startIso: "2019-07-01T12:00:00.000Z",
      dueIso,
    });
    expect((await read()).body).toMatchObject({
      enabled: true,
      lastRunAt: dueIso,
    });
  },
);

test(
  "skips unfunded calendar slots with one notice, resumes on schedule and remembers the actual run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const {
      actor,
      runs,
      group,
      workflows,
      customerId,
      subscriptionId,
      tick,
      read,
      nextExecution,
    } = await setupSchedule("2018-01-01T00:00:00.000Z", {
      type: "cron",
      cronExpression: "0 9 * * *",
      timezone: "Asia/Shanghai",
    });
    const first = "2018-05-01T01:00:00.000Z";
    const second = "2018-05-02T01:00:00.000Z";
    const third = "2018-05-03T01:00:00.000Z";
    mockNow(Date.parse(first));
    await Promise.all([tick(), tick()]);
    const { body: skipped } = await read();
    expect(skipped).toMatchObject({
      enabled: true,
      lastRunAt: null,
      nextRunAt: second,
      lastOccurrence: { triggeredAt: first, status: "insufficient_credits" },
    });
    const threadId = skipped.chatThreadId;
    if (!threadId) {
      throw new Error("Expected the schedule's destination thread");
    }
    mockNow(Date.parse(second));
    await tick();
    expect((await read()).body).toMatchObject({
      enabled: true,
      lastRunAt: null,
      nextRunAt: third,
      lastOccurrence: { triggeredAt: second, status: "insufficient_credits" },
    });
    const events = await workflows.readThreadEvents(threadId);
    expect(
      events.filter((event) => {
        return (
          event.eventType === "input.prompt" ||
          event.eventType === "input.automation"
        );
      }),
    ).toHaveLength(0);
    expect(
      events.filter((event) => {
        return event.eventType === "output.error";
      }),
    ).toMatchObject([{ error: "insufficient_credits" }]);
    await runs.grantProEntitlement(actor, {
      stripeTransport: "http",
      customerId,
      subscriptionId,
    });
    mockNow(Date.parse(third) - 1000);
    await tick();
    expect((await read()).body).toMatchObject({
      lastRunAt: null,
      nextRunAt: third,
    });
    mockNow(Date.parse(third));
    await runs.registerDirectRunner(group);
    await tick();
    const execution = await nextExecution();
    expect((await read()).body).toMatchObject({
      lastRunAt: third,
      lastOccurrence: { triggeredAt: third, status: "running" },
    });
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId: execution.runId, exitCode: 0, completion: {} },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    expect((await read()).body).toMatchObject({
      lastRunAt: third,
      lastOccurrence: { triggeredAt: third, status: "completed" },
    });
    const expired = "2018-09-01T01:00:00.000Z";
    mockNow(Date.parse(expired));
    await tick();
    expect((await read()).body).toMatchObject({
      enabled: true,
      lastRunAt: third,
      lastOccurrence: { triggeredAt: expired, status: "insufficient_credits" },
    });
    expect(
      (await workflows.readThreadEvents(threadId)).filter((event) => {
        return event.eventType === "output.error";
      }),
    ).toHaveLength(2);
  },
);

test(
  "does not count a queued cron as a launch or repeat the credit rejection when it drains",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const requestedAt = "2017-01-01T00:59:50.000Z";
    // A replacement prompt is ordered one millisecond after its queued input.
    const startedAt = "2017-01-01T00:59:50.001Z";
    const triggeredAt = "2017-01-01T01:00:00.000Z";
    const { runs, group, workflows, runNow, read, tick, nextExecution } =
      await setupSchedule(
        requestedAt,
        {
          type: "cron",
          cronExpression: "0 9 * * *",
          timezone: "Asia/Shanghai",
        },
        // Invoice credits expire one calendar month after the subscription period.
        Date.parse("2016-12-01T01:00:05.000Z") / 1000,
      );
    await runs.registerDirectRunner(group);
    const { body: manual } = await runNow();
    const execution = await nextExecution();
    mockNow(Date.parse(triggeredAt));
    await tick();
    expect((await read()).body).toMatchObject({
      lastRunAt: startedAt,
      lastOccurrence: { triggeredAt, status: "queued" },
    });
    mockNow(Date.parse("2017-01-01T01:00:10.000Z"));
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId: execution.runId, exitCode: 0, completion: {} },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    expect((await read()).body).toMatchObject({
      lastRunAt: startedAt,
      lastOccurrence: { triggeredAt, status: "insufficient_credits" },
    });
    const next = "2017-01-02T01:00:00.000Z";
    mockNow(Date.parse(next));
    await tick();
    expect((await read()).body).toMatchObject({
      lastRunAt: startedAt,
      lastOccurrence: { triggeredAt: next, status: "insufficient_credits" },
    });
    expect(
      (await workflows.readThreadEvents(manual.chatThreadId)).filter(
        (event) => {
          return event.eventType === "output.error";
        },
      ),
    ).toHaveLength(1);
  },
);

test(
  "preserves the actual launch time and distinguishes a failed run from a skipped slot",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { runs, group, read, tick, nextExecution } = await setupSchedule(
      "2016-01-01T00:59:50.000Z",
      {
        type: "cron",
        cronExpression: "0 9 * * *",
        timezone: "Asia/Shanghai",
      },
    );
    const triggeredAt = "2016-01-01T01:00:00.000Z";
    mockNow(Date.parse(triggeredAt));
    await runs.registerDirectRunner(group);
    await tick();
    const execution = await nextExecution();
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId: execution.runId, exitCode: 1, error: "Automation step failed" },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    expect((await read()).body).toMatchObject({
      lastRunAt: triggeredAt,
      lastOccurrence: { triggeredAt, status: "failed" },
      nextRunAt: "2016-01-02T01:00:00.000Z",
    });
  },
);

test("a one-time schedule with expired credits records a single rejection", async () => {
  const atTime = "2017-01-01T01:00:10.000Z";
  const { read, tick, workflows } = await setupSchedule(
    "2017-01-01T00:59:50.000Z",
    { type: "once", atTime, timezone: "UTC" },
    Date.parse("2016-12-01T01:00:05.000Z") / 1000,
  );
  mockNow(Date.parse(atTime));
  await Promise.all([tick(), tick()]);
  const { body } = await read();
  expect(body).toMatchObject({
    enabled: true,
    lastRunAt: atTime,
    nextRunAt: null,
  });
  if (!body.chatThreadId) {
    throw new Error("Expected a thread for the rejected one-time input");
  }
  const events = await workflows.readThreadEvents(body.chatThreadId);
  const rejections = events.filter((event) => {
    return event.eventType === "input.rejected";
  });
  expect(rejections).toMatchObject([{ error: "insufficient_credits" }]);
});

async function recurringSchedule(schedule: WorkflowSchedule) {
  const start = Date.parse("2019-01-01T12:00:00.000Z");
  mockNow(start);
  // Cleanup needs the scenario clock to authenticate unfinished Runs.
  const owner = await publicChatActor(context, {
    stripeTransport: "http",
    skipPersonalModel: true,
    clockTime: now,
  });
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
  async function createRule(config: WorkflowSchedule) {
    const { body } = await accept(
      client.create({
        headers: session(),
        params: { workflowId },
        body: { schedule: config },
      }),
      [201],
    );
    const params = { id: body.id };
    onTestFinished(async () => {
      await accept(client.delete({ headers: session(), params }), [204, 404]);
    });
    return params;
  }
  const params = await createRule(schedule);
  async function tick(
    runner?: Parameters<typeof runs.registerDirectRunner>[1],
  ) {
    await runs.registerDirectRunner(owner.runnerGroup, runner);
    await accept(
      app(cronExecuteWorkflowAutomationsContract).execute({
        headers: { authorization: "Bearer test-cron-secret" },
      }),
      [200],
    );
  }
  async function nextRun() {
    const execution = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return async (
      outcome: "completed" | "failed" | "cancelled" = "completed",
    ) => {
      const { runId, sandboxToken } = execution;
      if (outcome === "cancelled") {
        await runs.requestCancelRun(actor, runId, [200]);
      }
      return await callbacks.requestAgentComplete(
        outcome === "completed"
          ? { runId, exitCode: 0, completion: {} }
          : {
              runId,
              exitCode: 1,
              error: outcome === "cancelled" ? "Run cancelled" : "Step failed",
            },
        { authorization: `Bearer ${sandboxToken}` },
        [200],
      );
    };
  }
  function queueManual(id = params.id) {
    return accept(client.run({ headers: session(), params: { id } }), [201]);
  }
  async function startManual(id = params.id) {
    const response = await queueManual(id);
    const finish = await nextRun();
    return { threadId: response.body.chatThreadId, finish };
  }
  function events(threadId: string) {
    session();
    return workflows.readThreadEvents(threadId);
  }
  function update(replacement: WorkflowSchedule) {
    return client.update({
      headers: session(),
      params,
      body: { schedule: replacement },
    });
  }
  function requestEnable() {
    return client.enable({ headers: session(), params });
  }
  return {
    tick,
    nextRun,
    startManual,
    update,
    requestEnable,
    registerRunner() {
      return runs.registerDirectRunner(owner.runnerGroup);
    },
    at(minute: number) {
      mockNow(start + minute * 60_000);
    },
    async read() {
      return (await accept(client.get({ headers: session(), params }), [200]))
        .body;
    },
    async enable() {
      return (await accept(requestEnable(), [200])).body;
    },
    async disable() {
      await accept(client.disable({ headers: session(), params }), [200]);
    },
    async edit(replacement: WorkflowSchedule) {
      return (await accept(update(replacement), [200])).body;
    },
    async startSibling() {
      const sibling = await createRule({
        type: "cron",
        cronExpression: "0 0 * * *",
        timezone: "UTC",
      });
      return startManual(sibling.id);
    },
    queueManual,
    events,
    async pending(threadId: string) {
      const queuedEvents = await events(threadId);
      const revoked = revokedChatEventIds(queuedEvents);
      const queued = queuedEvents.find((event) => {
        return event.eventType === "input.automation" && !revoked.has(event.id);
      });
      if (!queued) {
        throw new Error("Expected a scheduled input behind the active Run");
      }
      return {
        id: queued.id,
        skip: async () => {
          await owner.requestSendEvent(
            actor,
            { threadId, revokesEventId: queued.id },
            [201],
          );
        },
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

const once = {
  type: "once",
  atTime: "2019-01-01T12:05:00.000Z",
  timezone: "UTC",
} as const;
const newTime = "2019-01-01T12:30:00.000Z";
const laterOnce = { ...once, atTime: newTime } as const;
const laterCron = { ...cron, cronExpression: "30 * * * *" } as const;
const laterLoop = { ...loop, intervalSeconds: 1500 } as const;

test.each([
  { original: once, replacement: laterOnce },
  { original: cron, replacement: laterOnce },
  { original: loop, replacement: laterOnce },
  { original: once, replacement: laterCron },
  { original: cron, replacement: laterCron },
  { original: loop, replacement: laterCron },
  { original: once, replacement: laterLoop },
  { original: cron, replacement: laterLoop },
  { original: loop, replacement: laterLoop },
])(
  "replacing queued $original.type with $replacement.type runs only the new time",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ original, replacement }) => {
    const scene = await recurringSchedule(original);
    const active = await scene.startSibling();
    scene.at(5);
    await scene.tick();
    const queued = await scene.pending(active.threadId);
    scene.at(6);
    // A queued first cron has no prior start to anchor a new loop.
    const nextRunAt =
      original.type === "cron" && replacement.type === "loop"
        ? "2019-01-01T12:06:00.000Z"
        : newTime;
    expect((await scene.edit(replacement)).nextRunAt).toBe(nextRunAt);
    await expect(scene.events(active.threadId)).resolves.toContainEqual(
      expect.objectContaining({
        eventType: "control.revoke",
        revokesEventId: queued.id,
      }),
    );
    scene.at(7);
    await active.finish();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      nextRunAt,
    });
    scene.at(30);
    await scene.tick();
    const finish = await scene.nextRun();
    await finish();
    const prompts = (await scene.events(active.threadId)).filter((event) => {
      return event.eventType === "input.prompt";
    });
    expect(prompts).toHaveLength(2);
    await expect(scene.read()).resolves.toMatchObject({
      enabled: replacement.type !== "once",
      nextRunAt:
        replacement.type === "cron"
          ? "2019-01-01T13:30:00.000Z"
          : replacement.type === "loop"
            ? "2019-01-01T12:55:00.000Z"
            : null,
    });
  },
);

test.each([
  { original: once, replacement: laterOnce },
  { original: cron, replacement: laterCron },
])(
  "editing a $original.type schedule preserves a queued manual run without consuming the new time",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ original, replacement }) => {
    const scene = await recurringSchedule(original);
    const active = await scene.startSibling();
    scene.at(1);
    await scene.queueManual();
    const manualInput = await scene.pending(active.threadId);
    scene.at(5);
    await scene.tick();
    scene.at(6);
    await scene.edit(replacement);
    await active.finish();
    const manual = await scene.nextRun();
    scene.at(31);
    await manual();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      nextRunAt: newTime,
    });
    const prompts = (await scene.events(active.threadId)).filter((event) => {
      return event.eventType === "input.prompt";
    });
    expect(prompts).toHaveLength(2);
    expect(prompts[1]).toMatchObject({ revokesEventId: manualInput.id });
  },
);

test.each([
  {
    action: "edit in the same millisecond",
    minute: 1,
    schedule: laterOnce,
    enabled: true,
  },
  { action: "resave the same time", minute: 2, schedule: once, enabled: false },
])(
  "a queued manual run consumes only the original one-time schedule after $action",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async ({ minute, schedule, enabled }) => {
    const scene = await recurringSchedule(once);
    const active = await scene.startSibling();
    scene.at(1);
    await scene.queueManual();
    scene.at(minute);
    await scene.edit(schedule);
    await active.finish();
    const finish = await scene.nextRun();
    await finish();
    await expect(scene.read()).resolves.toMatchObject({
      enabled,
      nextRunAt: schedule.atTime,
    });
  },
);

test(
  "a failed manual run cannot postpone the loop saved after it started",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(cron);
    const manual = await scene.startManual();
    scene.at(1);
    const edited = await scene.edit(loop);
    expect(edited.nextRunAt).toBe("2019-01-01T12:05:00.000Z");
    scene.at(4);
    await manual.finish("failed");
    expect((await scene.read()).nextRunAt).toBe(edited.nextRunAt);
    scene.at(5);
    await scene.tick();
    const finish = await scene.nextRun();
    await finish();
    expect((await scene.read()).nextRunAt).toBe("2019-01-01T12:10:00.000Z");
  },
);

test(
  "restoring the original cron while a manual run is active preserves the reselected time",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(cron);
    const manual = await scene.startManual();
    scene.at(1);
    await scene.edit(laterCron);
    scene.at(2);
    const restored = await scene.edit(cron);
    expect(restored.nextRunAt).toBe("2019-01-01T12:05:00.000Z");
    scene.at(6);
    await manual.finish();
    expect((await scene.read()).nextRunAt).toBe(restored.nextRunAt);
  },
);

test.each([cron, loop])(
  "three queued manual failures pause an unchanged $type even as earlier runs advance it",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async (schedule) => {
    const scene = await recurringSchedule(schedule);
    const first = await scene.startManual();
    scene.at(1);
    await scene.queueManual();
    scene.at(2);
    await scene.queueManual();
    scene.at(6);
    await scene.registerRunner();
    await first.finish("failed");
    const second = await scene.nextRun();
    scene.at(7);
    await scene.registerRunner();
    await second("failed");
    const third = await scene.nextRun();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      nextRunAt:
        schedule.type === "loop"
          ? "2019-01-01T12:12:00.000Z"
          : "2019-01-01T12:10:00.000Z",
    });
    scene.at(8);
    await third("failed");
    await expect(scene.read()).resolves.toMatchObject({
      enabled: false,
      nextRunAt: null,
    });
  },
);

test(
  "a paused one-time schedule needs a future time before it can be enabled again",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(once);
    const active = await scene.startSibling();
    scene.at(5);
    await scene.tick();
    const queued = await scene.pending(active.threadId);
    await scene.disable();
    const rejected = await accept(scene.requestEnable(), [409]);
    expect(rejected.body.error.message).toContain("future time");
    await expect(scene.read()).resolves.toMatchObject({
      enabled: false,
      nextRunAt: null,
    });
    await active.finish();
    const finish = await scene.nextRun();
    await finish();
    scene.at(6);
    await scene.tick();
    const prompts = (await scene.events(active.threadId)).filter((event) => {
      return event.eventType === "input.prompt";
    });
    expect(prompts).toHaveLength(2);
    expect(prompts[1]).toMatchObject({ revokesEventId: queued.id });
    await scene.edit(laterOnce);
    await expect(scene.enable()).resolves.toMatchObject({
      enabled: true,
      nextRunAt: newTime,
    });
  },
);

test(
  "a one-time launch already claimed by the Runner conflicts with a schedule edit",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(once);
    const arrived = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    scene.at(5);
    const launching = scene.tick({
      reply: async (envelope) => {
        arrived.resolve();
        await release.promise;
        return HttpResponse.json({
          runnerId: envelope.runnerId,
          heartbeatGeneration: envelope.heartbeatGeneration,
          runId: envelope.executionContext.runId,
          disposition: "accepted",
        });
      },
    });
    await arrived.promise;
    await accept(scene.update(laterCron), [409]);
    release.resolve();
    await launching;
    const finish = await scene.nextRun();
    await finish();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: false,
      nextRunAt: null,
      schedule: once,
    });
  },
);

test(
  "stopping a scheduled run preserves the two failures before it",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(cron);
    for (const minute of [5, 10, 15]) {
      scene.at(minute);
      await scene.tick();
      const finish = await scene.nextRun();
      await finish(minute === 15 ? "cancelled" : "failed");
    }
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      lastOccurrence: { status: "cancelled" },
      nextRunAt: "2019-01-01T12:20:00.000Z",
    });

    scene.at(20);
    await scene.tick();
    const finish = await scene.nextRun();
    expect((await scene.edit(cron)).nextRunAt).toBeNull();
    await finish("failed");
    await expect(scene.read()).resolves.toMatchObject({
      enabled: false,
      lastOccurrence: { status: "failed" },
      nextRunAt: null,
    });
  },
);

test(
  "a manual success on a resaved loop clears the failure count and preserves the scheduled outcome",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    for (const minute of [5, 10]) {
      scene.at(minute);
      await scene.tick();
      const finish = await scene.nextRun();
      await finish("failed");
    }

    scene.at(12);
    const manual = await scene.startManual();
    scene.at(13);
    await scene.edit(loop);
    scene.at(15);
    await expect(manual.finish()).resolves.toMatchObject({
      body: { success: true, status: "completed" },
    });
    await expect(scene.read()).resolves.toMatchObject({
      lastOccurrence: {
        triggeredAt: "2019-01-01T12:10:00.000Z",
        status: "failed",
        started: true,
      },
      lastRunAt: "2019-01-01T12:12:00.000Z",
      nextRunAt: "2019-01-01T12:20:00.000Z",
    });

    scene.at(20);
    await scene.tick();
    const finish = await scene.nextRun();
    await finish("failed");
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      nextRunAt: "2019-01-01T12:25:00.000Z",
    });
  },
);

test(
  "stopping a manual run keeps the next loop occurrence at its original time",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    const nextRunAt = "2019-01-01T12:00:00.000Z";
    expect((await scene.read()).nextRunAt).toBe(nextRunAt);

    scene.at(1);
    const manual = await scene.startManual();
    scene.at(2);
    await manual.finish("cancelled");
    await expect(scene.read()).resolves.toMatchObject({
      enabled: true,
      lastRunAt: "2019-01-01T12:01:00.000Z",
      nextRunAt,
    });
  },
);

describe.each([
  { schedule: loop, next: "2019-01-01T12:11:00.000Z" },
  { schedule: cron, next: "2019-01-01T12:10:00.000Z" },
])("skipping the queued $schedule.type occurrence", ({ schedule, next }) => {
  let scene: Awaited<ReturnType<typeof recurringSchedule>>;
  let active: Awaited<ReturnType<typeof scene.startManual>>;

  beforeEach(async () => {
    scene = await recurringSchedule(schedule);
    active = await scene.startManual();
  });

  it(
    "schedules just one successor",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      scene.at(5);
      await scene.tick();
      const { skip } = await scene.pending(active.threadId);
      scene.at(6);
      await scene.tick();
      // The first cron tick recovers the start from the manual Run's prompt.
      const lastRunAt =
        schedule.type === "cron"
          ? (await scene.events(active.threadId)).find((event) => {
              return event.eventType === "input.prompt";
            })?.createdAt
          : "2019-01-01T12:00:00.000Z";
      expect(lastRunAt).toBeDefined();
      const triggeredAt = "2019-01-01T12:05:00.000Z";
      await expect(scene.read()).resolves.toMatchObject({
        lastRunAt,
        nextRunAt: null,
        lastOccurrence: { triggeredAt, status: "queued" },
      });

      const cancelled = {
        enabled: true,
        lastRunAt,
        lastOccurrence: {
          triggeredAt,
          status: "cancelled",
          ...(schedule.type === "loop" ? { started: false } : {}),
        },
        nextRunAt: next,
      };
      await skip();
      await expect(scene.read()).resolves.toMatchObject(cancelled);
      scene.at(7);
      await skip();
      await expect(scene.read()).resolves.toMatchObject(cancelled);

      scene.at(11);
      await scene.tick();
      // Keep the thread busy for 30 more seconds to distinguish trigger from start.
      scene.at(11.5);
      await expect(active.finish()).resolves.toMatchObject({
        body: { success: true, status: "completed" },
      });
      const finish = await scene.nextRun();
      const queuedAt = "2019-01-01T12:11:00.000Z";
      const startedAt = "2019-01-01T12:11:30.000Z";
      await expect(scene.read()).resolves.toMatchObject({
        lastRunAt: startedAt,
        lastOccurrence: { triggeredAt: queuedAt, status: "running" },
        nextRunAt: null,
      });
      scene.at(12);
      await finish();
      await expect(scene.read()).resolves.toMatchObject({
        enabled: true,
        lastRunAt: startedAt,
        lastOccurrence: { triggeredAt: queuedAt, status: "completed" },
        nextRunAt:
          schedule.type === "loop"
            ? "2019-01-01T12:17:00.000Z"
            : "2019-01-01T12:15:00.000Z",
      });
      const prompts = (await scene.events(active.threadId)).filter((event) => {
        return event.eventType === "input.prompt";
      });
      expect(prompts).toHaveLength(2);
    },
  );
});

test(
  "skipping a queued one-time occurrence ends it without replaying it on enable",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(once);
    const active = await scene.startSibling();
    scene.at(5);
    await scene.tick();
    const queued = await scene.pending(active.threadId);
    await queued.skip();
    await expect(scene.read()).resolves.toMatchObject({
      enabled: false,
      nextRunAt: null,
    });
    await accept(scene.requestEnable(), [409]);
    await active.finish();
    scene.at(6);
    await scene.tick();
    const prompts = (await scene.events(active.threadId)).filter((event) => {
      return event.eventType === "input.prompt";
    });
    expect(prompts).toHaveLength(1);
  },
);

test(
  "a late skip and the following scheduler tick leave a disabled loop stopped",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    const active = await scene.startManual();
    await scene.tick();
    const { skip } = await scene.pending(active.threadId);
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
  "resaving a completed loop keeps its interval measured from completion",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const schedule = { type: "loop", intervalSeconds: 600 } as const;
    const scene = await recurringSchedule(schedule);
    await scene.tick();
    const finish = await scene.nextRun();
    scene.at(8);
    await finish();
    const next = "2019-01-01T12:18:00.000Z";
    expect((await scene.read()).nextRunAt).toBe(next);

    scene.at(9);
    expect((await scene.edit(schedule)).nextRunAt).toBe(next);
    scene.at(10);
    await scene.tick();
    expect((await scene.read()).nextRunAt).toBe(next);
  },
);

test(
  "resaving a queued or running loop keeps the original occurrence and its completion interval",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    const active = await scene.startSibling();
    scene.at(5);
    await scene.tick();
    const queued = await scene.pending(active.threadId);
    scene.at(6);
    const triggeredAt = "2019-01-01T12:05:00.000Z";
    await expect(scene.edit(loop)).resolves.toMatchObject({
      lastRunAt: null,
      lastOccurrence: { triggeredAt, status: "queued", started: false },
      nextRunAt: null,
    });
    expect((await scene.pending(active.threadId)).id).toBe(queued.id);
    await active.finish();
    const finish = await scene.nextRun();
    scene.at(7);
    const lastRunAt = "2019-01-01T12:06:00.000Z";
    await expect(scene.edit(loop)).resolves.toMatchObject({
      lastRunAt,
      lastOccurrence: { triggeredAt, status: "running", started: true },
      nextRunAt: null,
    });
    scene.at(8);
    await finish();
    scene.at(10);
    await scene.tick();
    await expect(scene.read()).resolves.toMatchObject({
      lastRunAt,
      lastOccurrence: { triggeredAt, status: "completed", started: true },
      nextRunAt: "2019-01-01T12:13:00.000Z",
    });
  },
);

test(
  "only the new queued occurrence can advance a loop edited back to its original settings",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    await scene.tick();
    const finishOriginal = await scene.nextRun();
    scene.at(1);
    expect((await scene.edit(laterLoop)).nextRunAt).toBe(
      "2019-01-01T12:25:00.000Z",
    );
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

test(
  "repeated enable preserves an active loop and its interval after completion",
  { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await recurringSchedule(loop);
    await scene.tick();
    const finish = await scene.nextRun();
    scene.at(1);
    const active = await scene.enable();
    scene.at(4);
    await finish();
    expect(active.nextRunAt).toBeNull();
    const next = "2019-01-01T12:09:00.000Z";
    expect((await scene.read()).nextRunAt).toBe(next);
    scene.at(6);
    expect((await scene.enable()).nextRunAt).toBe(next);
    expect((await scene.read()).nextRunAt).toBe(next);
  },
);
