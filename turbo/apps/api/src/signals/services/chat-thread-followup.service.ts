import type {
  ChatThreadFollowup,
  ChatThreadFollowupResponse,
} from "@okouai/api-contracts/contracts/chat-thread-followup";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatEventRunlessInputPredicate,
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import {
  chatThreadFollowupOmissions,
  chatThreadFollowups,
} from "@okouai/db/schema/chat-thread-followup";
import { command } from "ccstate";
import { and, desc, eq, not } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { singleton } from "../../lib/singleton";
import { writeDb$ } from "../external/db";
import { awaitWithSignal } from "../utils";
import { ownedThread } from "./chat-event-row-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import { visibleChatEventPredicate } from "./chat-event-visibility.service";
import {
  generateChatThreadFollowupFromContext,
  generateChatThreadFollowupV2FromContext,
  loadChatThreadRecommendedFollowupContext$,
  loadChatThreadRecommendedFollowupContextV2$,
} from "./chat-title.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";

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

interface InFlightFollowup {
  readonly promise: Promise<FollowupResult>;
  readonly controller: AbortController;
  waiters: number;
}

const inFlightFollowups = singleton(() => {
  return new Map<string, InFlightFollowup>();
});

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

async function runSingleFlightFollowup(
  key: string,
  signal: AbortSignal,
  execute: (sharedSignal: AbortSignal) => Promise<FollowupResult>,
): Promise<FollowupResult> {
  signal.throwIfAborted();
  const active = inFlightFollowups();
  let entry = active.get(key);
  if (!entry) {
    const controller = new AbortController();
    const created: InFlightFollowup = {
      controller,
      waiters: 0,
      promise: execute(controller.signal).finally(() => {
        if (active.get(key) === created) {
          active.delete(key);
        }
      }),
    };
    active.set(key, created);
    entry = created;
  }

  entry.waiters += 1;
  return await awaitWithSignal(entry.promise, signal).finally(() => {
    entry.waiters -= 1;
    if (entry.waiters === 0 && signal.aborted) {
      entry.controller.abort(signal.reason);
    }
  });
}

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
  ): Promise<{
    readonly completedSeqId: number;
    readonly runId: string | null;
  } | null> => {
    const db = set(writeDb$);
    const [latest] = await db
      .select({
        id: chatEvents.id,
        eventType: chatEvents.eventType,
        runId: chatEvents.runId,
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
    return {
      completedSeqId: latest.completedSeqId,
      runId: latest.runId,
    };
  },
);

const loadStoredFollowupOrOmission$ = command(
  async (
    { set },
    request: Pick<FollowupRequest, "threadId" | "userEventId">,
    signal: AbortSignal,
  ): Promise<FollowupResult | null> => {
    const db = set(writeDb$);
    const [stored] = await db
      .select(storedFollowupSelection)
      .from(chatThreadFollowups)
      .where(
        and(
          eq(chatThreadFollowups.userEventId, request.userEventId),
          eq(chatThreadFollowups.threadId, request.threadId),
        ),
      );
    signal.throwIfAborted();
    if (stored) {
      return availableResponse(request.userEventId, storedFollowup(stored));
    }
    const [omitted] = await db
      .select({ userEventId: chatThreadFollowupOmissions.userEventId })
      .from(chatThreadFollowupOmissions)
      .where(
        and(
          eq(chatThreadFollowupOmissions.userEventId, request.userEventId),
          eq(chatThreadFollowupOmissions.threadId, request.threadId),
        ),
      );
    signal.throwIfAborted();
    if (omitted) {
      return emptyResponse(request.userEventId, "unavailable");
    }
    return null;
  },
);

const persistFollowup$ = command(
  async (
    { set },
    args: {
      readonly threadId: string;
      readonly userEventId: string;
      readonly followup: ChatThreadFollowup;
    },
    signal: AbortSignal,
  ): Promise<FollowupResult> => {
    const db = set(writeDb$);
    const storedFor = and(
      eq(chatThreadFollowups.userEventId, args.userEventId),
      eq(chatThreadFollowups.threadId, args.threadId),
    );
    // Concurrent first requests across instances keep the first stored
    // suggestion, so every viewer of the turn sees the same one.
    const [inserted] = await db
      .insert(chatThreadFollowups)
      .values({
        userEventId: args.userEventId,
        threadId: args.threadId,
        prompt: args.followup.prompt,
        kind: args.followup.kind,
        generationType: args.followup.generationType ?? null,
      })
      .onConflictDoNothing({ target: chatThreadFollowups.userEventId })
      .returning(storedFollowupSelection);
    signal.throwIfAborted();
    if (inserted) {
      return availableResponse(args.userEventId, storedFollowup(inserted));
    }
    const [winner] = await db
      .select(storedFollowupSelection)
      .from(chatThreadFollowups)
      .where(storedFor);
    signal.throwIfAborted();
    return winner
      ? availableResponse(args.userEventId, storedFollowup(winner))
      : emptyResponse(args.userEventId, "unavailable");
  },
);

const generateAndPersistFollowup$ = command(
  async (
    { set },
    args: {
      readonly request: FollowupRequest;
      readonly turn: {
        readonly completedSeqId: number;
        readonly runId: string | null;
      };
      readonly useV2: boolean;
    },
    signal: AbortSignal,
  ): Promise<FollowupResult> => {
    const cached = await set(
      loadStoredFollowupOrOmission$,
      args.request,
      signal,
    );
    if (cached) {
      return cached;
    }

    if (args.useV2) {
      const context = await set(
        loadChatThreadRecommendedFollowupContextV2$,
        {
          threadId: args.request.threadId,
          userId: args.request.userId,
          orgId: args.request.orgId,
          runId: args.turn.runId,
          throughSeqId: args.turn.completedSeqId,
        },
        signal,
      );
      if (!context) {
        return emptyResponse(args.request.userEventId, "unavailable");
      }
      const outcome = await generateChatThreadFollowupV2FromContext(
        { context, threadId: args.request.threadId },
        signal,
      );
      signal.throwIfAborted();
      if (outcome.kind === "none") {
        const db = set(writeDb$);
        await db
          .insert(chatThreadFollowupOmissions)
          .values({
            userEventId: args.request.userEventId,
            threadId: args.request.threadId,
          })
          .onConflictDoNothing({
            target: chatThreadFollowupOmissions.userEventId,
          });
        signal.throwIfAborted();
        return emptyResponse(args.request.userEventId, "unavailable");
      }
      if (outcome.kind === "unavailable") {
        return emptyResponse(args.request.userEventId, "unavailable");
      }
      return await set(
        persistFollowup$,
        {
          threadId: args.request.threadId,
          userEventId: args.request.userEventId,
          followup: outcome.followup,
        },
        signal,
      );
    }

    const context = await set(
      loadChatThreadRecommendedFollowupContext$,
      {
        threadId: args.request.threadId,
        throughSeqId: args.turn.completedSeqId,
      },
      signal,
    );
    const followup = await generateChatThreadFollowupFromContext(
      { messages: context, threadId: args.request.threadId },
      signal,
    );
    signal.throwIfAborted();
    if (!followup) {
      return emptyResponse(args.request.userEventId, "unavailable");
    }
    return await set(
      persistFollowup$,
      {
        threadId: args.request.threadId,
        userEventId: args.request.userEventId,
        followup,
      },
      signal,
    );
  },
);

/**
 * Suggests one follow-up for the thread's latest completed user input. The
 * first request for a key generates it from the conversation through that
 * turn; later requests for the same key return the stored suggestion (or cached
 * intentional omission). Concurrent in-process requests share one flight.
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

    const stored = await set(loadStoredFollowupOrOmission$, request, signal);
    if (stored) {
      return stored;
    }

    const featureSwitchContext = await set(
      loadUserFeatureSwitchContext$,
      request.orgId,
      request.userId,
      signal,
    );
    const useV2 = isFeatureEnabled(
      FeatureSwitchKey.ChatFollowupV2,
      featureSwitchContext,
    );

    const flightKey = `${request.threadId}:${request.userEventId}:${useV2 ? "v2" : "v1"}`;
    return await runSingleFlightFollowup(flightKey, signal, (sharedSignal) => {
      return set(
        generateAndPersistFollowup$,
        { request, turn, useV2 },
        sharedSignal,
      );
    });
  },
);
