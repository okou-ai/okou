import { computed, type Computed } from "ccstate";
import {
  and,
  asc,
  desc,
  eq,
  gt,
  isNotNull,
  ne,
  notExists,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { performance } from "node:perf_hooks";
import {
  chatEventCompatibilityRole,
  type ChatEventType,
} from "@okouai/api-contracts/contracts/chat-events";
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { presentationPreferencePrompt } from "@okouai/core/presentation-generation-instructions";
import {
  chatEventTerminalPredicate,
  chatEvents,
} from "@okouai/db/schema/chat-event";
import { now } from "../../../lib/time";
import { db$ } from "../../external/db";
import type { ApiDispatchTimingCollector } from "../api-dispatch-timing.service";
import {
  canonicalChatEventContent,
  canonicalChatEventUserMessage,
} from "../canonical-chat-event-read.service";
import {
  projectUserMessage,
  requiredUserMessageForEvent,
} from "../chat-user-message.service";
import { visibleChatEventCondition } from "../chat-event-visibility.service";
import { chatEventTextCondition } from "../chat-event-type.service";
import { isWebChatContextType } from "../chat-queued-event.service";
import type { PickedThreadInputEvent } from "./types";

type IncompletePromptEvent = Pick<
  PickedThreadInputEvent,
  "chatThreadId" | "contextType" | "preparation"
>;

type IncompleteRunStatus = "cancelled" | "failed";

interface IncompleteRoundEvent {
  readonly eventType: ChatEventType;
  readonly role: "user" | "assistant";
  readonly content: string | null;
  readonly userMessage: UserMessageDocument | null;
}

export interface IncompleteContext {
  readonly text: string;
  readonly userRequests: readonly string[];
}

function formatIncompleteEvent(
  event: IncompleteRoundEvent,
  userRequests: string[],
): string {
  if (event.role === "user") {
    const document = requiredUserMessageForEvent(
      event.eventType,
      event.userMessage,
    );
    if (!document) {
      throw new Error("Incomplete input event is missing userMessage");
    }
    const projection = projectUserMessage(document);
    const request = truncateIncomplete(projection.agentPrompt);
    if (request) {
      userRequests.push(request);
    }
    const userText = `User: ${request || "[empty message]"}`;
    if (projection.presentationPreference === undefined) {
      return userText;
    }
    return [
      "The following original input keeps its own saved default when resumed; it is not the new continuation input's default:",
      presentationPreferencePrompt(projection.presentationPreference.format),
      userText,
    ].join("\n");
  }
  if (event.content !== null && event.content !== "") {
    return `Assistant (partial): ${truncateIncomplete(event.content)}`;
  }
  return "Assistant: [no response before run ended]";
}

interface IncompleteRoundSelection {
  readonly runId: string;
  readonly status: IncompleteRunStatus;
}

const INCOMPLETE_ROUND_LIMIT = 20;
interface IncompleteRound extends IncompleteRoundSelection {
  readonly events: IncompleteRoundEvent[];
}

function incompleteRunStatusFromTerminalEvent(
  eventType: ChatEventType,
): IncompleteRunStatus {
  if (eventType === "run.cancelled") {
    return "cancelled";
  }
  if (eventType === "run.failed") {
    return "failed";
  }
  throw new Error(`Unexpected incomplete terminal event type: ${eventType}`);
}

function buildWebChatIncompleteContext(
  rounds: readonly IncompleteRound[],
): IncompleteContext | null {
  if (rounds.length === 0) {
    return null;
  }
  const userRequests: string[] = [];
  const total = rounds.length;
  const blocks = rounds.map((round, index) => {
    const relativeIndex = index - total + 1;
    const rendered = round.events.map((event) => {
      return formatIncompleteEvent(event, userRequests);
    });
    const hasAssistant = round.events.some((event) => {
      return event.role === "assistant";
    });
    if (!hasAssistant) {
      rendered.push("Assistant: [no response before run ended]");
    }
    return [
      "---",
      "",
      `- RELATIVE_INDEX: ${relativeIndex}`,
      `- RUN_STATUS: ${round.status}`,
      "",
      ...rendered,
    ].join("\n");
  });
  const text = [
    "# Incomplete Rounds Context",
    "",
    "The rounds below were sent in this thread but their runs did not complete",
    "(cancelled or failed), so the CLI session history may not",
    "contain them. Treat them as part of the conversation you are having with",
    "the user. RELATIVE_INDEX 0 is the most recent incomplete round.",
    "",
    blocks.join("\n\n"),
    "",
    "---",
  ].join("\n");
  return { text, userRequests };
}

function truncateIncomplete(value: string): string {
  if (value.length <= INCOMPLETE_EVENT_CHAR_CAP) {
    return value;
  }
  return `${value.slice(0, INCOMPLETE_EVENT_CHAR_CAP)}...[truncated]`;
}

const INCOMPLETE_EVENT_CHAR_CAP = 4000;

function recentTerminalEvents(event: IncompletePromptEvent) {
  const query = new QueryBuilder();
  return query.$with("incomplete_terminal_events").as(
    query
      .select({
        runId: chatEvents.runId,
        eventType: chatEvents.eventType,
        terminalSeq: chatEvents.seqId,
      })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, event.chatThreadId),
          isNotNull(chatEvents.runId),
          chatEventTerminalPredicate(chatEvents.eventType),
        ),
      )
      // Match `idx_chat_events_thread_run_terminal_created` DESC NULLS LAST order.
      .orderBy(
        sql`${chatEvents.createdAt} DESC NULLS LAST`,
        desc(chatEvents.seqId),
      )
      .limit(INCOMPLETE_ROUND_LIMIT),
  );
}

/** Thread-owned continuation material, shared by early acquisition and Prompt. */
export function createIncompletePrompt(
  pickedEvent$: Computed<Promise<IncompletePromptEvent | null>>,
  dispatchTiming$: Computed<ApiDispatchTimingCollector>,
): Computed<Promise<IncompleteContext | null>> {
  return computed(async (get) => {
    const event = await get(pickedEvent$);
    if (!event?.contextType || !isWebChatContextType(event.contextType)) {
      return null;
    }
    const timing = get(dispatchTiming$);
    const { promptHistory } = event.preparation;
    if (promptHistory !== "read") {
      timing.recordDuration(
        "api_dispatch_prepare_prompt_history_query",
        "nested",
        0,
        now(),
        { prompt_history_query: promptHistory },
      );
      return null;
    }
    const db = get(db$);
    const terminals = recentTerminalEvents(event);
    const completedBoundary = new QueryBuilder()
      .select({ terminalSeq: terminals.terminalSeq })
      .from(terminals)
      .where(eq(terminals.eventType, "run.completed"))
      .orderBy(desc(terminals.terminalSeq))
      .limit(1)
      .as("incomplete_completed_boundary");
    const startedAt = performance.now();
    const rows = await db
      .with(terminals)
      .select({
        runId: terminals.runId,
        terminalEventType: terminals.eventType,
        eventType: chatEvents.eventType,
        content: canonicalChatEventContent(),
        userMessage: canonicalChatEventUserMessage(),
      })
      .from(terminals)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.chatThreadId, event.chatThreadId),
          eq(chatEvents.runId, terminals.runId),
        ),
      )
      .where(
        and(
          ne(terminals.eventType, "run.completed"),
          notExists(
            new QueryBuilder()
              .select({ terminalSeq: completedBoundary.terminalSeq })
              .from(completedBoundary)
              .where(gt(completedBoundary.terminalSeq, terminals.terminalSeq)),
          ),
          chatEventTextCondition(),
          visibleChatEventCondition(),
        ),
      )
      .orderBy(asc(terminals.terminalSeq), asc(chatEvents.seqId));
    timing.recordDuration(
      "api_dispatch_prepare_prompt_history_query",
      "nested",
      performance.now() - startedAt,
      now(),
      { prompt_history_query: rows.length === 0 ? "empty" : "recovered" },
    );
    const rounds = new Map<string, IncompleteRound>();
    for (const row of rows) {
      if (row.runId === null) {
        throw new Error("Incomplete terminal event is missing runId");
      }
      const status = incompleteRunStatusFromTerminalEvent(
        row.terminalEventType,
      );
      let round = rounds.get(row.runId);
      if (!round) {
        round = { runId: row.runId, status, events: [] };
        rounds.set(row.runId, round);
      }
      round.events.push({
        eventType: row.eventType,
        role: chatEventCompatibilityRole(row.eventType),
        content: row.content,
        userMessage: row.userMessage,
      });
    }
    return buildWebChatIncompleteContext([...rounds.values()]);
  });
}
