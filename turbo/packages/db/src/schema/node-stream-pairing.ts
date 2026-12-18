import {
  index,
  integer,
  pgTable,
  text,
  timestamp,
  uuid,
} from "drizzle-orm/pg-core";
import { computerUseHosts } from "./computer-use-host";

// A grant for one interactive stream. No plaintext pairing key is stored.
export const nodeStreamPairings = pgTable(
  "node_stream_pairings",
  {
    ticketId: text("ticket_id").primaryKey(),
    hostId: uuid("host_id")
      .notNull()
      .references(
        () => {
          return computerUseHosts.id;
        },
        { onDelete: "cascade" },
      ),
    generation: integer("generation").notNull(),
    expiresAt: timestamp("expires_at").notNull(),
  },
  (t) => {
    return [index("node_stream_pairings_expiry").on(t.expiresAt)];
  },
);
