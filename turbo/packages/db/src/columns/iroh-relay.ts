import { boolean, text, uuid } from "drizzle-orm/pg-core";

export function irohRelayNodeColumns() {
  return {
    id: uuid("id").defaultRandom().primaryKey(),
    hostname: text("hostname").notNull().unique(),
    scope: text("scope").notNull(),
    enabled: boolean("enabled").notNull().default(false),
  };
}
