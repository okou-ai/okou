import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import { settle } from "../utils";
import type { TerminalRunCallbackSnapshot } from "./chat-run-state-read.service";
import { handleChatTerminalRun$ } from "./internal-chat-run-callback.service";
import { settleWorkflowAutomationRun$ } from "./workflow-automation-run-callback.service";

const L = logger("AgentRunCallback");

interface DispatchRunCallbacksInput {
  readonly runId: string;
  readonly status?: "completed" | "failed";
  readonly skipChatCallback?: boolean;
  readonly settleWorkflowAutomation?: boolean;
  readonly runSnapshot?: TerminalRunCallbackSnapshot;
}

const loadRunTerminalStatus$ = command(
  async (
    { get },
    runId: string,
    signal: AbortSignal,
  ): Promise<"completed" | "failed" | null> => {
    const db = get(db$);
    const [active] = await db
      .select({ status: activeAgentRuns.status })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.runId, runId))
      .limit(1);
    signal.throwIfAborted();
    if (active) {
      return active.status === "completed" ? "completed" : "failed";
    }
    const [terminal] = await db
      .select({ eventType: chatEvents.eventType })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, runId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!terminal) {
      return null;
    }
    return terminal.eventType === "run.completed" ? "completed" : "failed";
  },
);

export const dispatchRunCallbacks$ = command(
  async (
    { set },
    {
      runId,
      status,
      skipChatCallback,
      settleWorkflowAutomation = true,
      runSnapshot,
    }: DispatchRunCallbacksInput,
    signal: AbortSignal,
  ): Promise<void> => {
    const resolvedStatus =
      status ??
      (runSnapshot
        ? runSnapshot.status === "completed"
          ? "completed"
          : "failed"
        : await set(loadRunTerminalStatus$, runId, signal));
    signal.throwIfAborted();
    if (!resolvedStatus) {
      return;
    }

    if (!skipChatCallback) {
      const chatResult = await settle(
        set(
          handleChatTerminalRun$,
          {
            runId,
            status: resolvedStatus,
            ...(runSnapshot ? { runSnapshot } : {}),
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      if (!chatResult.ok) {
        L.error("Terminal chat run dispatch threw", {
          runId,
          error: chatResult.error,
        });
      }
    }

    if (settleWorkflowAutomation) {
      const automationResult = await settle(
        set(
          settleWorkflowAutomationRun$,
          {
            runId,
            status: resolvedStatus,
            ...(runSnapshot
              ? { failureReason: runSnapshot.failureReason }
              : {}),
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      if (!automationResult.ok) {
        L.error("Workflow automation schedule settlement threw", {
          runId,
          error: automationResult.error,
        });
      } else if (!automationResult.value.success) {
        L.warn("Workflow automation schedule settlement failed", {
          runId,
          error: automationResult.value.error,
        });
      }
    }
  },
);
