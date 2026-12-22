import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/contracts/get-started";
import { webhookWorkflowAutomationContract } from "@okouai/api-contracts/contracts/webhooks";
import {
  workflowAutomationsContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { computeHmacSignature } from "../../../lib/webhook-signature/hmac";
import { now } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { webhooksWorkflowAutomationsRoutes } from "../webhooks-workflow-automations";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { taskProgress } from "./helpers/get-started-progress";
import { createPublicAutomationRunApi } from "./helpers/public-automation-run";
import { publicChatActor } from "./helpers/public-chat-actor";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const workflows = createWorkflowsBddApi(context);
const details = setupApp({ context, routes: workflowsRoutes })(
  workflowsDetailContract,
);
const automations = setupApp({ context, routes: workflowAutomationsRoutes })(
  workflowAutomationsContract,
);
const webhook = setupApp({
  context,
  routes: webhooksWorkflowAutomationsRoutes,
})(webhookWorkflowAutomationContract);

async function progressNotifications() {
  await flushApiTasksForTest();
  return channelsPublishedTo(context.mocks, GET_STARTED_REWARDS_CHANGED_EVENT);
}

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function launchedInput(actor: ApiTestUser, threadId: string) {
  await flushApiTasksForTest();
  session(actor);
  const events = await workflows.readThreadEvents(threadId);
  const prompt = events.find((event) => {
    return event.eventType === "input.prompt" && event.runId;
  });
  if (!prompt?.runId) {
    throw new Error("Expected a Workflow prompt with its dispatched Run");
  }
  return prompt.runId;
}

async function runWorkflow(actor: ApiTestUser, workflowId: string) {
  const started = await accept(
    details.run({ headers: session(actor), params: { workflowId } }),
    [200],
  );
  const threadId = started.body.chatThreadId;
  const runId = started.body.runId ?? (await launchedInput(actor, threadId));
  return { runId, threadId };
}

async function createEventWorkflow(actor: ApiTestUser) {
  const workflowId = await workflows.createWorkflow(actor, {
    name: `workflow-${randomUUID().slice(0, 8)}`,
    instruction: "Prepare the weekly workspace report.",
  });
  const created = await accept(
    automations.create({
      headers: session(actor),
      params: { workflowId },
      body: { kind: "event", eventType: "webhook-received" },
    }),
    [201],
  );
  const event = created.body;
  if (
    event.kind !== "event" ||
    event.eventType !== "webhook-received" ||
    !event.webhookUrl ||
    !event.webhookSecret ||
    !event.chatThreadId
  ) {
    throw new Error(
      "Expected an authorized link for the Workspace webhook automation",
    );
  }
  const token = new URL(event.webhookUrl).pathname.split("/").at(-1);
  if (!token) {
    throw new Error("Expected an issued Workflow webhook token");
  }
  return {
    workflowId,
    automationId: event.id,
    threadId: event.chatThreadId,
    token,
    secret: event.webhookSecret,
  };
}

async function triggerEvent(
  actor: ApiTestUser,
  event: Awaited<ReturnType<typeof createEventWorkflow>>,
) {
  const body = JSON.stringify({ report: "weekly" });
  const timestamp = Math.floor(now() / 1000);
  const trigger = await accept(
    webhook.post({
      params: { token: event.token },
      body,
      extraHeaders: {
        "Content-Type": "application/json",
        "X-Okou-Timestamp": String(timestamp),
        "X-Okou-Signature": computeHmacSignature(body, event.secret, timestamp),
      },
    }),
    [200],
  );
  expect(trigger.body.success).toBeTruthy();
  return launchedInput(actor, event.threadId);
}

test(
  "get-started-workflows-001 preserves Workflow creator completion progress after Workflow deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { tier: "team" });
    const member = bdd.user({
      orgId: owner.actor.orgId,
      orgRole: "org:member",
    });
    await bdd.completeOnboarding(member);
    await runs.ensurePersonalSubscriptionModel(member);
    const workflowId = await workflows.createWorkflow(owner.actor, {
      name: "member-workflow",
      instruction: "Summarize the private workspace planning notes.",
    });
    const beforeRun = await progressNotifications();
    const { runId, threadId } = await runWorkflow(member, workflowId);
    const execution = await runs.executionInput(runId);
    // Progress is readable immediately. Only the durable consumer should
    // notify the creator, even after all request background work has settled.
    await expect(progressNotifications()).resolves.toStrictEqual(beforeRun);
    await expect(
      taskProgress(context, owner.actor, "workflow"),
    ).resolves.toMatchObject({
      completedCount: 0,
      pendingCount: 1,
    });
    await createPublicAutomationRunApi(context).complete(
      member,
      runId,
      owner.runnerGroup,
    );
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId, exitCode: 0 },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    const deleted = await accept(
      details.delete({ headers: session(owner.actor), params: { workflowId } }),
      [204],
    );
    expect(deleted.status).toBe(204);
    await flushApiTasksForTest();
    await expect(
      runs.readThreadRunOutcome(member, threadId, runId),
    ).resolves.toMatchObject({
      status: "completed",
    });
    await expect(
      taskProgress(context, owner.actor, "workflow"),
    ).resolves.toMatchObject({
      completedCount: 1,
      pendingCount: 0,
    });
    await expect(
      taskProgress(context, member, "workflow"),
    ).resolves.toMatchObject({
      completedCount: 0,
      pendingCount: 0,
    });
  },
);

test(
  "get-started-workflows-002 never completes the Workflow quest for a failed event automation Run and a completed ordinary chat Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { tier: "team" });
    const { actor } = owner;
    const event = await createEventWorkflow(actor);
    const beforeTrigger = await progressNotifications();
    const failedRunId = await triggerEvent(actor, event);
    const failedExecution = await runs.executionInput(failedRunId);
    await expect(progressNotifications()).resolves.toStrictEqual(beforeTrigger);
    await expect(
      taskProgress(context, actor, "workflow"),
    ).resolves.toMatchObject({
      completedCount: 0,
      pendingCount: 1,
    });
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId: failedRunId,
        exitCode: 1,
        error: "Automation step failed",
      },
      { authorization: `Bearer ${failedExecution.sandboxToken}` },
      [200],
    );

    const chatRun = await owner.sendChatRun(actor, {
      prompt: "Summarize today's ordinary chat notes.",
    });
    const chatExecution = await owner.executionInput(chatRun.runId);
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId: chatRun.runId,
        exitCode: 0,
        completion: {},
      },
      { authorization: `Bearer ${chatExecution.sandboxToken}` },
      [200],
    );
    await expect(progressNotifications()).resolves.toStrictEqual(beforeTrigger);
    await expect(
      runs.readThreadRunOutcome(actor, event.threadId, failedRunId),
    ).resolves.toMatchObject({
      status: "failed",
    });
    await expect(
      runs.readThreadRunOutcome(actor, chatRun.threadId, chatRun.runId),
    ).resolves.toMatchObject({
      status: "completed",
    });
    await expect(
      taskProgress(context, actor, "workflow"),
    ).resolves.toMatchObject({
      completedCount: 0,
      pendingCount: 0,
    });
  },
);
