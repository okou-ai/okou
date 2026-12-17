import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

export async function validatePhoneUseRetirement(
  databaseUrl: string,
  migrationMillis: number,
) {
  const sql = postgres(databaseUrl, { max: 1 });
  const org = randomUUID();
  const device = randomUUID();
  const operation = randomUUID();
  const retire = () => {
    return applyPendingMigrations(sql, { beforeMillis: migrationMillis + 1 });
  };
  try {
    await applyPendingMigrations(sql, { beforeMillis: migrationMillis });
    await sql`INSERT INTO phone_use_devices
      (id, org_id, user_id, installation_id, session_id, display_name, app_version, os_version)
      VALUES (${device}, ${org}, 'owner', ${randomUUID()}, 'session', 'Phone', '1.8', 'iOS')`;
    await sql`INSERT INTO phone_use_operations
      (id, org_id, user_id, run_id, grant_id, device_id, action, payload_hash, created_at, expires_at)
      VALUES (${operation}, ${org}, 'owner', ${randomUUID()}, ${randomUUID()}, ${device},
              '{}', 'hash', now() - interval '73 hours', now() - interval '71 hours')`;
    await sql`INSERT INTO user_feature_switches (org_id, user_id, switches, updated_at)
      VALUES
        (${org}, 'owner', '{"_phoneUse": true, "other": false}', '2026-01-01'),
        (${org}, 'disabled', '{"_phoneUse": false}', '2026-01-01'),
        (${org}, 'untouched', '{"other": true}', '2026-01-01')`;

    await assert.rejects(retire, { code: "55000" });
    await sql`UPDATE phone_use_operations SET expires_at = created_at WHERE id = ${operation}`;

    await sql`CREATE FUNCTION phone_reader_fixture() RETURNS bigint LANGUAGE sql
      AS 'SELECT count(*) FROM public.phone_use_operations'`;
    await assert.rejects(retire, { code: "2BP01" });
    await sql`DROP FUNCTION phone_reader_fixture()`;

    // A dependency on the second table must roll back the first drop and switch edits.
    await sql`CREATE VIEW phone_reader_fixture AS SELECT id FROM phone_use_devices`;
    await assert.rejects(retire, { code: "2BP01" });
    const [before] = await sql`SELECT
      EXISTS (SELECT FROM phone_use_operations WHERE id = ${operation}) AS retained,
      EXISTS (SELECT FROM user_feature_switches WHERE org_id = ${org}
        AND user_id = 'owner' AND switches @> '{"_phoneUse":true}') AS enabled,
      EXISTS (SELECT FROM drizzle.__drizzle_migrations WHERE created_at = ${migrationMillis}) AS journaled`;
    assert.deepEqual(before, {
      retained: true,
      enabled: true,
      journaled: false,
    });
    await sql`DROP VIEW phone_reader_fixture`;

    await retire();
    const [after] = await sql`SELECT
      to_regclass('public.phone_use_devices') AS devices,
      to_regclass('public.phone_use_operations') AS operations,
      EXISTS (SELECT FROM drizzle.__drizzle_migrations WHERE created_at = ${migrationMillis}) AS journaled`;
    assert.deepEqual(after, {
      devices: null,
      operations: null,
      journaled: true,
    });
    const switches =
      await sql`SELECT user_id, switches, updated_at > '2026-01-01' AS updated
      FROM user_feature_switches WHERE org_id = ${org} ORDER BY user_id`;
    assert.deepEqual(
      [...switches],
      [
        { user_id: "disabled", switches: {}, updated: true },
        { user_id: "owner", switches: { other: false }, updated: true },
        { user_id: "untouched", switches: { other: true }, updated: false },
      ],
    );
  } finally {
    await sql.end();
  }
}
