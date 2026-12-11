import type {
  ChatResponseFeedback,
  ChatResponseFeedbackRequest,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatResponseFeedback,
  chatResponseFeedbackRating,
} from "@okouai/db/schema/chat-response-feedback";
import { command, computed, type Computed } from "ccstate";
import { and, asc, eq, exists, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";

import { nowDateSql } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { ownedThread } from "./chat-event-row-read.service";

interface FeedbackThreadOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly threadId: string;
}

interface FeedbackTarget extends FeedbackThreadOwner {
  readonly runId: string;
}

const feedbackSelection = Object.freeze({
  runId: chatResponseFeedback.runId,
  rating: chatResponseFeedback.rating,
  reasons: chatResponseFeedback.reasons,
  comment: chatResponseFeedback.comment,
});

function ownedFeedbackRun(owner: FeedbackTarget) {
  return and(
    ownedThread(owner.threadId, owner.userId, owner.orgId),
    exists(
      new QueryBuilder()
        .select({ id: chatEvents.id })
        .from(chatEvents)
        .where(
          and(
            eq(chatEvents.chatThreadId, chatThreads.id),
            eq(chatEvents.runId, owner.runId),
            eq(chatEvents.userId, owner.userId),
            eq(chatEvents.orgId, owner.orgId),
          ),
        ),
    ),
  );
}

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
        asc(chatResponseFeedback.runId),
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
            runId: sql`${args.runId}::uuid`
              .mapWith(chatResponseFeedback.runId)
              .as("run_id"),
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
          .where(ownedFeedbackRun(args)),
      )
      .onConflictDoUpdate({
        target: [chatResponseFeedback.userId, chatResponseFeedback.runId],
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
    const db = set(writeDb$);
    const run = db
      .$with("owned_feedback_run")
      .as(
        db
          .select({
            id: sql`${owner.runId}::uuid`
              .mapWith(chatResponseFeedback.runId)
              .as("id"),
          })
          .from(chatThreads)
          .where(ownedFeedbackRun(owner)),
      );
    const removed = db.$with("removed_response_feedback").as(
      db
        .delete(chatResponseFeedback)
        .where(
          and(
            eq(chatResponseFeedback.userId, owner.userId),
            eq(chatResponseFeedback.threadId, owner.threadId),
            eq(chatResponseFeedback.runId, owner.runId),
            exists(db.select({ id: run.id }).from(run)),
          ),
        )
        .returning({ runId: chatResponseFeedback.runId }),
    );
    const [response] = await db
      .with(run, removed)
      .select({ id: run.id })
      .from(run)
      .leftJoin(removed, eq(removed.runId, run.id));
    signal.throwIfAborted();
    return response !== undefined;
  },
);
