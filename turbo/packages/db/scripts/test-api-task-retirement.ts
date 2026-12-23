import assert from "node:assert/strict";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

export async function validateApiTaskRetirement(
  databaseUrl: string,
  migrationMillis: number,
) {
  const sql = postgres(databaseUrl, { max: 1 });
  const retire = () => {
    return applyPendingMigrations(sql, { beforeMillis: migrationMillis + 1 });
  };
  try {
    await applyPendingMigrations(sql, { beforeMillis: migrationMillis });
    await sql`INSERT INTO api_tasks (kind, task_key, attempt, available_at, failed_at)
      VALUES ('terminal-delivery', 'retry', 1, now() + interval '1 day', NULL),
             ('terminal-delivery', 'failed', 3, now(), now())`;

    // A delayed retry still owns work, even when nothing is due.
    await assert.rejects(retire, { code: "55000" });
    await sql`UPDATE api_tasks SET completed_at = now() WHERE task_key = 'retry'`;

    await sql`CREATE FUNCTION receipt_count_fixture() RETURNS bigint LANGUAGE sql
      AS 'SELECT count(*) FROM public.api_tasks'`;
    await assert.rejects(retire, { code: "2BP01" });
    await sql`DROP FUNCTION receipt_count_fixture()`;

    await sql`CREATE TRIGGER receipt_trigger_fixture BEFORE UPDATE ON api_tasks
      FOR EACH ROW EXECUTE FUNCTION suppress_redundant_updates_trigger()`;
    await assert.rejects(retire, { code: "2BP01" });
    await sql`DROP TRIGGER receipt_trigger_fixture ON api_tasks`;

    await sql`CREATE VIEW receipt_view_fixture AS SELECT task_key FROM api_tasks`;
    await assert.rejects(retire, { code: "2BP01" });
    const [before] = await sql`SELECT
      (SELECT count(*)::int FROM receipt_view_fixture) AS receipts,
      EXISTS (SELECT FROM drizzle.__drizzle_migrations WHERE created_at = ${migrationMillis}) AS journaled`;
    assert.deepEqual(before, { receipts: 2, journaled: false });
    await sql`DROP VIEW receipt_view_fixture`;

    await retire();
    const [after] = await sql`SELECT
      to_regclass('public.api_tasks') AS receipts,
      EXISTS (SELECT FROM drizzle.__drizzle_migrations WHERE created_at = ${migrationMillis}) AS journaled`;
    assert.deepEqual(after, { receipts: null, journaled: true });
  } finally {
    await sql.end();
  }
}
