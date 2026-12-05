-- Early Desktop builds had no installation id, so every reconnect registered a
-- new host and revoked the previous one. Migration 1641 gave each legacy host
-- row its own remote device, revoked hosts included. Every runtime read ignores
-- revoked hosts, so those devices are listed to their owners as empty devices
-- that can never reconnect. The API no longer revokes hosts, so this cleanup is
-- one-off: delete the revoked hosts with their command history, then the
-- devices they leave without any connection. Devices created empty by their
-- owner, or holding any other connection, are kept.
--
-- Each deleted host runs the chat_threads ON DELETE SET NULL action, which scans
-- chat_threads because computer_use_host_id is not indexed. Production has
-- fewer than a hundred revoked hosts; allow the scans more than the default.
SET LOCAL statement_timeout = '30s';
--> statement-breakpoint
DELETE FROM computer_use_command_audit_events
WHERE host_id IN (
    SELECT id FROM computer_use_hosts WHERE revoked_at IS NOT NULL
  )
  OR command_id IN (
    SELECT commands.id
    FROM computer_use_commands AS commands
    JOIN computer_use_hosts AS hosts ON hosts.id = commands.host_id
    WHERE hosts.revoked_at IS NOT NULL
  );
--> statement-breakpoint
DELETE FROM computer_use_commands
WHERE host_id IN (
  SELECT id FROM computer_use_hosts WHERE revoked_at IS NOT NULL
);
--> statement-breakpoint
WITH revoked AS (
  DELETE FROM computer_use_hosts
  WHERE revoked_at IS NOT NULL
  RETURNING remote_device_id
)
DELETE FROM remote_devices AS device
WHERE device.id IN (SELECT remote_device_id FROM revoked)
  -- This statement still sees the hosts deleted above, so only a live host
  -- keeps its device.
  AND NOT EXISTS (
    SELECT FROM computer_use_hosts AS host
    WHERE host.remote_device_id = device.id AND host.revoked_at IS NULL
  )
  AND NOT EXISTS (
    SELECT FROM phone_use_devices AS phone
    WHERE phone.remote_device_id = device.id
  )
  AND NOT EXISTS (
    SELECT FROM ssh_connections AS ssh
    WHERE ssh.remote_device_id = device.id
  )
  AND NOT EXISTS (
    SELECT FROM vnc_connections AS vnc
    WHERE vnc.remote_device_id = device.id
  );
