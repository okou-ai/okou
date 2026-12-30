import assert from "node:assert/strict";
import postgres from "postgres";

export async function validateRetiredStorageSchema(databaseUrl: string) {
  const sql = postgres(databaseUrl, { max: 1 });
  try {
    const [row] = await sql`SELECT
      to_regclass('public.storages') IS NULL AND
      to_regclass('public.storage_versions') IS NULL AND
      to_regclass('public.storage_version_lineage') IS NULL AS retired,
      to_regclass('public.member_memories') IS NOT NULL AND
      to_regclass('public.memory_versions') IS NOT NULL AND
      to_regclass('public.memory_version_lineage') IS NOT NULL AND
      to_regclass('public.artifacts') IS NOT NULL AND
      to_regclass('public.export_jobs') IS NOT NULL AS retained`;
    assert.deepEqual(row, { retired: true, retained: true });
  } finally {
    await sql.end();
  }
}
