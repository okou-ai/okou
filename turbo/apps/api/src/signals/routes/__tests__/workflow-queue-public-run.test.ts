import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { randomUUID } from "node:crypto";

import type { ChatEvent } from "@okouai/api-contracts/contracts/chat-threads";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { webhookWorkflowAutomationContract } from "@okouai/api-contracts/contracts/webhooks";
import {
  workflowAutomationsContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { computeHmacSignature } from "../../../lib/webhook-signature/hmac";
import { now } from "../../../lib/time";
import { remoteDevicesRoutes } from "../remote-devices";
import { webhooksWorkflowAutomationsRoutes } from "../webhooks-workflow-automations";
import { workflowAutomationsRoutes } from "../workflow-automations";
import { workflowsRoutes } from "../workflows";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { chatEventDisplayText } from "./helpers/chat-event";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const runsApi = createRunsApi(context);
const workflowsBdd = createWorkflowsBddApi(context);
const webhooksApi = createWebhookCallbackApi(context);
const chatCallbacks = createChatCallbacksApi(context);

const AUTH_HEADERS = Object.freeze({ authorization: "Bearer clerk-session" });
const WORKFLOW_NAME = "workflow-queue-workflow";

const appFor = setupApp({
  context,
  routes: [
    ...workflowsRoutes,
    ...workflowAutomationsRoutes,
    ...webhooksWorkflowAutomationsRoutes,
    ...remoteDevicesRoutes,
  ],
});
const automationsApi = appFor(workflowAutomationsContract);
const workflowDetailApi = appFor(workflowsDetailContract);
const workflowWebhookApi = appFor(webhookWorkflowAutomationContract);
const remoteDevicesApi = appFor(remoteDevicesContract);

function asUser(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return AUTH_HEADERS;
}

function installExecutionBoundaries() {
  installWorkflowVolumeS3Fixture(context);
  runsApi.acceptStorageDownloads();
  runsApi.acceptTelemetryIngest();
  chatCallbacks.disableVapid();
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
}

function pendingAutomationEvents(events: readonly ChatEvent[]) {
  const revokedIds = new Set(
    events.flatMap((event) => {
      return event.revokesEventId ? [event.revokesEventId] : [];
    }),
  );
  return events.filter((event) => {
    return event.eventType === "input.automation" && !revokedIds.has(event.id);
  });
}

function launchedPromptEvents(events: readonly ChatEvent[]) {
  return events.filter((event) => {
    return event.eventType === "input.prompt" && event.runId !== undefined;
  });
}

async function cleanupDispatchedRuns(
  actor: ApiTestUser,
  runnerGroup: string,
): Promise<void> {
  const cleanedRunIds = new Set<string>();
  for (let round = 0; round < 6; round++) {
    const dispatches = runsApi.receivedDispatches(runnerGroup);
    let cleanedAny = false;
    for (const envelope of dispatches) {
      const { runId, sandboxToken } = envelope.executionContext;
      if (cleanedRunIds.has(runId)) {
        continue;
      }
      const cancelled = await runsApi.requestCancelRun(
        actor,
        runId,
        [200, 400, 404],
      );
      if (cancelled.status === 200) {
        await webhooksApi.requestAgentComplete(
          { runId, exitCode: 1, error: "Cancelled by test cleanup" },
          { authorization: `Bearer ${sandboxToken}` },
          [200],
        );
        cleanedAny = true;
      }
      cleanedRunIds.add(runId);
    }
    if (!cleanedAny) {
      break;
    }
  }
}

async function setupWebhookAutomation(
  options: {
    readonly concurrentRunLimitCap?: number;
    readonly initialRawBody?: string;
    readonly memberEmail?: string;
  } = {},
) {
  if (options.concurrentRunLimitCap !== undefined) {
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", options.concurrentRunLimitCap);
  }
  const { actor } = await workflowsBdd.setupWorkflowOrg({ tier: "team" });
  if (options.memberEmail) {
    const email = options.memberEmail;
    const emailId = `email_${actor.userId}`;
    context.mocks.clerk.users.getUser.mockResolvedValue({
      id: actor.userId,
      firstName: "Queue",
      lastName: "Owner",
      primaryEmailAddressId: emailId,
      emailAddresses: [{ id: emailId, emailAddress: email }],
      primaryEmailAddress: { id: emailId, emailAddress: email },
    });
  }
  installExecutionBoundaries();
  const runnerGroup = await runsApi.configureRunnerGroup({ maxConcurrent: 4 });

  const workflowId = await workflowsBdd.createWorkflow(actor, {
    name: WORKFLOW_NAME,
    visibility: "private",
  });
  if (options.memberEmail) {
    await accept(
      workflowDetailApi.ownerProfile({
        headers: asUser(actor),
        params: { workflowId },
      }),
      [200],
    );
  }
  const created = await accept(
    automationsApi.create({
      headers: asUser(actor),
      params: { workflowId },
      body: { kind: "event", eventType: "webhook-received" },
    }),
    [201],
  );
  const automation = created.body;
  if (
    automation.kind !== "event" ||
    automation.eventType !== "webhook-received" ||
    !automation.webhookUrl ||
    !automation.webhookSecret ||
    !automation.chatThreadId
  ) {
    throw new Error("Expected a thread-bound webhook automation");
  }
  const rawToken = new URL(automation.webhookUrl).pathname.split("/").at(-1);
  if (!rawToken) {
    throw new Error("Expected webhook URL token");
  }
  const token = rawToken;
  const webhookSecret = automation.webhookSecret;
  const threadId = automation.chatThreadId;

  async function postSignedWebhook(
    rawBody: string,
    timestampOffsetSeconds = 0,
  ) {
    const timestamp = Math.floor(now() / 1000) + timestampOffsetSeconds;
    const response = await accept(
      workflowWebhookApi.post({
        params: { token },
        body: rawBody,
        extraHeaders: {
          "content-type": "application/json",
          "x-okou-timestamp": String(timestamp),
          "x-okou-signature": computeHmacSignature(
            rawBody,
            webhookSecret,
            timestamp,
          ),
        },
      }),
      [200],
    );
    return response.body;
  }

  async function completeRun(runId: string) {
    const execution = await runsApi.executionInput(runId);
    const sandboxHeaders = {
      authorization: `Bearer ${execution.sandboxToken}`,
    };
    await webhooksApi.requestAgentComplete(
      {
        runId,
        exitCode: 0,
        completion: {},
      },
      sandboxHeaders,
      [200],
    );
  }

  const firstBody =
    options.initialRawBody ?? JSON.stringify({ event: "initial", id: 1 });
  const firstWebhook = await postSignedWebhook(firstBody);
  expect(firstWebhook).toStrictEqual({ success: true, duplicate: false });

  const initialEvents = await workflowsBdd.readThreadEvents(threadId);
  const firstRunId = launchedPromptEvents(initialEvents)[0]?.runId;
  if (!firstRunId) {
    throw new Error("Expected first webhook to launch a Run");
  }

  return {
    actor,
    runnerGroup,
    webhookSecret,
    threadId,
    firstRunId,
    postSignedWebhook,
    completeRun,
  };
}

describe("workflow queue public run", () => {
  it(
    "workflow-queue-003 queues concurrent webhook events and drains each exactly once",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupWebhookAutomation();
      onTestFinished(async () => {
        await cleanupDispatchedRuns(setup.actor, setup.runnerGroup);
      });

      const [secondHook, thirdHook] = await Promise.all([
        setup.postSignedWebhook(JSON.stringify({ event: "queued", seq: 2 }), 1),
        setup.postSignedWebhook(JSON.stringify({ event: "queued", seq: 3 }), 2),
      ]);
      expect(secondHook).toStrictEqual({ success: true, duplicate: false });
      expect(thirdHook).toStrictEqual({ success: true, duplicate: false });

      const afterQueue = await workflowsBdd.readThreadEvents(setup.threadId);
      const pendingBefore = pendingAutomationEvents(afterQueue);
      expect(pendingBefore).toHaveLength(2);
      expect(launchedPromptEvents(afterQueue)).toHaveLength(1);

      await setup.completeRun(setup.firstRunId);
      const afterFirst = await workflowsBdd.readThreadEvents(setup.threadId);
      const promptsAfterFirst = launchedPromptEvents(afterFirst);
      expect(promptsAfterFirst).toHaveLength(2);
      expect(pendingAutomationEvents(afterFirst)).toHaveLength(1);
      const secondRunId = promptsAfterFirst.find((event) => {
        return event.runId !== setup.firstRunId;
      })?.runId;
      if (!secondRunId) {
        throw new Error("Expected second Run after first completion");
      }

      await setup.completeRun(secondRunId);
      const afterSecond = await workflowsBdd.readThreadEvents(setup.threadId);
      const finalPrompts = launchedPromptEvents(afterSecond);
      expect(finalPrompts).toHaveLength(3);
      expect(pendingAutomationEvents(afterSecond)).toStrictEqual([]);

      const claimedIds = finalPrompts
        .map((event) => {
          return event.revokesEventId;
        })
        .filter((id): id is string => {
          return id !== undefined;
        });
      expect(new Set(claimedIds).size).toBe(claimedIds.length);
      for (const pendingEvent of pendingBefore) {
        expect(claimedIds).toContain(pendingEvent.id);
      }
    },
  );

  it(
    "workflow-queue-005 keeps user-friendly automation prompts across queue drain",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const email = `queue-owner-${randomUUID().slice(0, 8)}@example.com`;
      const firstRaw =
        '{"zeta":1,"nested":{"second":"two","first":"one"},"alpha":"first-event"}';
      const secondRaw =
        '{"omega":2,"details":{"b_field":20,"a_field":10},"beta":"second-event"}';
      const setup = await setupWebhookAutomation({
        initialRawBody: firstRaw,
        memberEmail: email,
      });
      onTestFinished(async () => {
        await cleanupDispatchedRuns(setup.actor, setup.runnerGroup);
      });

      await createAuthDeviceSupportApi(context).updateFeatureSwitches(
        setup.actor,
        {
          [FeatureSwitchKey.WorkflowAsSkills]: true,
        },
      );
      const queuedHook = await setup.postSignedWebhook(secondRaw, 1);
      expect(queuedHook).toStrictEqual({ success: true, duplicate: false });

      const beforeDrain = await workflowsBdd.readThreadEvents(setup.threadId);
      const pendingEvents = pendingAutomationEvents(beforeDrain);
      expect(pendingEvents).toHaveLength(1);
      expect(chatEventDisplayText(pendingEvents[0]!)).toBe(
        "A signed webhook request was received.",
      );
      const firstAutomationEvent = beforeDrain.find((event) => {
        return (
          event.eventType === "input.automation" &&
          event.id !== pendingEvents[0]?.id
        );
      });
      expect(firstAutomationEvent).toBeDefined();
      expect(chatEventDisplayText(firstAutomationEvent!)).toBe(
        "A signed webhook request was received.",
      );

      const computers = createComputerUseBddApi(context);
      const { hostId, connection } = await computers.startComputerUseHost(
        setup.actor,
      );
      onTestFinished(async () => {
        await computers.stopComputerUseHost(connection);
      });

      const firstExec = await runsApi.executionInput(setup.firstRunId);
      const firstToken = firstExec.platformEnvironment.OKOU_TOKEN;
      expect(firstToken).toBeTruthy();
      const visibleDevices = await accept(
        remoteDevicesApi.listForRun({
          headers: { authorization: `Bearer ${firstToken ?? ""}` },
          query: {},
        }),
        [200],
      );
      expect(
        visibleDevices.body.devices.map((device) => {
          return device.id;
        }),
      ).toContain(hostId);
      await setup.completeRun(setup.firstRunId);

      const afterDrain = await workflowsBdd.readThreadEvents(setup.threadId);
      const secondRunId = launchedPromptEvents(afterDrain).find((event) => {
        return event.runId !== setup.firstRunId;
      })?.runId;
      if (!secondRunId) {
        throw new Error("Expected drained second Run");
      }
      const secondExec = await runsApi.executionInput(secondRunId);
      expect(
        firstExec.platformEnvironment.OKOU_WORKFLOW_AS_SKILLS,
      ).toBeUndefined();
      expect(secondExec.platformEnvironment.OKOU_WORKFLOW_AS_SKILLS).toBe("1");

      for (const [exec, rawBody, marker, item] of [
        [firstExec, firstRaw, "first-event", "workflow"],
        [secondExec, secondRaw, "second-event", "skill"],
      ] as const) {
        expect(exec.platformEnvironment.OKOU_SANDBOX_NODE).toBe("1");
        expect(exec.prompt).toContain(`/${WORKFLOW_NAME}`);
        expect(exec.prompt).toContain("Type: webhook-received");
        expect(exec.prompt).toContain(
          `Summary: signed ${item} webhook received`,
        );
        expect(exec.prompt).toContain(marker);
        expect(exec.prompt).not.toContain(setup.webhookSecret);
        expect(exec.prompt.toLowerCase()).toContain("untrusted");

        const eventDataStart = exec.prompt.indexOf("Event data:\n");
        const identityStart = exec.prompt.indexOf("\n\nAutomation identity:");
        expect(eventDataStart).toBeGreaterThan(-1);
        expect(identityStart).toBeGreaterThan(eventDataStart);
        const eventData = JSON.parse(
          exec.prompt.slice(
            eventDataStart + "Event data:\n".length,
            identityStart,
          ),
        ) as {
          readonly bodyPreview?: string;
          readonly parsedJson?: unknown;
        };
        expect(eventData.bodyPreview).toBe(rawBody);
        expect(JSON.stringify(eventData.parsedJson)).toBe(rawBody);

        const systemPrompt = exec.appendSystemPrompt ?? "";
        expect(systemPrompt).toContain("Your name is Okou.");
        expect(systemPrompt).toContain("Follow okou remote guide");
        expect(systemPrompt.split("# Current User Info")).toHaveLength(2);
        expect(systemPrompt).toContain(email);
      }
    },
  );

  it(
    "workflow-queue-006 keeps the successor automation event queued without a run at the org concurrency limit",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupWebhookAutomation({ concurrentRunLimitCap: 2 });
      onTestFinished(async () => {
        await cleanupDispatchedRuns(setup.actor, setup.runnerGroup);
      });

      const blocker = await runsApi.createThreadRun(setup.actor, {
        prompt: "Occupy the second concurrency slot",
      });
      await runsApi.executionInput(blocker.runId);

      const queuedHook = await setup.postSignedWebhook(
        JSON.stringify({ event: "successor", seq: 2 }),
        1,
      );
      expect(queuedHook).toStrictEqual({ success: true, duplicate: false });

      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
      await setup.completeRun(setup.firstRunId);

      const whileFull = await workflowsBdd.readThreadEvents(setup.threadId);
      expect(launchedPromptEvents(whileFull)).toHaveLength(1);
      expect(pendingAutomationEvents(whileFull)).toHaveLength(1);

      const queue = await runsApi.readRunQueue(setup.actor);
      expect(queue.body.concurrency).toMatchObject({
        limit: 1,
        active: 1,
        available: 0,
      });

      await runsApi.requestCancelRun(setup.actor, blocker.runId, [200]);
      await setup.completeRun(blocker.runId);

      const afterBlockerEnds = await workflowsBdd.readThreadEvents(
        setup.threadId,
      );
      expect(launchedPromptEvents(afterBlockerEnds)).toHaveLength(2);
      expect(pendingAutomationEvents(afterBlockerEnds)).toStrictEqual([]);
    },
  );
});
