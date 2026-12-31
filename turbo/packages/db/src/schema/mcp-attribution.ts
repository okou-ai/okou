import { pgTable, primaryKey, text, timestamp } from "drizzle-orm/pg-core";

// A signup can precede a grant in a different workspace. Each fact belongs
// to the account and can be recorded only once, even across concurrent POSTs.
export const mcpAttribution = pgTable(
  "mcp_attribution",
  {
    userId: text("user_id").notNull(),
    stage: text("stage", { enum: ["signup", "authorized"] }).notNull(),
    clientIdHash: text("client_id_hash").notNull(),
    recordedAt: timestamp("recorded_at", { withTimezone: true }).notNull(),
  },
  (table) => {
    return [primaryKey({ columns: [table.userId, table.stage] })];
  },
);
