import { taskProgress } from "./helpers/get-started-progress";

import { randomUUID } from "node:crypto";
import { workflowsDetailContract } from "@okouai/api-contracts/contracts/workflows";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { workflowsRoutes } from "../workflows";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createMiscRoutesApi } from "./helpers/api-bdd-misc";
import { createPublicAutomationRunApi } from "./helpers/public-automation-run";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const workflows = createWorkflowsBddApi(context);
const runs = createRunsApi(context);
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const mocks = createRouteMocks(context);

async function invoke(actor: ApiTestUser, workflowId: string) {
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  const sent = await accept(
    setupApp({ context, routes: workflowsRoutes })(workflowsDetailContract).run(
      {
        headers: { authorization: "Bearer clerk-session" },
        params: { workflowId },
      },
    ),
    [200],
  );
  await flushWaitUntilForTest();
  const { events } = await chat.listThreadEvents(actor, sent.body.chatThreadId);
  const launched = events
    .filter((event) => {
      return event.eventType === "input.prompt" && event.runId;
    })
    .at(-1);
  if (!launched?.runId) {
    throw new Error("Expected a public Workflow Run");
  }
  return { runId: launched.runId, chatThreadId: sent.body.chatThreadId };
}

test("retains the creator separately from the executor and the complete lineage after Workflow deletion", async () => {
  const { actor } = await workflows.setupWorkflowOrg({
    tier: "team",
  });
  installWorkflowVolumeS3Fixture(context);
  const workflowId = await workflows.createWorkflow(actor, {
    name: `source-${randomUUID().slice(0, 8)}`,
    instruction: "Private instruction must not enter source events",
  });
  const executor = bdd.user({ orgId: actor.orgId, orgRole: "org:member" });
  await bdd.completeOnboarding(executor);
  await runs.ensurePersonalSubscriptionModel(executor, {
    model: "claude-fable-5-1",
  });
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const runnerGroup = await runs.configureRunnerGroup();
  const launched = await invoke(executor, workflowId);
  await runs.heartbeatRunner(runnerGroup);
  const execution = await runs.executionInput(launched.runId);
  const complete = {
    runId: launched.runId,
    exitCode: 0,
    completion: {
      cliAgentType: execution.cliAgentType,
      cliAgentSessionId: `workflow-${launched.runId}`,
      cliAgentSessionHistoryDisposition: "native_only" as const,
    },
  };
  const callbacks = createWebhookCallbackApi(context);
  const authorization = { authorization: `Bearer ${execution.sandboxToken}` };
  await callbacks.requestAgentComplete(complete, authorization, [200]);
  await callbacks.requestAgentComplete(complete, authorization, [200]);
  await flushWaitUntilForTest();
  await expect(runs.readRun(executor, launched.runId)).resolves.toMatchObject({
    status: "completed",
  });
  await createMiscRoutesApi(context).deleteWorkflow(actor, workflowId, [204]);
  await flushWaitUntilForTest();
  await expect(taskProgress(context, actor, "workflow")).resolves.toMatchObject(
    {
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
      pendingCount: 0,
    },
  );
  await expect(
    taskProgress(context, executor, "workflow"),
  ).resolves.toMatchObject({
    completedCount: 0,
    earnedCredits: 0,
  });
});

test("records event automation provenance but never certifies a failed Run or an ordinary Run that mounts a Workflow", async () => {
  const { actor } = await workflows.setupWorkflowOrg({
    tier: "team",
  });
  installWorkflowVolumeS3Fixture(context);
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const group = await runs.configureRunnerGroup();
  const automated = await workflows.startEventAutomationRun(actor);
  const completion = createPublicAutomationRunApi(context);
  await completion.complete(actor, automated.runId, group, { exitCode: 1 });
  const ordinary = await runs.createThreadRun(actor, {
    prompt: "An ordinary chat with available Workflows",
  });
  await completion.complete(actor, ordinary.runId, group, {});
  await flushWaitUntilForTest();
  await expect(taskProgress(context, actor, "workflow")).resolves.toMatchObject(
    {
      completedCount: 0,
      pendingCount: 0,
      earnedCredits: 0,
    },
  );
});

test("records a successful automation Run for the Workflow creator", async () => {
  const { actor } = await workflows.setupWorkflowOrg({ tier: "team" });
  installWorkflowVolumeS3Fixture(context);
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  const group = await runs.configureRunnerGroup();
  const automated = await workflows.startEventAutomationRun(actor);
  await createPublicAutomationRunApi(context).complete(
    actor,
    automated.runId,
    group,
    {},
  );
  await flushWaitUntilForTest();
  await expect(taskProgress(context, actor, "workflow")).resolves.toMatchObject(
    {
      completedCount: 1,
      pendingCount: 0,
      earnedCredits: 0,
    },
  );
});
