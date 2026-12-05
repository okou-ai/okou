import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

/** Revoked Desktop hosts go, with only the devices no other connection holds. */
export async function validateRevokedDesktopHostCleanup(
  databaseUrl: string,
  migrationMillis: number,
) {
  const db = postgres(databaseUrl, { max: 1 });
  const orgId = `revoked-host-cleanup-${randomUUID()}`;
  const userId = "revoked-host-cleanup-owner";
  const revokedOnlyDevice = randomUUID();
  const liveHostDevice = randomUUID();
  const phoneDevice = randomUUID();
  const sshDevice = randomUUID();
  const emptyDevice = randomUUID();
  const revokedHost = randomUUID();
  const liveHost = randomUUID();
  const revokedCommand = randomUUID();
  const liveCommand = randomUUID();
  const thread = randomUUID();
  const ids = (...values: string[]) => {
    return values.sort().map((id) => {
      return { id };
    });
  };

  try {
    await applyPendingMigrations(db, { beforeMillis: migrationMillis });
    await db`INSERT INTO remote_devices (id, org_id, user_id, display_name) VALUES
      (${revokedOnlyDevice}, ${orgId}, ${userId}, 'Legacy host only'),
      (${liveHostDevice}, ${orgId}, ${userId}, 'Current Desktop'),
      (${phoneDevice}, ${orgId}, ${userId}, 'Phone'),
      (${sshDevice}, ${orgId}, ${userId}, 'Build box'),
      (${emptyDevice}, ${orgId}, ${userId}, 'Created empty')`;
    // Legacy hosts had no installation id and were revoked on reconnect.
    await db`INSERT INTO computer_use_hosts (id, org_id, user_id, display_name,
        remote_device_id, app_version, os_version, installation_id, status, revoked_at)
      VALUES
      (${revokedHost}, ${orgId}, ${userId}, 'Legacy', ${revokedOnlyDevice},
        '0.1.0', '15.0', NULL, 'offline', now()),
      (gen_random_uuid(), ${orgId}, ${userId}, 'Legacy', ${liveHostDevice},
        '0.1.0', '15.0', NULL, 'offline', now()),
      (gen_random_uuid(), ${orgId}, ${userId}, 'Legacy', ${phoneDevice},
        '0.1.0', '15.0', NULL, 'offline', now()),
      (gen_random_uuid(), ${orgId}, ${userId}, 'Legacy', ${sshDevice},
        '0.1.0', '15.0', NULL, 'offline', now()),
      (${liveHost}, ${orgId}, ${userId}, 'Current', ${liveHostDevice},
        '0.58.6', '26.1', ${randomUUID()}, 'online', NULL)`;
    await db`INSERT INTO phone_use_devices (org_id, user_id, installation_id,
        session_id, display_name, remote_device_id, os_version, app_version)
      VALUES (${orgId}, ${userId}, ${randomUUID()}, 'sess_phone', 'iPhone',
        ${phoneDevice}, '26.1', '0.80.0')`;
    await db`INSERT INTO ssh_connections (org_id, user_id, display_name,
        remote_device_id, host, transport, tailscale_ssh_username)
      VALUES (${orgId}, ${userId}, 'Build box', ${sshDevice}, '100.64.0.2',
        'tailscale_ssh', 'ubuntu')`;
    await db`INSERT INTO computer_use_commands (id, org_id, user_id, host_id,
        kind, timeout_ms)
      VALUES (${revokedCommand}, ${orgId}, ${userId}, ${revokedHost}, 'screenshot', 30000),
        (${liveCommand}, ${orgId}, ${userId}, ${liveHost}, 'screenshot', 30000)`;
    // One event per deletion path, by command and by host, beside a live one.
    await db`INSERT INTO computer_use_command_audit_events (command_id, org_id,
        user_id, host_id, kind, event)
      VALUES (${revokedCommand}, ${orgId}, ${userId}, NULL, 'screenshot', 'queued'),
        (${liveCommand}, ${orgId}, ${userId}, ${revokedHost}, 'screenshot', 'queued'),
        (${liveCommand}, ${orgId}, ${userId}, ${liveHost}, 'screenshot', 'completed')`;
    await db`INSERT INTO chat_threads (id, org_id, user_id, computer_use_host_id)
      VALUES (${thread}, ${orgId}, ${userId}, ${revokedHost})`;
    await db`INSERT INTO desktop_shell_authorizations (org_id, user_id,
        chat_thread_id, computer_use_host_id, requested_by_run_id, reason,
        request_expires_at)
      VALUES (${orgId}, ${userId}, ${thread}, ${revokedHost}, ${randomUUID()},
        'Legacy request', now())`;

    await applyPendingMigrations(db, { beforeMillis: migrationMillis + 1 });

    assert.deepEqual(
      [
        ...(await db`SELECT id FROM remote_devices
          WHERE org_id = ${orgId} ORDER BY id`),
      ],
      ids(liveHostDevice, phoneDevice, sshDevice, emptyDevice),
      "Only the device left without any connection is deleted",
    );
    assert.deepEqual(
      [
        ...(await db`SELECT id FROM computer_use_hosts
          WHERE org_id = ${orgId} ORDER BY id`),
      ],
      ids(liveHost),
    );
    assert.deepEqual(
      [
        ...(await db`SELECT id FROM computer_use_commands
          WHERE org_id = ${orgId} ORDER BY id`),
      ],
      ids(liveCommand),
    );
    assert.deepEqual(
      [
        ...(await db`SELECT command_id, host_id
          FROM computer_use_command_audit_events WHERE org_id = ${orgId}`),
      ],
      [{ command_id: liveCommand, host_id: liveHost }],
    );
    assert.deepEqual(
      [
        ...(await db`SELECT computer_use_host_id FROM chat_threads
          WHERE id = ${thread}`),
      ],
      [{ computer_use_host_id: null }],
    );
    assert.deepEqual(
      [
        ...(await db`SELECT id FROM desktop_shell_authorizations
          WHERE org_id = ${orgId}`),
      ],
      [],
    );
    assert.deepEqual(
      [
        ...(await db`SELECT remote_device_id FROM phone_use_devices
          WHERE org_id = ${orgId}
          UNION ALL
          SELECT remote_device_id FROM ssh_connections WHERE org_id = ${orgId}
          ORDER BY remote_device_id`),
      ],
      [phoneDevice, sshDevice].sort().map((id) => {
        return { remote_device_id: id };
      }),
    );
  } finally {
    await db.end();
  }
}
