import { index, pgTable, text, timestamp, uuid } from "drizzle-orm/pg-core";

// Short-lived handoff between the streaming request and a separate Run.
// The API owns the assistant event ID. Never store the unsent user text here.
export const chatInstant = pgTable(
  "chat_instant",
  {
    inputId: uuid("input_id").primaryKey(),
    eventId: uuid("event_id").notNull(),
    threadId: uuid("thread_id").notNull(),
    orgId: text("org_id").notNull(),
    userId: text("user_id").notNull(),
    promptHash: text("prompt_hash").notNull(),
    // Null is still generating. Empty means no complete answer is available.
    answer: text("answer"),
    expiresAt: timestamp("expires_at", { withTimezone: true }).notNull(),
  },
  (t) => {
    return [index("chat_instant_expires").on(t.expiresAt)];
  },
);
