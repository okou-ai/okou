import {
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, isNotNull, max, or, sql } from "drizzle-orm";

import { nullableDriverValueDecoder } from "../../lib/db-structured-result";
import { db$ } from "../external/db";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { chatEventTypeIn } from "./chat-event-type.service";

/** The completion callback owns this admitted background metric's lifetime. */
export const recordLastEventToComplete$ = command(
  async ({ get }, runId: string, completedAt?: Date | null): Promise<void> => {
    const outputFilter = and(
      chatEventTypeIn(["output.message"]),
      isNotNull(chatEvents.runEventSequenceNumber),
    );
    const terminalFilter = chatEventTerminalPredicate(chatEvents.eventType);
    const [timing] = await get(db$)
      .select({
        terminalAt: completedAt
          ? sql`NULL`.mapWith(nullableDriverValueDecoder(chatEvents.createdAt))
          : sql`MIN(${chatEvents.createdAt}) FILTER (WHERE ${terminalFilter})`.mapWith(
              nullableDriverValueDecoder(chatEvents.createdAt),
            ),
        lastEventAt: completedAt
          ? max(chatEvents.createdAt).mapWith(
              nullableDriverValueDecoder(chatEvents.createdAt),
            )
          : sql`MAX(${chatEvents.createdAt}) FILTER (WHERE ${outputFilter})`.mapWith(
              nullableDriverValueDecoder(chatEvents.createdAt),
            ),
      })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.runId, runId),
          completedAt ? outputFilter : or(outputFilter, terminalFilter),
        ),
      );
    const resolvedCompletedAt = completedAt ?? timing?.terminalAt ?? null;
    if (!resolvedCompletedAt || !timing?.lastEventAt) {
      return;
    }

    recordSandboxOperation({
      sandboxType: "runner",
      actionType: "last_event_to_complete",
      durationMs: Math.max(
        0,
        resolvedCompletedAt.getTime() - timing.lastEventAt.getTime(),
      ),
      success: true,
      runId,
    });
  },
);
