import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { billingStatusRoutes } from "../billing-status";
import { createBddApi } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createPublicFirewallFixture } from "./helpers/public-firewall-fixture";

const context = testContext();

test("binds the slide limit to the staff workspace's current Free entitlement", async () => {
  // This scenario changes the entitlement of the shared staff organization.
  await setupApp({ context, routes: billingStatusRoutes, isolatePg: true });
  const fixture = createPublicFirewallFixture(context, {
    orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe",
  });
  const { actor } = fixture;
  await fixture.run(async () => {
    createBddApi(context).acceptStorageWrites();
    const runs = createRunsApi(context);
    const webhooks = createWebhookCallbackApi(context);
    runs.acceptStorageDownloads();
    runs.acceptTelemetryIngest();
    const runnerGroup = await runs.configureRunnerGroup();
    const { subscriptionId } = await fixture.fund(actor, 100_000);

    async function preparePresentation() {
      const run = await runs.createThreadRun(actor, {
        model: null,
        prompt: "Create a 13-slide presentation about the launch.",
      });
      fixture.registerRun(run.runId);
      await runs.heartbeatRunner(runnerGroup);
      const execution = await runs.executionInput(run.runId);
      fixture.registerExecution(run.runId, execution.sandboxToken);
      return { run, execution };
    }

    const paid = await preparePresentation();
    expect(paid.execution.platformEnvironment).not.toHaveProperty(
      "OKOU_FREE_PRESENTATION_SLIDE_LIMIT",
    );
    expect(paid.execution.appendSystemPrompt).not.toContain(
      "okou upgrade pro --presentation-limit",
    );
    await webhooks.requestAgentComplete(
      { runId: paid.run.runId, exitCode: 1 },
      { authorization: `Bearer ${paid.execution.sandboxToken}` },
      [200],
    );
    await webhooks.postStripeEvent(
      {
        id: `evt_${randomUUID()}`,
        type: "customer.subscription.deleted",
        data: { object: { id: subscriptionId, metadata: {} } },
      },
      [200],
    );
    await flushWaitUntilForTest();
    await expect(runs.readBillingStatus(actor)).resolves.toMatchObject({
      tier: "limited-free-1",
      credits: 100_000,
    });

    const free = await preparePresentation();
    expect(free.execution.platformEnvironment).toMatchObject({
      OKOU_FREE_PRESENTATION_SLIDE_LIMIT: "12",
    });
    expect(free.execution.appendSystemPrompt).toContain(
      "A presentation may have at most 12 slides",
    );
    expect(free.execution.appendSystemPrompt).toContain(
      "okou upgrade pro --presentation-limit",
    );
  });
});
