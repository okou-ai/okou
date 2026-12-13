import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

export async function validateConnectionGrantRetention(
  databaseUrl: string,
  migrationMillis: number,
) {
  const db = postgres(databaseUrl, { max: 1 });
  const org = randomUUID();
  const owner = randomUUID();
  const device = randomUUID();
  const computer = randomUUID();
  const phone = randomUUID();

  try {
    await applyPendingMigrations(db, { beforeMillis: migrationMillis });
    await db`INSERT INTO remote_devices (id, org_id, user_id, display_name)
      VALUES (${device}, ${org}, ${owner}, 'Shared label')`;
    // Two connections associated with the same device already have independent grants.
    await db`INSERT INTO computer_use_hosts
      (id, org_id, user_id, remote_device_id, display_name, app_version, os_version,
       access_allowed, access_expires_at)
      VALUES (${computer}, ${org}, ${owner}, ${device}, 'Desktop', '1.8', 'macOS',
              true, '2032-01-01 00:00:00')`;
    await db`INSERT INTO phone_use_devices
      (id, org_id, user_id, remote_device_id, installation_id, session_id,
       display_name, app_version, os_version, access_allowed)
      VALUES (${phone}, ${org}, ${owner}, ${device}, ${randomUUID()}, 'sess_fixture',
              'Phone', '1.8', 'iOS', false)`;

    await applyPendingMigrations(db, { beforeMillis: migrationMillis + 1 });
    const grants = await db`SELECT id, access_allowed, access_expires_at::text
        FROM computer_use_hosts WHERE org_id = ${org} AND user_id = ${owner}
      UNION ALL
      SELECT id, access_allowed, access_expires_at::text
        FROM phone_use_devices WHERE org_id = ${org} AND user_id = ${owner}
      ORDER BY access_allowed DESC`;
    assert.deepEqual(
      [...grants],
      [
        {
          id: computer,
          access_allowed: true,
          access_expires_at: "2032-01-01 00:00:00",
        },
        { id: phone, access_allowed: false, access_expires_at: null },
      ],
    );
  } finally {
    await db.end();
  }
}
