import { runFailureReasonTokenSchema } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { and, eq } from "drizzle-orm";
import { command } from "ccstate";
import type { ApiContinuation } from "../../lib/api-continuation";
import { settleIncludingAbort } from "../utils";
import { writeDb$ } from "../external/db";
import { dispatchCompleteSideEffects$ } from "./agent-run-lifecycle.service";
import { handleChatTerminalRun$ } from "./internal-chat-run-callback.service";
import { scheduleReleasedSlotPicks$ } from "./pick-chat-run.service";

type TerminalTask = Extract<
  ApiContinuation,
  {
    kind: "terminal-delivery" | "terminal-settlement";
  }
>;

// Re-read only the sequence assigned by the winning SQL statement. Never
// substitute a later run's thread metadata or regenerate the public error.
export const dispatchTerminalTask$ = command(
  async ({ set }, task: TerminalTask, signal: AbortSignal) => {
    const { runId, orgId, userId, chatThreadId, status, marker } = task;
    const [event] = marker
      ? await set(writeDb$)
          .select({
            id: chatEvents.id,
            seqId: chatEvents.seqId,
            createdAt: chatEvents.createdAt,
          })
          .from(chatEvents)
          .where(and(eq(chatEvents.id, marker.id), eq(chatEvents.runId, runId)))
          .limit(1)
      : [];
    signal.throwIfAborted();
    const runSnapshot = {
      orgId,
      userId,
      chatThreadId,
      status,
      triggerSource: task.triggerSource,
      failureReason: runFailureReasonTokenSchema
        .nullable()
        .parse(task.failureReason),
      modelProvider: task.modelProvider,
      modelRuntimeProvider: task.modelRuntimeProvider,
      selectedModel: task.selectedModel,
      lastEventSequence: task.lastEventSequence,
      autonomyBudget: task.autonomyBudget,
      completedAt: task.completedAt,
      terminalEvent: event ? { ...event, message: marker?.message } : null,
    };
    if (task.kind === "terminal-delivery") {
      const callback = await settleIncludingAbort(() => {
        return set(
          handleChatTerminalRun$,
          { runId, status, runSnapshot },
          signal,
        );
      });
      signal.throwIfAborted();
      // Keep the terminal projection ahead of the next queued turn.
      set(scheduleReleasedSlotPicks$, [{ runId, orgId }], signal);
      if (!callback.ok) {
        throw callback.error;
      }
      return;
    }
    await set(
      dispatchCompleteSideEffects$,
      {
        kind: "terminal",
        runId,
        orgId,
        userId,
        chatThreadId,
        status,
        runSnapshot,
        firstTerminalTransition: true,
        skipChatCallback: true,
        ...(chatThreadId
          ? {
              deliveryNotification: {
                userId,
                chatThreadId,
                chatEventsAppended: !!event,
              },
            }
          : {}),
      },
      signal,
    );
  },
);
