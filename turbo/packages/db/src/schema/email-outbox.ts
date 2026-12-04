import { pgTable, index, uniqueIndex } from "drizzle-orm/pg-core";
import { emailOutboxColumns } from "../columns/email-outbox";

/**
 * Retired: outbound email delivery now calls Resend directly without persisting
 * outbox rows. Retained physically for one release so the outgoing API drains
 * safely before a follow-up migration drops the table.
 */
export const emailOutbox = pgTable(
  "email_outbox",
  emailOutboxColumns(),
  (table) => {
    return [
      // Drain query: pending items ready to send, FIFO order
      index("email_outbox_drain_idx").on(
        table.status,
        table.nextRetryAt,
        table.createdAt,
      ),
      // TTL cleanup
      index("email_outbox_created_at_idx").on(table.createdAt),
      // Two rows must never replay each other's provider request. Unprepared
      // rows keep a NULL key, which PostgreSQL treats as distinct.
      uniqueIndex("email_outbox_provider_idempotency_key_unique").on(
        table.providerIdempotencyKey,
      ),
    ];
  },
);
