import { taskProgress } from "./helpers/get-started-progress";
import { cronProcessMarketingRewardJobsContract } from "@okouai/api-contracts/contracts/cron";
import { cronProcessMarketingRewardJobsRoutes } from "../cron-process-marketing-reward-jobs";
import { mockNow, now } from "../../../lib/time";

import { createHash, randomUUID } from "node:crypto";
import { workflowsDetailContract } from "@okouai/api-contracts/contracts/workflows";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import {
  marketingRewardSourceEventSchema,
  type MarketingRewardSourceEvent,
} from "../../../lib/marketing-reward-events";
import { server } from "../../../mocks/server";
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

function captureAtom(failFirst = false) {
  const origin = "https://atom-workflows.example.test";
  const secret = "atom-only-workflow-service-secret-123456789";
  mockEnv("ATOM_WORKFLOW_EVENTS_ORIGIN", origin);
  mockEnv("ATOM_WORKFLOW_EVENTS_SECRET", secret);
  const events: MarketingRewardSourceEvent[] = [];
  server.use(
    http.post(`${origin}/api/internal/workflow-events`, async ({ request }) => {
      expect(request.headers.get("authorization")).toBe(`Bearer ${secret}`);
      const event = marketingRewardSourceEventSchema.parse(
        await request.json(),
      );
      events.push(event);
      return HttpResponse.json({
        version: 1,
        environment: event.environment,
        eventId: event.id,
        hash:
          failFirst && events.length === 1
            ? "0".repeat(64)
            : createHash("sha256").update(JSON.stringify(event)).digest("hex"),
        receivedAt: "2026-11-17T03:00:00.000Z",
      });
    }),
  );
  return events;
}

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
  // The retry cron drains due jobs for every organization.
  const cronApp = await setupApp({
    context,
    routes: cronProcessMarketingRewardJobsRoutes,
    isolatePg: true,
  });
  const atom = captureAtom(true);
  // Keep retry availability earlier than the database clock.
  mockNow(now() - 5 * 60_000);
  mockEnv("CRON_SECRET", "workflow-cron-test-secret");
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
  const cron = cronApp(cronProcessMarketingRewardJobsContract);
  await accept(
    cron.process({
      headers: { authorization: "Bearer workflow-cron-test-secret" },
    }),
    [200],
  );
  expect(atom.at(-1)).toMatchObject({
    type: "workflow.run-completed",
    runId: launched.runId,
    creatorUserId: actor.userId,
    userId: executor.userId,
  });
});

test("records event automation provenance but never certifies a failed Run or an ordinary Run that mounts a Workflow", async () => {
  const atom = captureAtom();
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
  expect(atom).toStrictEqual([]);
  await expect(taskProgress(context, actor, "workflow")).resolves.toMatchObject(
    {
      completedCount: 0,
      pendingCount: 0,
      earnedCredits: 0,
    },
  );
});

test("delivers a successful automation Run to Atom with Marketing delivery disabled", async () => {
  const atom = captureAtom();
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
  expect(atom).toStrictEqual([
    expect.objectContaining({
      type: "workflow.run-completed",
      runId: automated.runId,
      userId: actor.userId,
    }),
  ]);
});
