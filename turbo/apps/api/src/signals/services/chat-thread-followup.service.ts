import type {
  ChatThreadFollowup,
  ChatThreadFollowupResponse,
} from "@okouai/api-contracts/contracts/chat-thread-followup";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatEventRunlessInputPredicate,
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { chatThreadFollowups } from "@okouai/db/schema/chat-thread-followup";
import { command } from "ccstate";
import { and, desc, eq, not } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { writeDb$ } from "../external/db";
import { ownedThread } from "./chat-event-row-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import { visibleChatEventPredicate } from "./chat-event-visibility.service";
import {
  generateChatThreadFollowupFromContext,
  loadChatThreadRecommendedFollowupContext$,
} from "./chat-title.service";

interface FollowupRequest {
  readonly threadId: string;
  readonly userEventId: string;
  readonly userId: string;
  readonly orgId: string;
}

type FollowupResult =
  | { readonly kind: "not-found" }
  | {
      readonly kind: "followup";
      readonly response: ChatThreadFollowupResponse;
    };

const completedTerminal = alias(chatEvents, "followup_completed_terminal");

function emptyResponse(
  userEventId: string,
  status: "ineligible" | "unavailable",
): FollowupResult {
  return {
    kind: "followup",
    response: { userEventId, followup: null, status },
  };
}

function availableResponse(
  userEventId: string,
  followup: ChatThreadFollowup,
): FollowupResult {
  return {
    kind: "followup",
    response: { userEventId, followup, status: "available" },
  };
}

function storedFollowup(row: {
  readonly prompt: string;
  readonly kind: ChatThreadFollowup["kind"];
  readonly generationType: ChatThreadFollowup["generationType"] | null;
}): ChatThreadFollowup {
  return {
    prompt: row.prompt,
    kind: row.kind,
    ...(row.generationType === null
      ? {}
      : { generationType: row.generationType }),
  };
}

const storedFollowupSelection = Object.freeze({
  prompt: chatThreadFollowups.prompt,
  kind: chatThreadFollowups.kind,
  generationType: chatThreadFollowups.generationType,
});

/**
 * The key's turn: its `run.completed` position when the key is the thread's
 * latest visible user input and its run completed. A queued input has not
 * started a turn, so it does not replace the key it follows.
 */
const loadCompletedKeyTurn$ = command(
  async (
    { set },
    request: FollowupRequest,
    signal: AbortSignal,
  ): Promise<{ readonly completedSeqId: number } | null> => {
    const db = set(writeDb$);
    const [latest] = await db
      .select({
        id: chatEvents.id,
        eventType: chatEvents.eventType,
        completedSeqId: completedTerminal.seqId,
      })
      .from(chatEvents)
      .leftJoin(
        completedTerminal,
        and(
          eq(completedTerminal.runId, chatEvents.runId),
          chatEventTerminalPredicate(completedTerminal.eventType),
          eq(completedTerminal.eventType, "run.completed"),
          eq(completedTerminal.chatThreadId, chatEvents.chatThreadId),
        ),
      )
      .where(
        and(
          eq(chatEvents.chatThreadId, request.threadId),
          chatEventTypeIn([
            "input.prompt",
            "input.automation",
            "input.rejected",
          ]),
          not(
            chatEventRunlessInputPredicate(
              chatEvents.runId,
              chatEvents.eventType,
            ),
          ),
          visibleChatEventPredicate(),
        ),
      )
      .orderBy(desc(chatEvents.seqId))
      .limit(1);
    signal.throwIfAborted();
    if (
      !latest ||
      latest.id !== request.userEventId ||
      latest.eventType === "input.rejected" ||
      latest.completedSeqId === null
    ) {
      return null;
    }
    return { completedSeqId: latest.completedSeqId };
  },
);

/**
 * Suggests one follow-up for the thread's latest completed user input. The
 * first request for a key generates it from the conversation through that
 * turn; later requests for the same key return the stored suggestion.
 */
export const requestChatThreadFollowup$ = command(
  async (
    { set },
    request: FollowupRequest,
    signal: AbortSignal,
  ): Promise<FollowupResult> => {
    const db = set(writeDb$);
    const [thread] = await db
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(ownedThread(request.threadId, request.userId, request.orgId));
    signal.throwIfAborted();
    if (!thread) {
      return { kind: "not-found" };
    }

    const turn = await set(loadCompletedKeyTurn$, request, signal);
    if (!turn) {
      return emptyResponse(request.userEventId, "ineligible");
    }

    const storedFor = and(
      eq(chatThreadFollowups.userEventId, request.userEventId),
      eq(chatThreadFollowups.threadId, request.threadId),
    );
    const [stored] = await db
      .select(storedFollowupSelection)
      .from(chatThreadFollowups)
      .where(storedFor);
    signal.throwIfAborted();
    if (stored) {
      return availableResponse(request.userEventId, storedFollowup(stored));
    }

    const context = await set(
      loadChatThreadRecommendedFollowupContext$,
      { threadId: request.threadId, throughSeqId: turn.completedSeqId },
      signal,
    );
    const followup = await generateChatThreadFollowupFromContext(
      { messages: context, threadId: request.threadId },
      signal,
    );
    signal.throwIfAborted();
    if (!followup) {
      return emptyResponse(request.userEventId, "unavailable");
    }

    // Concurrent first requests for one key keep the first stored suggestion,
    // so every viewer of the turn sees the same one.
    const [inserted] = await db
      .insert(chatThreadFollowups)
      .values({
        userEventId: request.userEventId,
        threadId: request.threadId,
        prompt: followup.prompt,
        kind: followup.kind,
        generationType: followup.generationType ?? null,
      })
      .onConflictDoNothing({ target: chatThreadFollowups.userEventId })
      .returning(storedFollowupSelection);
    signal.throwIfAborted();
    if (inserted) {
      return availableResponse(request.userEventId, storedFollowup(inserted));
    }
    const [winner] = await db
      .select(storedFollowupSelection)
      .from(chatThreadFollowups)
      .where(storedFor);
    signal.throwIfAborted();
    return winner
      ? availableResponse(request.userEventId, storedFollowup(winner))
      : emptyResponse(request.userEventId, "unavailable");
  },
);
