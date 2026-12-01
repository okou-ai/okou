import type {
  ChatResponseFeedbackRating,
  ChatResponseFeedbackReason,
} from "@okouai/api-contracts/contracts/chat-response-feedback";
import { sql } from "drizzle-orm";
import {
  check,
  index,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

import { chatThreads } from "./chat-thread";

export const chatResponseFeedback = pgTable(
  "chat_response_feedback",
  {
    userId: text("user_id").notNull(),
    threadId: uuid("thread_id")
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    eventId: uuid("event_id").notNull(),
    rating: text("rating").$type<ChatResponseFeedbackRating>().notNull(),
    reasons: text("reasons")
      .array()
      .$type<ChatResponseFeedbackReason[]>()
      .notNull(),
    comment: text("comment").notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
    updatedAt: timestamp("updated_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      primaryKey({ columns: [table.userId, table.eventId] }),
      index("chat_response_feedback_thread_user_idx").on(
        table.threadId,
        table.userId,
      ),
      check(
        "chat_response_feedback_rating_check",
        sql`${table.rating} IN ('up', 'down')`,
      ),
      check(
        "chat_response_feedback_reasons_check",
        sql`${table.reasons} <@ ARRAY['inaccurate', 'instructions', 'incomplete', 'formatting', 'slow', 'other']::text[]`,
      ),
      check(
        "chat_response_feedback_comment_check",
        sql`char_length(${table.comment}) <= 2000`,
      ),
    ];
  },
);
