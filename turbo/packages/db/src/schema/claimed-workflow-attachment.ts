import { index, pgTable, primaryKey, text, uuid } from "drizzle-orm/pg-core";

/**
 * Retired: runs execute content bundles, so nothing claims attachment packages
 * and no application code reads or writes this table. Its Run foreign key is
 * dropped so history deletion no longer needs a guard. The physical table stays
 * until the API releases that still issue those statements have drained; a
 * later release drops it.
 */
export const claimedWorkflowAttachments = pgTable(
  "claimed_workflow_attachments",
  {
    runId: uuid("run_id").notNull(),
    orgId: text("org_id").notNull(),
    objectKey: text("object_key").notNull(),
  },
  (table) => {
    return [
      primaryKey({ columns: [table.runId, table.objectKey] }),
      index("claimed_workflow_attachments_object_idx").on(
        table.orgId,
        table.objectKey,
      ),
    ];
  },
);
