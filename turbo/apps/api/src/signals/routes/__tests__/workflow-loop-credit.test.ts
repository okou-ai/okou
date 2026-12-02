import { randomUUID } from "node:crypto";
import { cronExecuteWorkflowAutomationsContract } from "@okouai/api-contracts/contracts/cron";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { workflowAutomationsContract } from "@okouai/api-contracts/contracts/workflows";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { mockNow } from "../../../lib/time";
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

test.each(["organization renewal", "member bonus"] as const)(
  "holds an unfunded loop until a %s funds one occurrence",
  async (funding) => {
    const app = await setupApp({
      context,
      routes: [
        ...cronExecuteWorkflowAutomationsRoutes,
        ...workflowAutomationsRoutes,
        ...getStartedRoutes,
      ],
      isolatePg: true,
    });
    mockEnv("CRON_SECRET", "loop-credit-test");
    mockNow(new Date("2030-01-01T12:00:00Z"));
    const bdd = createBddApi(context);
    const runs = createRunsApi(context);
    const workflows = createWorkflowsBddApi(context);
    const actor = bdd.user();
    const { customerId, subscriptionId } =
      await runs.grantProEntitlement(actor);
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
    const tick = () => {
      return accept(
        app(cronExecuteWorkflowAutomationsContract).execute({
          headers: { authorization: "Bearer loop-credit-test" },
        }),
        [200],
      );
    };

    // Let the invoice grant expire without another wallet mutation.
    mockNow(new Date("2030-05-01T12:00:00Z"));
    expect((await tick()).body.executed).toBe(0);
    expect((await tick()).body).toMatchObject({ executed: 0, skipped: 0 });
    const read = () => {
      return accept(
        automations.get({ headers, params: { id: loop.id } }),
        [200],
      );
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
          event.eventType === "input.prompt" ||
          event.eventType === "output.error"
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
    expect((await read()).body).toMatchObject({
      enabled: true,
      lastRunAt: "2030-05-01T12:00:00.000Z",
    });
  },
);
