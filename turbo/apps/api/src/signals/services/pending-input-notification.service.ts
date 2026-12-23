import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  chatEvents,
  chatEventRunlessInputPredicate,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, isNotNull, notExists, or } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import { publishActiveInputToRunnerGroup$ } from "../external/realtime";
import { tapError } from "../utils";
const L = logger("ChatThreadQueue");

/**
 * Tell the thread's running run, if any, that it has a pending input to
 * steer, through its runner group. The runner also reads pending input at
 * startup and after its Ably subscription reconnects.
 */
export const notifyRunningChatRunOfPendingInput$ = command(
  async (
    { get, set },
    chatThreadId: string,
    signal: AbortSignal,
  ): Promise<void> => {
    const database = get(db$);
    const [run] = await database
      .select({
        id: activeAgentRuns.runId,
        runnerGroup: activeAgentRuns.runnerGroup,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.chatThreadId, chatThreadId),
          eq(activeAgentRuns.status, "running"),
          isNotNull(activeAgentRuns.triggerSource),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run) {
      return;
    }
    // Only an unrevoked runless input is pending; one statement excludes the
    // revoked ones instead of reading every candidate's revokers.
    const revoker = alias(chatEvents, "pending_input_revoker");
    const pending = await database
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, chatThreadId),
          chatEventRunlessInputPredicate(
            chatEvents.runId,
            chatEvents.eventType,
          ),
          or(
            eq(chatEvents.eventType, "input.prompt"),
            and(
              eq(chatEvents.eventType, "input.budget"),
              eq(chatEvents.contextType, "agent_run"),
              eq(chatEvents.contextId, run.id),
            ),
          ),
          notExists(
            database
              .select({ id: revoker.id })
              .from(revoker)
              .where(eq(revoker.revokesEventId, chatEvents.id)),
          ),
        ),
      );
    signal.throwIfAborted();
    if (pending.length === 0) {
      return;
    }
    if (run.runnerGroup) {
      await tapError(
        set(publishActiveInputToRunnerGroup$, run.runnerGroup, run.id),
        (error) => {
          L.warn("Failed to notify runner about active input", {
            chatThreadId,
            runId: run.id,
            error,
          });
        },
      );
    }
    signal.throwIfAborted();
  },
);
