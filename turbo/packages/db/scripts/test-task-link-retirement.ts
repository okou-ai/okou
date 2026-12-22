import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

export async function validateTaskLinkRetirement(
  databaseUrl: string,
  migrationMillis: number,
) {
  const migration = await readFile(
    new URL(
      "../src/migrations/1820_retire_task_link_storage.sql",
      import.meta.url,
    ),
    "utf8",
  );
  const tables = [...migration.matchAll(/^DROP TABLE "([a-z_]+)" RESTRICT;/gm)];
  assert.equal(tables.length, 2);
  const grants = tables[0]?.[1];
  const limits = tables[1]?.[1];
  assert.ok(grants && limits);
  const sql = postgres(databaseUrl, { max: 1 });
  const retire = () => {
    return applyPendingMigrations(sql, { beforeMillis: migrationMillis + 1 });
  };
  try {
    await applyPendingMigrations(sql, { beforeMillis: migrationMillis });
    await sql`INSERT INTO ${sql(grants)} (resource_type, resource_hash, subject)
      VALUES ('manifest', repeat('a', 64), 'user:retirement-fixture')`;
    await sql`CREATE FUNCTION task_link_reader_fixture() RETURNS bigint LANGUAGE sql
      AS $$SELECT count(*) FROM public.${sql(grants)}$$`;
    await assert.rejects(retire, { code: "2BP01" });
    await sql`DROP FUNCTION task_link_reader_fixture()`;

    // A dependency on the second table must roll back the first drop.
    await sql`CREATE VIEW task_limit_fixture AS SELECT * FROM ${sql(limits)}`;
    await assert.rejects(retire, { code: "2BP01" });
    const rows = await sql`SELECT subject FROM ${sql(grants)}
      WHERE subject = 'user:retirement-fixture'`;
    assert.equal(rows.length, 1);
    await sql`DROP VIEW task_limit_fixture`;
    await retire();
  } finally {
    await sql.end();
  }
}
