import { integer, pgTable } from "drizzle-orm/pg-core";
import { userColumns } from "../columns/user";

export const users = pgTable("users", {
  ...userColumns(),
  // Outgoing Drizzle user upserts still name this column.
  freeMemberInvitationAttempts: integer("free_member_invitation_attempts")
    .notNull()
    .default(0),
});
