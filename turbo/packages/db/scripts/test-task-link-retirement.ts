import assert from "node:assert/strict";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

export async function validateTaskLinkRetirement(
  databaseUrl: string,
  migrationMillis: number,
) {
  const sql = postgres(databaseUrl, { max: 1 });
  const retire = () => {
    return applyPendingMigrations(sql, { beforeMillis: migrationMillis + 1 });
  };
  try {
    await applyPendingMigrations(sql, { beforeMillis: migrationMillis });
    await sql`INSERT INTO marketing_content_grants (resource_type, resource_hash, subject)
      VALUES ('manifest', repeat('a', 64), 'user:retirement-fixture')`;
    await sql`CREATE FUNCTION task_link_reader_fixture() RETURNS bigint LANGUAGE sql
      AS 'SELECT count(*) FROM public.marketing_content_grants'`;
    await assert.rejects(retire, { code: "2BP01" });
    await sql`DROP FUNCTION task_link_reader_fixture()`;

    // A dependency on the second table must roll back the first drop.
    await sql`CREATE VIEW task_limit_fixture AS SELECT * FROM marketing_handoff_limits`;
    await assert.rejects(retire, { code: "2BP01" });
    const rows = await sql`SELECT subject FROM marketing_content_grants
      WHERE subject = 'user:retirement-fixture'`;
    assert.equal(rows.length, 1);
    await sql`DROP VIEW task_limit_fixture`;
    await retire();
  } finally {
    await sql.end();
  }
}
