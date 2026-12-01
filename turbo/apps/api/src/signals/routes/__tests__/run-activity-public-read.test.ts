import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createRunReadsApi } from "./helpers/api-bdd-run-reads";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import {
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";

const context = testContext();
const bdd = createBddApi(context);
const reads = createRunReadsApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const workflows = createWorkflowsBddApi(context);

async function finish(
  input: RunnerExecutionInput,
  args: {
    readonly cancelled?: boolean;
    readonly lastEventSequence?: number;
  } = {},
) {
  const completion = args.cancelled
    ? { exitCode: 137, error: "Run cancelled" }
    : {
        exitCode: 0,
        ...(args.lastEventSequence === undefined
          ? {}
          : { lastEventSequence: args.lastEventSequence }),
        completion: {
          cliAgentType: input.cliAgentType,
          cliAgentSessionId: input.piSessionId ?? `activity-${input.runId}`,
          cliAgentSessionHistoryDisposition: "native_only" as const,
        },
      };
  await callbacks.requestAgentComplete(
    { runId: input.runId, ...completion },
    { authorization: `Bearer ${input.sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();
}

async function cancel(actor: ApiTestUser, input: RunnerExecutionInput) {
  await runs.requestCancelRun(actor, input.runId, [200]);
  await finish(input, { cancelled: true });
}

test(
  "run-reads.bdd-014 pages a completed Run's Activity and restricts it to its owner",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const launched = await owner.sendChatRun(owner.actor, {
      prompt: "Report both findings",
    });
    const input = await owner.executionInput(launched.runId);
    const assistantEvents = [
      {
        type: "assistant" as const,
        sequenceNumber: 0,
        message: { content: [{ type: "text" as const, text: "First event" }] },
      },
      {
        type: "assistant" as const,
        sequenceNumber: 1,
        message: { content: [{ type: "text" as const, text: "Second event" }] },
      },
    ];
    await callbacks.requestAgentEvents(
      { runId: launched.runId, events: assistantEvents },
      { authorization: `Bearer ${input.sandboxToken}` },
      [200],
    );
    await finish(input, { lastEventSequence: 1 });

    const available = assistantEvents.map((event, index) => {
      return {
        _time: `2029-12-31T11:00:0${index}.000Z`,
        sequenceNumber: event.sequenceNumber,
        eventType: event.type,
        eventData: { message: event.message },
      };
    });
    context.mocks.axiom.query.mockImplementation((apl: unknown) => {
      if (typeof apl !== "string" || !apl.includes(launched.runId)) {
        return Promise.resolve([]);
      }
      return Promise.resolve(
        apl.includes("sequenceNumber > 0") ? available.slice(1) : available,
      );
    });

    const first = await reads.requestAgentRunAgentEvents(
      owner.actor,
      launched.runId,
      { limit: 1, order: "asc" },
      [200],
    );
    expect(first.body).toMatchObject({
      events: [
        {
          sequenceNumber: 0,
          eventType: "assistant",
          eventData: { message: assistantEvents[0]?.message },
        },
      ],
      hasMore: true,
      nextCursor: "sequence:asc:0",
      status: "completed",
      lastEventSequence: 1,
    });
    const second = await reads.requestAgentRunAgentEvents(
      owner.actor,
      launched.runId,
      {
        limit: 1,
        order: "asc",
        cursor: first.body.nextCursor ?? undefined,
      },
      [200],
    );
    expect(second.body).toMatchObject({
      events: [
        {
          sequenceNumber: 1,
          eventType: "assistant",
          eventData: { message: assistantEvents[1]?.message },
        },
      ],
      hasMore: false,
      status: "completed",
    });
    expect(second.body).not.toHaveProperty("nextCursor");

    const peer = bdd.user({ orgId: owner.actor.orgId, orgRole: "org:member" });
    const forbidden = await reads.requestAgentRunAgentEvents(
      peer,
      launched.runId,
      { limit: 1, order: "asc" },
      [404],
    );
    expect(forbidden.body.error.message).toBe("Agent run not found");
  },
);

test(
  "run-reads.bdd-030 (1/2) lists and reads the earlier cancelled Web Run using the current Agent credential",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const first = await owner.sendChatRun(owner.actor, {
      prompt: "Cancel the first web report",
    });
    await cancel(owner.actor, await owner.executionInput(first.runId));
    const live = await owner.sendChatRun(owner.actor, {
      prompt: "Find the earlier web report",
    });
    const execution = await owner.executionInput(live.runId);
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const auth = `Bearer ${okouTokenFromExecution(execution)}`;
    const listed = await reads.requestListLogsAs(auth, {}, [200]);
    expect(listed.body.data).toContainEqual(
      expect.objectContaining({
        id: first.runId,
        status: "cancelled",
        triggerSource: "web",
      }),
    );
    const detail = await reads.requestReadLogByIdAs(auth, first.runId, [200]);
    expect(detail.body).toMatchObject({ id: first.runId });
  },
);

test(
  "run-reads.bdd-030 (2/2) lists the earlier cancelled workflow Run as an automation event using the current Agent credential",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context, {
      tier: "team",
      stripeTransport: "http",
    });
    const automated = await owner.run(() => {
      return workflows.startEventAutomationRun(owner.actor);
    });
    await cancel(owner.actor, await owner.executionInput(automated.runId));
    const live = await owner.sendChatRun(owner.actor, {
      prompt: "Find the cancelled workflow",
    });
    const execution = await owner.executionInput(live.runId);
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const auth = `Bearer ${okouTokenFromExecution(execution)}`;
    const listed = await reads.requestListLogsAs(auth, {}, [200]);
    expect(listed.body.data).toContainEqual(
      expect.objectContaining({
        id: automated.runId,
        status: "cancelled",
        triggerSource: "automation-event",
      }),
    );
  },
);
