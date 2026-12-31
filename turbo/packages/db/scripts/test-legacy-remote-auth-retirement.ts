import assert from "node:assert/strict";
import postgres from "postgres";

export async function validateRetiredRemoteAuthSchema(databaseUrl: string) {
  const sql = postgres(databaseUrl, { max: 1 });
  try {
    const [row] = await sql`SELECT
      to_regclass('public.computer_use_authorization_requests') IS NULL AND
      to_regclass('public.phone_use_grants') IS NULL AS retired,
      to_regclass('public.computer_use_hosts') IS NOT NULL AND
      to_regclass('public.user_feature_switches') IS NOT NULL AS retained`;
    assert.deepEqual(row, { retired: true, retained: true });
  } finally {
    await sql.end();
  }
}
