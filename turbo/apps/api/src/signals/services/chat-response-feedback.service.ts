import type {
  ChatResponseFeedback,
  ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatResponseFeedback,
  chatResponseFeedbackRating,
} from "@okouai/db/schema/chat-response-feedback";
import { command, computed, type Computed } from "ccstate";
import { and, asc, eq, exists, sql } from "drizzle-orm";

import { nowDateSql } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { ownedThread } from "./chat-event-row-read.service";
import { loadSelectedChatMessageRows$ } from "./shared-thread.service";

interface FeedbackThreadOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly threadId: string;
}

interface FeedbackTarget extends FeedbackThreadOwner {
  readonly eventId: string;
}

const feedbackSelection = Object.freeze({
  eventId: chatResponseFeedback.eventId,
  rating: chatResponseFeedback.rating,
  reasons: chatResponseFeedback.reasons,
  comment: chatResponseFeedback.comment,
});

const isOwnedResponseTarget$ = command(
  async (
    { get, set },
    owner: FeedbackTarget,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const [thread] = await get(db$)
      .select({ id: chatThreads.id })
      .from(chatThreads)
      .where(ownedThread(owner.threadId, owner.userId, owner.orgId))
      .limit(1);
    signal.throwIfAborted();
    if (!thread) {
      return false;
    }
    const [response] = await set(
      loadSelectedChatMessageRows$,
      { threadId: thread.id, selectedEventIds: [owner.eventId] },
      signal,
    );
    return response?.eventType === "output.message";
  },
);

export function chatResponseFeedbackForThread(
  owner$: Computed<FeedbackThreadOwner>,
): Computed<Promise<ChatResponseFeedback[] | null>> {
  return computed(async (get) => {
    const owner = get(owner$);
    const rows = await get(db$)
      .select({ threadId: chatThreads.id, feedback: feedbackSelection })
      .from(chatThreads)
      .leftJoin(
        chatResponseFeedback,
        and(
          eq(chatResponseFeedback.threadId, chatThreads.id),
          eq(chatResponseFeedback.userId, owner.userId),
        ),
      )
      .where(ownedThread(owner.threadId, owner.userId, owner.orgId))
      .orderBy(
        asc(chatResponseFeedback.createdAt),
        asc(chatResponseFeedback.eventId),
      );
    if (rows.length === 0) {
      return null;
    }
    return rows.flatMap((row) => {
      return row.feedback === null ? [] : [row.feedback];
    });
  });
}

export const upsertChatResponseFeedback$ = command(
  async (
    { set },
    args: FeedbackTarget & { readonly feedback: ChatResponseFeedbackRequest },
    signal: AbortSignal,
  ): Promise<ChatResponseFeedback | null> => {
    if (!(await set(isOwnedResponseTarget$, args, signal))) {
      return null;
    }
    const db = set(writeDb$);
    const [feedback] = await db
      .insert(chatResponseFeedback)
      .select(
        db
          .select({
            userId: sql`${args.userId}::text`
              .mapWith(chatResponseFeedback.userId)
              .as("user_id"),
            threadId: chatThreads.id,
            eventId: sql`${args.eventId}::uuid`
              .mapWith(chatResponseFeedback.eventId)
              .as("event_id"),
            rating:
              sql`${args.feedback.rating}::${sql.identifier(chatResponseFeedbackRating.enumName)}`
                .mapWith(chatResponseFeedback.rating)
                .as("rating"),
            reasons:
              sql`${sql.param(args.feedback.reasons, chatResponseFeedback.reasons)}::text[]`
                .mapWith(chatResponseFeedback.reasons)
                .as("reasons"),
            comment: sql`${args.feedback.comment}::text`
              .mapWith(chatResponseFeedback.comment)
              .as("comment"),
            createdAt: nowDateSql()
              .mapWith(chatResponseFeedback.createdAt)
              .as("created_at"),
            updatedAt: nowDateSql()
              .mapWith(chatResponseFeedback.updatedAt)
              .as("updated_at"),
          })
          .from(chatThreads)
          .where(ownedThread(args.threadId, args.userId, args.orgId)),
      )
      .onConflictDoUpdate({
        target: [chatResponseFeedback.userId, chatResponseFeedback.eventId],
        set: {
          rating: args.feedback.rating,
          reasons: args.feedback.reasons,
          comment: args.feedback.comment,
          updatedAt: nowDateSql(),
        },
      })
      .returning(feedbackSelection);
    signal.throwIfAborted();
    return feedback ?? null;
  },
);

export const removeChatResponseFeedback$ = command(
  async (
    { set },
    owner: FeedbackTarget,
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (!(await set(isOwnedResponseTarget$, owner, signal))) {
      return false;
    }
    const db = set(writeDb$);
    const thread = db.$with("owned_feedback_thread").as(
      db
        .select({ id: chatThreads.id })
        .from(chatThreads)
        .where(ownedThread(owner.threadId, owner.userId, owner.orgId)),
    );
    const removed = db.$with("removed_response_feedback").as(
      db
        .delete(chatResponseFeedback)
        .where(
          and(
            eq(chatResponseFeedback.userId, owner.userId),
            eq(chatResponseFeedback.threadId, owner.threadId),
            eq(chatResponseFeedback.eventId, owner.eventId),
            exists(db.select({ id: thread.id }).from(thread)),
          ),
        )
        .returning({ threadId: chatResponseFeedback.threadId }),
    );
    const [response] = await db
      .with(thread, removed)
      .select({ id: thread.id })
      .from(thread)
      .leftJoin(removed, eq(removed.threadId, thread.id));
    signal.throwIfAborted();
    return response !== undefined;
  },
);
