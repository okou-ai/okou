import { webhookWorkflowAutomationContract } from "@okouai/api-contracts/contracts/webhooks";
import { workflowAutomationsContract } from "@okouai/api-contracts/contracts/workflows";
import { randomUUID } from "node:crypto";
import { Webhook } from "svix";
import { expect, test, vi } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { computeHmacSignature } from "../../../lib/webhook-signature/hmac";
import { now, nowDate } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { webhooksWorkflowAutomationsRoutes } from "../webhooks-workflow-automations";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createPublicAutomationRunApi } from "./helpers/public-automation-run";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const bdd = createBddApi(context);
const workflows = createWorkflowsBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const automations = setupApp({ context, routes: workflowAutomationsRoutes })(
  workflowAutomationsContract,
);
const webhooks = setupApp({
  context,
  routes: webhooksWorkflowAutomationsRoutes,
})(webhookWorkflowAutomationContract);
const schedule = { type: "loop", intervalSeconds: 3600 } as const;

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function createPair(actor: ApiTestUser, name: string) {
  const workflowId = await workflows.createWorkflow(actor, { name });
  const params = { workflowId };
  const hourly = await accept(
    automations.create({
      headers: session(actor),
      params,
      body: { kind: "schedule", schedule },
    }),
    [201],
  );
  const event = await accept(
    automations.create({
      headers: session(actor),
      params,
      body: { kind: "event", eventType: "webhook-received" },
    }),
    [201],
  );
  if (
    event.body.kind !== "event" ||
    event.body.eventType !== "webhook-received" ||
    !event.body.webhookUrl ||
    !event.body.webhookSecret ||
    !event.body.chatThreadId ||
    hourly.body.kind !== "schedule"
  ) {
    throw new Error("Expected an enabled schedule and signed webhook");
  }
  const token = new URL(event.body.webhookUrl).pathname.split("/").at(-1);
  if (!token) {
    throw new Error("Expected a public webhook URL");
  }
  return {
    token,
    threadId: event.body.chatThreadId,
    secret: event.body.webhookSecret,
    eventId: event.body.id,
    scheduleId: hourly.body.id,
    nextRunAt: hourly.body.nextRunAt,
  };
}

function delivery(pair: Awaited<ReturnType<typeof createPair>>) {
  const body = JSON.stringify({
    event: "Publish the updated report",
    id: randomUUID(),
  });
  const timestamp = Math.floor(now() / 1000);
  return webhooks.post({
    params: { token: pair.token },
    body,
    extraHeaders: {
      "Content-Type": "application/json",
      "X-Okou-Timestamp": String(timestamp),
      "X-Okou-Signature": computeHmacSignature(body, pair.secret, timestamp),
    },
  });
}

async function expectPair(
  actor: ApiTestUser,
  pair: Awaited<ReturnType<typeof createPair>>,
  enabled: boolean,
) {
  const headers = session(actor);
  const hourly = await accept(
    automations.get({ headers, params: { id: pair.scheduleId } }),
    [200],
  );
  const event = await accept(
    automations.get({ headers, params: { id: pair.eventId } }),
    [200],
  );
  expect(hourly.body).toMatchObject({
    kind: "schedule",
    schedule,
    enabled,
    nextRunAt: pair.nextRunAt,
  });
  expect(event.body).toMatchObject({
    kind: "event",
    eventType: "webhook-received",
    enabled,
  });
}

async function prepareWorkspace() {
  const { actor } = await workflows.setupWorkflowOrg({ tier: "team" });
  const departed = actor;
  const auditor = bdd.user({ orgId: actor.orgId, orgRole: "org:admin" });
  const runnerGroup = await runs.configureRunnerGroup();
  runs.acceptTelemetryIngest();
  return { departed, auditor, runnerGroup };
}

async function confirmDelivery(
  actor: ApiTestUser,
  pair: Awaited<ReturnType<typeof createPair>>,
  runnerGroup: string,
) {
  const accepted = await accept(delivery(pair), [200]);
  expect(accepted.body).toMatchObject({ success: true, duplicate: false });
  await flushApiTasksForTest();
  session(actor);
  const events = await workflows.readThreadEvents(pair.threadId);
  const input = events.find((event) => {
    return event.eventType === "input.prompt";
  });
  if (!input?.runId) {
    throw new Error("Expected the signed delivery in the automation thread");
  }
  await createPublicAutomationRunApi(context).complete(
    actor,
    input.runId,
    runnerGroup,
  );
}

async function sendClerkRemoval(actor: ApiTestUser) {
  const { verifyWebhook } = await vi.importActual<
    typeof import("@clerk/backend/webhooks")
  >("@clerk/backend/webhooks");
  const secret = "whsec_" + Buffer.from(randomUUID()).toString("base64");
  mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", secret);
  context.mocks.clerk.verifyWebhook.mockImplementationOnce((request) => {
    if (!(request instanceof Request)) {
      throw new Error("Expected a Clerk webhook request");
    }
    return verifyWebhook(request, { signingSecret: secret });
  });
  const signer = new Webhook(secret);
  const id = randomUUID();
  const time = nowDate();
  const body = JSON.stringify({
    object: "event",
    type: "organizationMembership.deleted",
    data: {
      organization: { id: actor.orgId },
      public_user_data: { user_id: actor.userId },
    },
  });
  await callbacks.requestClerkWebhook(
    body,
    {
      "svix-id": id,
      "svix-timestamp": String(Math.floor(time.getTime() / 1000)),
      "svix-signature": signer.sign(id, time, body),
    },
    [200],
  );
  await flushApiTasksForTest();
}

test(
  "org-member-cleanup-automations.bdd-003 disarms the departed member's schedule and signed webhook after Clerk deletes membership",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { departed, auditor, runnerGroup } = await prepareWorkspace();
    const pair = await createPair(departed, "clerk-departure");
    await confirmDelivery(departed, pair, runnerGroup);
    await sendClerkRemoval(departed);
    const denied = await accept(delivery(pair), [404]);
    expect(denied.body).toStrictEqual({ error: "Not found" });
    await expectPair(auditor, pair, false);
  },
);
