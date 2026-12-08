import { agentRuns } from "@okouai/db/runtime/agent-run";
import { command } from "ccstate";
import { eq } from "drizzle-orm";
import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import { settle } from "../utils";
import { handleChatTerminalRun$ } from "./internal-chat-run-callback.service";
import { settleWorkflowAutomationRun$ } from "./workflow-automation-run-callback.service";

const L = logger("AgentRunCallback");

interface DispatchRunCallbacksInput {
  readonly runId: string;
  readonly status?: "completed" | "failed";
  readonly skipChatCallback?: boolean;
  readonly settleWorkflowAutomation?: boolean;
}

const loadRunTerminalStatus$ = command(
  async (
    { get },
    runId: string,
    signal: AbortSignal,
  ): Promise<"completed" | "failed" | null> => {
    const [run] = await get(db$)
      .select({ status: agentRuns.status })
      .from(agentRuns)
      .where(eq(agentRuns.id, runId))
      .limit(1);
    signal.throwIfAborted();
    if (!run) {
      return null;
    }
    return run.status === "completed" ? "completed" : "failed";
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
    }: DispatchRunCallbacksInput,
    signal: AbortSignal,
  ): Promise<void> => {
    const resolvedStatus =
      status ?? (await set(loadRunTerminalStatus$, runId, signal));
    signal.throwIfAborted();
    if (!resolvedStatus) {
      return;
    }

    if (!skipChatCallback) {
      const chatResult = await settle(
        set(handleChatTerminalRun$, { runId, status: resolvedStatus }, signal),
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
          { runId, status: resolvedStatus },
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
