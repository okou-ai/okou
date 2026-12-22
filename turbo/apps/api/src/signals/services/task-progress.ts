import { apiTasks } from "@okouai/db/schema/api-task";
import { sql, type SQL } from "drizzle-orm";

// A failed Run refreshes its creation fact again. Keep that terminal receipt
// independent of the earlier admission receipt for the very same fact ID.
export const admissionKind = "refresh-workflow-admission";
export const terminalKind = "refresh-workflow-progress";
const getStartedKind = "refresh-get-started-progress";
export const progressKinds = [
  admissionKind,
  terminalKind,
  getStartedKind,
] as const;

export function insertProgress(
  kind: (typeof progressKinds)[number],
  source: SQL,
) {
  return sql`INSERT INTO ${apiTasks} (kind, task_key)
    SELECT ${kind}, source.id::text FROM (${source}) AS source
    ON CONFLICT (kind, task_key) DO NOTHING RETURNING ${apiTasks.taskKey}`;
}

/** Only the source rows accepted by this statement can schedule a refresh. */
export function getStartedProgressInsert(source: string) {
  return insertProgress(
    getStartedKind,
    sql`SELECT id FROM ${sql.identifier(source)}`,
  );
}
