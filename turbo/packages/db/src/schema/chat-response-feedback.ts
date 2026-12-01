import type { ChatResponseFeedbackReason } from "@okouai/api-contracts/contracts/chat-response-feedback";
import { sql } from "drizzle-orm";
import {
  check,
  index,
  pgEnum,
  pgTable,
  primaryKey,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

import { agentRuns } from "./agent-run";
import { chatThreads } from "./chat-thread";

export const chatResponseFeedbackRating = pgEnum(
  "chat_response_feedback_rating",
  ["up", "down"],
);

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
    runId: uuid("run_id")
      .references(
        () => {
          return agentRuns.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    rating: chatResponseFeedbackRating("rating").notNull(),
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
      primaryKey({ columns: [table.userId, table.runId] }),
      index("chat_response_feedback_run_idx").on(table.runId),
      index("chat_response_feedback_thread_user_idx").on(
        table.threadId,
        table.userId,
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
