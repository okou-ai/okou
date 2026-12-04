import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { flushWaitUntilForTest } from "../../context/wait-until";
import {
  assistantEvent,
  createChatEventsFixture,
  userMessages,
} from "./helpers/chat-events-fixture";

const context = testContext();
const {
  chat,
  chatCallbacks,
  entitledNativeChatActor,
  sendChatRun,
  runExecution,
  waitForThreadMessages,
  completeChatRunOk,
  cancelChatRun,
} = createChatEventsFixture(context);

function pickSnapshotEventsForRun(runId: string) {
  const matched: Record<string, unknown>[] = [];
  for (const call of context.mocks.axiom.ingest.mock.calls) {
    const [, events] = call;
    if (!Array.isArray(events)) {
      continue;
    }
    for (const entry of events) {
      if (
        typeof entry === "object" &&
        entry !== null &&
        "op_type" in entry &&
        entry.op_type === "api_dispatch_prepare_launch_pick_snapshot" &&
        "run_id" in entry &&
        entry.run_id === runId
      ) {
        matched.push(entry as Record<string, unknown>);
      }
    }
  }
  return matched;
}

describe("chat enqueue preparation receipts", () => {
  it("reuses the enqueue receipt on idle follow-up sends in an existing chat", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const first = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "first turn in an existing chat",
    });
    const firstExecution = await runExecution(first.runId);
    chatCallbacks.mockChatOutputEvents([assistantEvent(0, "first reply")]);
    await completeChatRunOk(first.runId, firstExecution.sandboxHeaders, {
      lastEventSequence: 0,
    });
    await flushWaitUntilForTest();

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "idle follow-up turn in the same chat",
    });
    const followUpExecution = await runExecution(followUp.runId);
    expect(followUpExecution.execution.prompt).toContain(
      "idle follow-up turn in the same chat",
    );
    await flushWaitUntilForTest();

    expect(pickSnapshotEventsForRun(followUp.runId)).toStrictEqual([
      expect.objectContaining({
        snapshot_source: "enqueue_receipt",
        db_client_call_count: 0,
      }),
    ]);

    await cancelChatRun(
      actor,
      followUp.runId,
      followUpExecution.sandboxHeaders,
    );
  });

  it("falls back to a preparation query when computer access changes and reuses the receipt when unchanged", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });
    const initial = await chat.readThreadMetadata(actor, thread.id);
    const toggledCloudBrowser = !initial.cloudBrowserEnabled;

    const changed = await chat.sendAndLaunch(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "toggle cloud browser on this send",
      cloudBrowserEnabled: toggledCloudBrowser,
    });
    const changedExecution = await runExecution(changed.runId);
    await flushWaitUntilForTest();

    expect(pickSnapshotEventsForRun(changed.runId)).toStrictEqual([
      expect.objectContaining({
        snapshot_source: "query",
      }),
    ]);
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({
      cloudBrowserEnabled: toggledCloudBrowser,
    });

    chatCallbacks.mockChatOutputEvents([
      assistantEvent(0, "toggled browser reply"),
    ]);
    await completeChatRunOk(changed.runId, changedExecution.sandboxHeaders, {
      lastEventSequence: 0,
    });
    await flushWaitUntilForTest();

    const unchanged = await chat.sendAndLaunch(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "keep the updated cloud browser setting",
      cloudBrowserEnabled: toggledCloudBrowser,
    });
    const unchangedExecution = await runExecution(unchanged.runId);
    await flushWaitUntilForTest();

    expect(pickSnapshotEventsForRun(unchanged.runId)).toStrictEqual([
      expect.objectContaining({
        snapshot_source: "enqueue_receipt",
        db_client_call_count: 0,
      }),
    ]);

    await cancelChatRun(
      actor,
      unchanged.runId,
      unchangedExecution.sandboxHeaders,
    );
  });

  it("falls back to a preparation query when a follow-up queues behind an active run", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const first = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "active run blocking the chat",
    });
    const firstExecution = await runExecution(first.runId);

    await chat.requestSendEvent(
      actor,
      {
        threadId: thread.id,
        model: "claude-fable-5-1",
        prompt: "queued behind the active run",
      },
      [201],
    );

    chatCallbacks.mockChatOutputEvents([assistantEvent(0, "done blocking")]);
    await completeChatRunOk(first.runId, firstExecution.sandboxHeaders, {
      lastEventSequence: 0,
    });
    await flushWaitUntilForTest();

    const events = await waitForThreadMessages(actor, thread.id, (items) => {
      return userMessages(items).some((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.runId !== undefined &&
          event.runId !== first.runId
        );
      });
    });
    const queuedLaunch = userMessages(events.events).find((event) => {
      return (
        event.eventType === "input.prompt" &&
        event.runId !== undefined &&
        event.runId !== first.runId
      );
    });
    const queuedRunId = queuedLaunch?.runId;
    if (!queuedRunId) {
      throw new Error("Expected the queued follow-up to launch after run 1");
    }
    const queuedExecution = await runExecution(queuedRunId);
    expect(queuedExecution.execution.prompt).toContain(
      "queued behind the active run",
    );
    await flushWaitUntilForTest();

    expect(pickSnapshotEventsForRun(queuedRunId)).toStrictEqual([
      expect.objectContaining({
        snapshot_source: "query",
      }),
    ]);

    await cancelChatRun(actor, queuedRunId, queuedExecution.sandboxHeaders);
  });
});
