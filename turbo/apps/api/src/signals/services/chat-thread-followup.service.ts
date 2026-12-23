import type { ChatThreadFollowupResponse } from "@okouai/api-contracts/contracts/chat-thread-followup";
import type { LastThreadRunFollowup } from "@okouai/db/jsonb-contracts/chat-thread";
import { FREE_PRESENTATION_SLIDE_LIMIT } from "@okouai/core/presentation-generation-instructions";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatEventRunlessInputPredicate,
  chatEvents,
  chatEventTerminalPredicate,
} from "@okouai/db/schema/chat-event";
import { lastThreadRunMeta as meta } from "@okouai/db/schema/last-thread-run-meta";
import { command } from "ccstate";
import { and, desc, eq, isNull, ne, not, or, sql } from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
import { db$, writeDb$ } from "../external/db";
import { ownedThread } from "./chat-event-row-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";
import { visibleChatEventPredicate } from "./chat-event-visibility.service";
import {
  generateChatThreadFollowupFromContext,
  loadChatThreadRecommendedFollowupContext$,
} from "./chat-title.service";
import { openRouterKey$ } from "./openrouter-key";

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

function emptyResponse(
  userEventId: string,
  status: "ineligible" | "unavailable",
): FollowupResult {
  return {
    kind: "followup",
    response: { userEventId, followup: null, status },
  };
}

function storedResponse(
  userEventId: string,
  result: LastThreadRunFollowup["result"],
): FollowupResult {
  if (result.kind === "none") {
    return emptyResponse(userEventId, "unavailable");
  }
  return {
    kind: "followup",
    response: { userEventId, followup: result, status: "available" },
  };
}

const completed = alias(chatEvents, "followup_completed_terminal");

// Pick the latest visible input before checking the requested event or completion.
// A queued input has not started a turn. A running or rejected one supersedes it.
function followupTurn(request: FollowupRequest) {
  const qb = new QueryBuilder();
  const latest = qb
    .select({
      id: chatEvents.id,
      threadId: chatEvents.chatThreadId,
      eventType: chatEvents.eventType,
      runId: chatEvents.runId,
    })
    .from(chatEvents)
    .where(
      and(
        eq(chatEvents.chatThreadId, request.threadId),
        chatEventTypeIn(["input.prompt", "input.automation", "input.rejected"]),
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
    .limit(1)
    .as("latest_input");

  return qb
    .select({
      threadId: chatThreads.id,
      userId: chatThreads.userId,
      orgId: chatThreads.orgId,
      runId: completed.runId,
      completedSeqId: completed.seqId,
    })
    .from(chatThreads)
    .leftJoin(
      latest,
      and(
        eq(latest.threadId, chatThreads.id),
        eq(latest.id, request.userEventId),
        ne(latest.eventType, "input.rejected"),
      ),
    )
    .leftJoin(
      completed,
      and(
        eq(completed.runId, latest.runId),
        chatEventTerminalPredicate(completed.eventType),
        eq(completed.eventType, "run.completed"),
        eq(completed.chatThreadId, chatThreads.id),
      ),
    )
    .where(ownedThread(request.threadId, request.userId, request.orgId))
    .as("followup_turn");
}

const loadFollowup$ = command(
  async (
    { get },
    request: FollowupRequest,
    signal: AbortSignal,
  ): Promise<
    | FollowupResult
    | {
        readonly kind: "generate";
        readonly runId: string;
        readonly completedSeqId: number;
        readonly presentationSlideLimit: number | null;
      }
  > => {
    const turn = followupTurn(request);
    const [row] = await get(db$)
      .select({
        runId: turn.runId,
        completedSeqId: turn.completedSeqId,
        lastRunId: meta.lastRunId,
        followup: meta.followup,
        planKey: orgPlanEntitlements.planKey,
      })
      .from(turn)
      .leftJoin(orgPlanEntitlements, eq(orgPlanEntitlements.orgId, turn.orgId))
      .leftJoin(meta, eq(meta.chatThreadId, turn.threadId));
    signal.throwIfAborted();
    if (!row) {
      return { kind: "not-found" };
    }
    const { runId, completedSeqId, lastRunId, followup } = row;
    if (
      !runId ||
      completedSeqId === null ||
      (lastRunId !== null && lastRunId !== runId)
    ) {
      return emptyResponse(request.userEventId, "ineligible");
    }
    const presentationSlideLimit =
      row.planKey === "limited-free-1" ? FREE_PRESENTATION_SLIDE_LIMIT : null;
    if (followup?.runId === runId) {
      // A paid workspace may have downgraded since the suggestion was saved.
      if (
        presentationSlideLimit !== null &&
        followup.result.kind === "generate" &&
        followup.result.generationType === "presentation" &&
        followup.presentationSlideLimit !== presentationSlideLimit
      ) {
        return emptyResponse(request.userEventId, "unavailable");
      }
      return storedResponse(request.userEventId, followup.result);
    }
    return { kind: "generate", runId, completedSeqId, presentationSlideLimit };
  },
);

export const requestChatThreadFollowup$ = command(
  async (
    { get, set },
    request: FollowupRequest,
    signal: AbortSignal,
  ): Promise<FollowupResult> => {
    const turn = await set(loadFollowup$, request, signal);
    if (turn.kind !== "generate") {
      return turn;
    }

    const context = await set(
      loadChatThreadRecommendedFollowupContext$,
      {
        threadId: request.threadId,
        userId: request.userId,
        orgId: request.orgId,
        runId: turn.runId,
        throughSeqId: turn.completedSeqId,
      },
      signal,
    );
    if (!context) {
      return emptyResponse(request.userEventId, "unavailable");
    }
    const key = await get(openRouterKey$);
    signal.throwIfAborted();
    const outcome = await generateChatThreadFollowupFromContext(
      key,
      {
        context,
        threadId: request.threadId,
        presentationSlideLimit: turn.presentationSlideLimit,
      },
      signal,
    );
    signal.throwIfAborted();
    if (outcome.kind === "unavailable") {
      return emptyResponse(request.userEventId, "unavailable");
    }

    // Requests own their model calls. Recheck the latest input after generation,
    // then let the first suggestion or explicit omission win the same slot.
    const followup: LastThreadRunFollowup = {
      runId: turn.runId,
      result: outcome.kind === "none" ? outcome : outcome.followup,
      ...(turn.presentationSlideLimit !== null &&
      outcome.kind === "followup" &&
      outcome.followup.generationType === "presentation"
        ? { presentationSlideLimit: turn.presentationSlideLimit }
        : {}),
    };
    const db = set(writeDb$);
    const current = followupTurn(request);
    const source = db
      .select({
        threadId: current.threadId,
        userId: current.userId,
        orgId: current.orgId,
        followup: sql`${sql.param(followup, meta.followup)}::jsonb`.mapWith(
          meta.followup,
        ),
      })
      .from(current)
      .where(eq(current.runId, turn.runId));

    // Threads predating terminal metadata can have no row. Only populate the
    // follow-up and ownership fields, preserving any activity and runner hints.
    const { rowCount } = await db.execute(sql`
      INSERT INTO ${meta} (chat_thread_id, user_id, org_id, followup)
      ${source}
      ON CONFLICT (chat_thread_id) DO UPDATE SET followup = EXCLUDED.followup
      WHERE ${or(isNull(meta.lastRunId), eq(meta.lastRunId, turn.runId))}
        AND (${meta.followup}->>'runId') IS DISTINCT FROM ${turn.runId}::text
    `);
    signal.throwIfAborted();
    if (rowCount) {
      return storedResponse(request.userEventId, followup.result);
    }

    const winner = await set(loadFollowup$, request, signal);
    return winner.kind === "generate"
      ? emptyResponse(request.userEventId, "ineligible")
      : winner;
  },
);
