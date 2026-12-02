import { randomUUID } from "node:crypto";
import { cronExecuteWorkflowAutomationsContract } from "@okouai/api-contracts/contracts/cron";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { workflowAutomationsContract } from "@okouai/api-contracts/contracts/workflows";
import { afterEach, expect, onTestFinished, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { clearMockNow, mockNow } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronExecuteWorkflowAutomationsRoutes } from "../cron-execute-workflow-automations";
import { getStartedRoutes } from "../get-started";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { marketingCheckinCampaign } from "./helpers/marketing-reward-consumer";
import { createRouteMocks } from "./helpers/route-test";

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
      ...getStartedRoutes,
    ],
  });
  mockEnv("CRON_SECRET", "loop-credit-test");
  mockNow(Date.parse(startIso));
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const workflows = createWorkflowsBddApi(context);
  const actor = bdd.user();
  const { customerId, subscriptionId } = await runs.grantProEntitlement(actor);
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
      await runs.requestCancelRun(actor, dispatchedRunId, [200, 400]);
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
    await runs.grantProEntitlement(actor, { customerId, subscriptionId });
  } else {
    marketingCheckinCampaign(context);
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    await accept(app(getStartedContract).checkin({ headers }), [200]);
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
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
