import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { flushWaitUntilForTest } from "../../context/wait-until";
import {
  createChatEventsFixture,
  userMessages,
} from "./helpers/chat-events-fixture";

const context = testContext();
const {
  chat,
  webhooks,
  entitledNativeChatActor,
  sendChatRun,
  runExecution,
  waitForThreadMessages,
  completeChatRunOk,
  failChatRun,
  cancelChatRun,
} = createChatEventsFixture(context);

async function completeRunWithReply(
  runId: string,
  sandboxHeaders: { readonly authorization: string },
  replyText: string,
) {
  await webhooks.requestAgentEvents(
    {
      runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 0,
          message: { content: [{ type: "text", text: replyText }] },
        },
      ],
    },
    sandboxHeaders,
    [200],
  );
  await completeChatRunOk(runId, sandboxHeaders, {
    lastEventSequence: 0,
  });
  await flushWaitUntilForTest();
}

describe("chat enqueue preparation receipts", () => {
  it("preserves thread continuity and memory on idle follow-up sends in an existing chat", async () => {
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
    await completeRunWithReply(
      first.runId,
      firstExecution.sandboxHeaders,
      "first reply",
    );

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "idle follow-up turn in the same chat",
    });
    const followUpExecution = await runExecution(followUp.runId);
    expect(followUpExecution.execution.isFirstRun).toBeFalsy();
    expect(followUpExecution.execution.prompt).toContain(
      "idle follow-up turn in the same chat",
    );
    expect(followUpExecution.execution.appendSystemPrompt ?? "").not.toContain(
      "# Incomplete Rounds Context",
    );
    expect(followUpExecution.execution.startupInputs.memory).toStrictEqual(
      firstExecution.execution.startupInputs.memory,
    );

    await cancelChatRun(
      actor,
      followUp.runId,
      followUpExecution.sandboxHeaders,
    );
  });

  it("recovers incomplete-round context on an idle follow-up after a cancelled run", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const cancelled = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "unfinished turn before cancellation",
    });
    const cancelledExecution = await runExecution(cancelled.runId);
    await cancelChatRun(
      actor,
      cancelled.runId,
      cancelledExecution.sandboxHeaders,
    );
    await flushWaitUntilForTest();

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "continue after cancelled turn",
    });
    const followUpExecution = await runExecution(followUp.runId);
    expect(followUpExecution.execution.prompt).toContain(
      "continue after cancelled turn",
    );
    expect(followUpExecution.execution.appendSystemPrompt ?? "").toContain(
      "# Incomplete Rounds Context",
    );
    expect(followUpExecution.execution.appendSystemPrompt ?? "").toContain(
      "unfinished turn before cancellation",
    );

    await cancelChatRun(
      actor,
      followUp.runId,
      followUpExecution.sandboxHeaders,
    );
  });

  it("recovers only incomplete rounds after the latest completed terminal event", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });

    const cancelled = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "cancelled turn before completed boundary",
    });
    const cancelledExecution = await runExecution(cancelled.runId);
    await cancelChatRun(
      actor,
      cancelled.runId,
      cancelledExecution.sandboxHeaders,
    );
    await flushWaitUntilForTest();

    const completed = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "turn that completes and resets boundary",
    });
    const completedExecution = await runExecution(completed.runId);
    await completeRunWithReply(
      completed.runId,
      completedExecution.sandboxHeaders,
      "completed boundary reply",
    );

    const failed = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "failed turn after completed boundary",
    });
    const failedExecution = await runExecution(failed.runId);
    await failChatRun(
      failed.runId,
      failedExecution.sandboxHeaders,
      "Sandbox failed after boundary",
    );
    await flushWaitUntilForTest();

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "follow-up after completed and failed turns",
    });
    const followUpExecution = await runExecution(followUp.runId);
    const followUpSystemPrompt =
      followUpExecution.execution.appendSystemPrompt ?? "";
    expect(followUpSystemPrompt).toContain("# Incomplete Rounds Context");
    expect(followUpSystemPrompt).toContain("(cancelled or failed)");
    expect(followUpSystemPrompt).toContain("- RUN_STATUS: failed");
    expect(followUpSystemPrompt).toContain(
      "failed turn after completed boundary",
    );
    expect(followUpSystemPrompt).not.toContain(
      "cancelled turn before completed boundary",
    );

    await completeRunWithReply(
      followUp.runId,
      followUpExecution.sandboxHeaders,
      "recovered cleanly",
    );

    const afterRecovery = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "follow-up after recovery completed",
    });
    const afterRecoveryExecution = await runExecution(afterRecovery.runId);
    expect(
      afterRecoveryExecution.execution.appendSystemPrompt ?? "",
    ).not.toContain("# Incomplete Rounds Context");

    await cancelChatRun(
      actor,
      afterRecovery.runId,
      afterRecoveryExecution.sandboxHeaders,
    );
  });

  it("applies effort-only thread updates without losing memory or access settings on idle follow-ups", async () => {
    const { actor } = await entitledNativeChatActor();
    const thread = await chat.createThread(actor, {
      model: "claude-fable-5-1",
    });
    const initial = await chat.readThreadMetadata(actor, thread.id);

    const first = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "initial turn before effort update",
    });
    const firstExecution = await runExecution(first.runId);
    await completeRunWithReply(
      first.runId,
      firstExecution.sandboxHeaders,
      "initial reply",
    );

    const followUp = await sendChatRun(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      runOptions: { reasoningEffort: "high" },
      prompt: "raise effort without changing computer access",
    });
    const followUpExecution = await runExecution(followUp.runId);
    expect(followUpExecution.execution.prompt).toContain(
      "raise effort without changing computer access",
    );
    expect(followUpExecution.execution.startupInputs.memory).toStrictEqual(
      firstExecution.execution.startupInputs.memory,
    );
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({
      cloudBrowserEnabled: initial.cloudBrowserEnabled,
      modelSettings: { "claude-fable-5-1": { effort: "high" } },
    });

    await cancelChatRun(
      actor,
      followUp.runId,
      followUpExecution.sandboxHeaders,
    );
  });

  it("applies changed computer access settings and preserves unchanged settings on follow-up sends", async () => {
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
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({
      cloudBrowserEnabled: toggledCloudBrowser,
    });

    await completeRunWithReply(
      changed.runId,
      changedExecution.sandboxHeaders,
      "toggled browser reply",
    );

    const unchanged = await chat.sendAndLaunch(actor, {
      threadId: thread.id,
      model: "claude-fable-5-1",
      prompt: "keep the updated cloud browser setting",
      cloudBrowserEnabled: toggledCloudBrowser,
    });
    const unchangedExecution = await runExecution(unchanged.runId);
    expect(unchangedExecution.execution.prompt).toContain(
      "keep the updated cloud browser setting",
    );
    await expect(
      chat.readThreadMetadata(actor, thread.id),
    ).resolves.toMatchObject({
      cloudBrowserEnabled: toggledCloudBrowser,
    });

    await cancelChatRun(
      actor,
      unchanged.runId,
      unchangedExecution.sandboxHeaders,
    );
  });

  it("launches a queued follow-up in FIFO order after an active run completes", async () => {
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

    await completeRunWithReply(
      first.runId,
      firstExecution.sandboxHeaders,
      "done blocking",
    );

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

    await cancelChatRun(actor, queuedRunId, queuedExecution.sandboxHeaders);
  });

  it("launches a new-thread send with deferred admit prefetches and preserves pre-publication 404 rejection precedence", async () => {
    const { actor } = await entitledNativeChatActor();

    const sent = await sendChatRun(actor, {
      model: "claude-fable-5-1",
      prompt: "start a brand new thread with deferred admit prefetch",
    });
    const execution = await runExecution(sent.runId);
    expect(execution.execution.isFirstRun).toBeTruthy();
    expect(execution.execution.prompt).toContain(
      "start a brand new thread with deferred admit prefetch",
    );
    expect(execution.execution.startupInputs.memory).toBeDefined();

    await chat.requestSendEvent(
      actor,
      {
        threadId: "00000000-0000-4000-8000-000000000000",
        model: "unknown-model-after-missing-thread",
        prompt: "missing thread should reject before publication",
      },
      [404],
    );

    await cancelChatRun(actor, sent.runId, execution.sandboxHeaders);
  });
});
