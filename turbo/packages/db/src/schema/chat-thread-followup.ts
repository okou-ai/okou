import { sql } from "drizzle-orm";
import {
  check,
  index,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";

import { chatThreads } from "./chat-thread";

// Retain both event-keyed tables for older API builds during rollout and rollback.
// Current builds store the latest result in last_thread_run_meta.followup.
export const chatThreadFollowups = pgTable(
  "chat_thread_followups",
  {
    userEventId: uuid("user_event_id").primaryKey(),
    threadId: uuid("thread_id")
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    prompt: text("prompt").notNull(),
    kind: text("kind")
      .$type<"talk" | "generate" | "workflow" | "email">()
      .notNull(),
    generationType: text("generation_type").$type<
      "image" | "presentation" | "website"
    >(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("chat_thread_followups_thread_idx").on(table.threadId),
      check(
        "chat_thread_followups_kind_check",
        sql`${table.kind} IN ('talk', 'generate', 'workflow', 'email')`,
      ),
      check(
        "chat_thread_followups_generation_type_check",
        sql`${table.generationType} IS NULL OR (${table.kind} = 'generate' AND ${table.generationType} IN ('image', 'presentation', 'website'))`,
      ),
      check(
        "chat_thread_followups_prompt_check",
        sql`char_length(${table.prompt}) BETWEEN 1 AND 2000`,
      ),
    ];
  },
);

export const chatThreadFollowupOmissions = pgTable(
  "chat_thread_followup_omissions",
  {
    userEventId: uuid("user_event_id").primaryKey(),
    threadId: uuid("thread_id")
      .references(
        () => {
          return chatThreads.id;
        },
        { onDelete: "cascade" },
      )
      .notNull(),
    createdAt: timestamp("created_at").defaultNow().notNull(),
  },
  (table) => {
    return [
      index("chat_thread_followup_omissions_thread_idx").on(table.threadId),
    ];
  },
);
