import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

export async function validateRetiredRemoteAuthSchema(databaseUrl: string) {
  const sql = postgres(databaseUrl, { max: 1 });
  try {
    const [row] = await sql`SELECT
      to_regclass('public.computer_use_authorization_requests') IS NULL AND
      to_regclass('public.phone_use_grants') IS NULL AS retired,
      to_regclass('public.computer_use_hosts') IS NOT NULL AND
      to_regclass('public.phone_use_devices') IS NOT NULL AND
      to_regclass('public.phone_use_operations') IS NOT NULL AND
      to_regclass('public.user_feature_switches') IS NOT NULL AS retained`;
    assert.deepEqual(row, { retired: true, retained: true });
  } finally {
    await sql.end();
  }
}

export async function validateLegacyRemoteAuthRetirement(
  databaseUrl: string,
  migrationMillis: number,
) {
  const sql = postgres(databaseUrl, { max: 1 });
  const org = randomUUID();
  const owner = randomUUID();
  const otherUser = randomUUID();
  const threadId = randomUUID();
  const deviceId = randomUUID();
  const authRequestId = randomUUID();
  const grantId = randomUUID();
  const retire = () => {
    return applyPendingMigrations(sql, { beforeMillis: migrationMillis + 1 });
  };

  try {
    await applyPendingMigrations(sql, { beforeMillis: migrationMillis });
    await sql`INSERT INTO chat_threads (id, user_id, org_id, title)
      VALUES (${threadId}, ${owner}, ${org}, 'Legacy remote auth fixture')`;
    await sql`INSERT INTO phone_use_devices
      (id, org_id, user_id, installation_id, session_id, display_name,
       app_version, os_version, access_allowed)
      VALUES (${deviceId}, ${org}, ${owner}, ${randomUUID()}, 'sess_auth_fixture',
              'Phone', '1.8', 'iOS', true)`;
    await sql`INSERT INTO computer_use_authorization_requests
      (id, request_token_hash, org_id, user_id, run_id, source,
       chat_thread_id, expires_at)
      VALUES (${authRequestId}, ${`hash_${randomUUID()}`}, ${org}, ${owner},
              ${randomUUID()}, 'chat', ${threadId}, '2032-01-01 00:00:00')`;
    await sql`INSERT INTO phone_use_grants
      (id, org_id, user_id, thread_id, device_id, device_generation)
      VALUES (${grantId}, ${org}, ${owner}, ${threadId}, ${deviceId}, 1)`;
    await sql`INSERT INTO user_feature_switches (org_id, user_id, switches)
      VALUES
        (${org}, ${owner}, '{"remoteDevices": true, "dummy": true}'::jsonb),
        (${org}, ${otherUser}, '{"dummy": false}'::jsonb)`;

    await sql`CREATE VIEW legacy_remote_auth_dependency_fixture AS
      SELECT id FROM public.computer_use_authorization_requests`;
    await assert.rejects(retire, { code: "2BP01" });
    const [rolledBack] = await sql`SELECT
      EXISTS (SELECT 1 FROM computer_use_authorization_requests WHERE id = ${authRequestId}) AS auth_retained,
      EXISTS (SELECT 1 FROM phone_use_grants WHERE id = ${grantId}) AS grant_retained,
      EXISTS (SELECT 1 FROM user_feature_switches WHERE org_id = ${org} AND user_id = ${owner} AND switches ? 'remoteDevices') AS switch_retained,
      EXISTS (SELECT 1 FROM drizzle.__drizzle_migrations WHERE created_at = ${migrationMillis}) AS journaled`;
    assert.deepEqual(rolledBack, {
      auth_retained: true,
      grant_retained: true,
      switch_retained: true,
      journaled: false,
    });
    await sql`DROP VIEW legacy_remote_auth_dependency_fixture`;

    await sql`CREATE VIEW legacy_phone_grant_dependency_fixture AS
      SELECT id FROM public.phone_use_grants`;
    await assert.rejects(retire, { code: "2BP01" });
    await sql`DROP VIEW legacy_phone_grant_dependency_fixture`;

    await retire();
    await validateRetiredRemoteAuthSchema(databaseUrl);

    const switches = await sql`SELECT user_id, switches
      FROM user_feature_switches
      WHERE org_id = ${org}
      ORDER BY user_id`;
    const byUser = new Map(
      switches.map((row) => {
        return [row.user_id, row.switches];
      }),
    );
    assert.deepEqual(byUser.get(owner), { dummy: true });
    assert.deepEqual(byUser.get(otherUser), { dummy: false });

    const [liveRetained] = await sql`SELECT
      EXISTS (SELECT 1 FROM phone_use_devices WHERE id = ${deviceId}) AS device_retained,
      EXISTS (SELECT 1 FROM chat_threads WHERE id = ${threadId}) AS thread_retained`;
    assert.deepEqual(liveRetained, {
      device_retained: true,
      thread_retained: true,
    });
  } finally {
    await sql.end();
  }
}
