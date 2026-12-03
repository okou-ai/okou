import { webhookWorkflowAutomationContract } from "@okouai/api-contracts/contracts/webhooks";
import {
  workflowAutomationsContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { http, HttpResponse } from "msw";
import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { computeHmacSignature } from "../../../lib/webhook-signature/hmac";
import {
  marketingRewardEventHash,
  marketingRewardSourceEventSchema,
  type MarketingRewardSourceEvent,
} from "../../../lib/marketing-reward-events";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { webhooksWorkflowAutomationsRoutes } from "../webhooks-workflow-automations";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createPublicAutomationRunApi } from "./helpers/public-automation-run";
import { publicChatActor } from "./helpers/public-chat-actor";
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

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function destination(kind: "marketing" | "atom") {
  const origin = `https://${kind}.workflow-delivery.test`;
  const secret = `synthetic-${kind}-workflow-credential-${randomUUID()}`;
  const received: MarketingRewardSourceEvent[] = [];
  if (kind === "atom") {
    mockEnv("ATOM_WORKFLOW_EVENTS_ORIGIN", origin);
    mockEnv("ATOM_WORKFLOW_EVENTS_SECRET", secret);
  } else {
    mockEnv("MARKETING_REWARDS_EVENTS_ORIGIN", origin);
    mockEnv("MARKETING_REWARDS_EVENTS_SECRET", secret);
  }
  const path =
    kind === "atom"
      ? "/api/internal/workflow-events"
      : "/api/internal/marketing/get-started/events";
  server.use(
    http.post(origin + path, async ({ request }) => {
      expect(request.headers.get("authorization")).toBe(`Bearer ${secret}`);
      const fact = marketingRewardSourceEventSchema.parse(await request.json());
      received.push(fact);
      return HttpResponse.json({
        version: 1,
        environment: fact.environment,
        eventId: fact.id,
        hash: marketingRewardEventHash(fact),
        receivedAt: new Date(now()).toISOString(),
      });
    }),
  );
  return received;
}

async function launchedInput(actor: ApiTestUser, threadId: string) {
  await flushWaitUntilForTest();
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
  return started.body.runId ?? launchedInput(actor, started.body.chatThreadId);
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
  "marketing-reward-workflows-001 keeps Workflow creator, executor and completion lineage after deletion",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { tier: "team" });
    const member = bdd.user({
      orgId: owner.actor.orgId,
      orgRole: "org:member",
    });
    await bdd.completeOnboarding(member);
    await runs.ensurePersonalSubscriptionModel(member);
    const marketing = destination("marketing");
    const atom = destination("atom");
    const workflowId = await workflows.createWorkflow(owner.actor, {
      name: "member-workflow",
      instruction: "Summarize the private workspace planning notes.",
    });
    const runId = await runWorkflow(member, workflowId);
    const execution = await runs.executionInput(runId);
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
    await flushWaitUntilForTest();
    await expect(runs.readRun(member, runId)).resolves.toMatchObject({
      status: "completed",
    });
    const queued = marketing[0];
    expect(queued).toMatchObject({
      type: "workflow.input-queued",
      sourceEventId: expect.any(String),
    });
    if (queued?.type !== "workflow.input-queued") {
      throw new Error("Expected the queued Workflow receipt");
    }
    const lineage = {
      version: 4,
      orgId: member.orgId,
      userId: member.userId,
      workflowId,
      creatorUserId: owner.actor.userId,
      sourceEventId: queued.sourceEventId,
    };
    expect(marketing).toMatchObject([
      { ...lineage, type: "workflow.input-queued" },
      { ...lineage, type: "workflow.run-created", runId },
      { ...lineage, type: "workflow.run-completed", runId },
    ]);
    expect(
      new Set(
        marketing.map(({ id }) => {
          return id;
        }),
      ).size,
    ).toBe(3);
    expect(atom).toStrictEqual([marketing[2]]);
  },
);

test(
  "pf-292 delivers a successful Workflow automation completion to Atom without Marketing delivery configured",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("MARKETING_REWARDS_EVENTS_ORIGIN", undefined);
    mockEnv("MARKETING_REWARDS_EVENTS_SECRET", undefined);
    const owner = await publicChatActor(context, { tier: "team" });
    const { actor } = owner;
    const atom = destination("atom");
    const event = await createEventWorkflow(actor);
    const automation = createPublicAutomationRunApi(context);
    const runId = await triggerEvent(actor, event);
    await automation.complete(actor, runId, owner.runnerGroup);
    expect(atom).toMatchObject([
      {
        version: 4,
        type: "workflow.run-completed",
        workflowId: event.workflowId,
        creatorUserId: actor.userId,
        userId: actor.userId,
        orgId: actor.orgId,
        runId,
      },
    ]);
  },
);

test(
  "marketing-reward-workflows-002 delivers only input-queued and run-created for a failed event automation Run and never run-completed across a completed ordinary chat Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { tier: "team" });
    const { actor } = owner;
    const marketing = destination("marketing");
    const atom = destination("atom");
    const event = await createEventWorkflow(actor);
    const failedRunId = await triggerEvent(actor, event);
    const failedExecution = await runs.executionInput(failedRunId);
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
        completion: {
          cliAgentType: "claude-code",
          cliAgentSessionId: `ordinary-chat-${chatRun.runId}`,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${chatExecution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();

    await expect(runs.readRun(actor, failedRunId)).resolves.toMatchObject({
      status: "failed",
    });
    await expect(runs.readRun(actor, chatRun.runId)).resolves.toMatchObject({
      status: "completed",
    });

    expect(marketing).toHaveLength(2);
    const queued = marketing[0];
    expect(queued).toMatchObject({
      version: 4,
      type: "workflow.input-queued",
      orgId: actor.orgId,
      userId: actor.userId,
      workflowId: event.workflowId,
      creatorUserId: actor.userId,
      sourceEventId: expect.any(String),
    });
    if (queued?.type !== "workflow.input-queued") {
      throw new Error("Expected the queued Workflow event");
    }
    expect(marketing).toMatchObject([
      {
        version: 4,
        type: "workflow.input-queued",
        orgId: actor.orgId,
        userId: actor.userId,
        workflowId: event.workflowId,
        creatorUserId: actor.userId,
        sourceEventId: queued.sourceEventId,
      },
      {
        version: 4,
        type: "workflow.run-created",
        orgId: actor.orgId,
        userId: actor.userId,
        workflowId: event.workflowId,
        creatorUserId: actor.userId,
        sourceEventId: queued.sourceEventId,
        runId: failedRunId,
      },
    ]);
    expect(
      marketing.some((entry) => {
        return entry.type === "workflow.run-completed";
      }),
    ).toBeFalsy();
    expect(atom).toStrictEqual([]);
  },
);
