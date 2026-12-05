import { agentRuns } from "@okouai/db/runtime/agent-run";
import { agentRunCallbacks } from "@okouai/db/runtime/agent-run-callback";
import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";

import { db$ } from "../external/db";
import { dispatchRunCallbacks$ } from "./agent-run-callback.service";

/**
 * One completion request dispatches the run's pending chat callback at most
 * once. Delivery failures are logged by the dispatcher and never retried.
 */
export function createTerminalChatCallback(runId: string) {
  const pendingChatCallback$ = computed(async (get) => {
    const [callback] = await get(db$)
      .select({
        id: agentRunCallbacks.id,
        payload: agentRunCallbacks.payload,
        runStatus: agentRuns.status,
      })
      .from(agentRunCallbacks)
      .innerJoin(agentRuns, eq(agentRuns.id, agentRunCallbacks.runId))
      .where(
        and(
          eq(agentRunCallbacks.runId, runId),
          eq(agentRunCallbacks.internalKind, "chat"),
          eq(agentRunCallbacks.status, "pending"),
        ),
      )
      .limit(1);
    return callback;
  });

  const dispatch$ = command(
    async ({ get, set }, signal: AbortSignal): Promise<void> => {
      const chatCallback = await get(pendingChatCallback$);
      signal.throwIfAborted();
      if (chatCallback === undefined) {
        return;
      }
      await set(
        dispatchRunCallbacks$,
        { runId, preloadedChatCallback: chatCallback },
        signal,
      );
      signal.throwIfAborted();
    },
  );

  return { dispatch$ };
}
