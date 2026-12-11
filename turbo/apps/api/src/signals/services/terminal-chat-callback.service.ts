import { command } from "ccstate";

import { dispatchRunCallbacks$ } from "./agent-run-callback.service";
import type { TerminalRunCallbackSnapshot } from "./chat-run-state-read.service";

/**
 * One completion request dispatches the run's terminal chat work at most once.
 * Delivery failures are logged by the dispatcher and never retried.
 */
export function createTerminalChatCallback(runId: string) {
  const dispatch$ = command(
    async (
      { set },
      status: "completed" | "failed",
      signal: AbortSignal,
      runSnapshot?: TerminalRunCallbackSnapshot,
    ): Promise<void> => {
      await set(
        dispatchRunCallbacks$,
        {
          runId,
          status,
          settleWorkflowAutomation: false,
          ...(runSnapshot ? { runSnapshot } : {}),
        },
        signal,
      );
      signal.throwIfAborted();
    },
  );

  return { dispatch$ };
}
