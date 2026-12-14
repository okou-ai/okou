import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

/** A protected definition must never start sending credentials directly. */
export async function validateConnectorBindingRetirement(
  databaseUrl: string,
  migrationMillis: number,
) {
  const db = postgres(databaseUrl, { max: 1 });
  const orgId = randomUUID();
  const configId = randomUUID();
  const protectedId = randomUUID();
  const directId = randomUUID();
  try {
    await applyPendingMigrations(db, { beforeMillis: migrationMillis });
    await db`INSERT INTO org_custom_connectors
      (id, org_id, slug, display_name, auth_mode, prefix_templates, created_by)
      VALUES
      (${protectedId}, ${orgId}, '_protected', 'Protected', 'none', '["https://private.example.test/"]', 'owner'),
      (${directId}, ${orgId}, '_direct', 'Direct', 'none', '["https://public.example.test/"]', 'owner')`;
    await db`INSERT INTO cloudflare_access_configs
      (id, org_id, scope, name, encrypted_client_id, encrypted_client_secret)
      VALUES (${configId}, ${orgId}, 'organization', 'Example', 'fixture', 'fixture')`;
    await db`INSERT INTO org_custom_connector_cloudflare_bindings
      (connector_id, org_id, config_id) VALUES (${protectedId}, ${orgId}, ${configId})`;

    await applyPendingMigrations(db, { beforeMillis: migrationMillis + 1 });
    assert.deepEqual(
      [
        ...(await db`SELECT id, enabled FROM org_custom_connectors
          WHERE org_id = ${orgId} ORDER BY slug`),
      ],
      [
        { id: directId, enabled: true },
        { id: protectedId, enabled: false },
      ],
    );
    // An outgoing API request must not create a new binding after the inventory.
    await assert.rejects(
      async () => {
        await db`INSERT INTO org_custom_connector_cloudflare_bindings
          (connector_id, org_id, config_id) VALUES (${directId}, ${orgId}, ${configId})`;
      },
      {
        code: "23514",
        constraint_name: "chk_custom_connector_binding_retired",
      },
    );
  } finally {
    await db.end();
  }
}
