import { command } from "ccstate";
import { logger } from "../../lib/log";
import { settle } from "../utils";
import type { TerminalRunCallbackSnapshot } from "./chat-run-state-read.service";
import { handleChatTerminalRun$ } from "./internal-chat-run-callback.service";
import { settleWorkflowAutomationRun$ } from "./workflow-automation-run-callback.service";

const L = logger("AgentRunCallback");

interface DispatchRunCallbacksInput {
  readonly runId: string;
  readonly status: "completed" | "failed";
  readonly skipChatCallback?: boolean;
  readonly settleWorkflowAutomation: boolean;
  readonly runSnapshot?: TerminalRunCallbackSnapshot;
}

export const dispatchRunCallbacks$ = command(
  async (
    { set },
    {
      skipChatCallback,
      settleWorkflowAutomation,
      ...callback
    }: DispatchRunCallbacksInput,
    signal: AbortSignal,
  ): Promise<void> => {
    signal.throwIfAborted();
    const { runId, status, runSnapshot } = callback;

    if (!skipChatCallback) {
      const chatResult = await settle(
        set(handleChatTerminalRun$, callback, signal),
      );
      signal.throwIfAborted();
      if (!chatResult.ok) {
        L.error("Terminal chat run dispatch threw", {
          runId,
          error: chatResult.error,
        });
      }
    }

    const shouldSettleWorkflowAutomation =
      settleWorkflowAutomation &&
      (runSnapshot?.triggerSource === undefined ||
        runSnapshot.triggerSource === null ||
        runSnapshot.triggerSource === "automation-schedule" ||
        runSnapshot.triggerSource === "automation");
    if (shouldSettleWorkflowAutomation) {
      const automationResult = await settle(
        set(
          settleWorkflowAutomationRun$,
          {
            runId,
            status: runSnapshot?.status === "cancelled" ? "cancelled" : status,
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
