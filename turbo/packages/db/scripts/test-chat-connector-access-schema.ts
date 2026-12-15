import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { eq } from "drizzle-orm";
import { drizzle } from "drizzle-orm/node-postgres";
import { Client } from "pg";

import { schema } from "../src/index";
import { connectors } from "../src/runtime/connector";

export async function validateConnectorDefaultPromotion(
  databaseUrl: string,
): Promise<void> {
  const client = new Client({ connectionString: databaseUrl });
  await client.connect();
  const owner = `connector-default-${randomUUID()}`;
  const previous = randomUUID();
  const oldest = randomUUID();
  try {
    await client.query(
      `INSERT INTO connectors
        (id, connector_slug, org_id, user_id, auth_method, storage_version,
         is_default, chat_access_allowed, created_at)
        VALUES ($1, 'schema-default-promotion', $3, $3, 'api-token', 1, true, true, '2026-01-01'),
               ($2, 'schema-default-promotion', $3, $3, 'api-token', 1, false, false, '2026-01-02'),
               (gen_random_uuid(), 'schema-default-promotion', $3, $3, 'api-token', 1, false, true, '2026-01-03')`,
      [previous, oldest, owner],
    );
    const deletion = await client.query(
      "SELECT public.delete_builtin_connector_local_state($1::jsonb, NULL::timestamp) AS result",
      [
        {
          orgId: owner,
          userId: owner,
          connectorSlug: "schema-default-promotion",
          sourceId: previous,
          projections: {},
          revocations: [],
          auditEvent: {
            org_id: owner,
            user_id: owner,
            type: "connector",
            action: "account.disconnected",
            outcome: "success",
            actor_type: "user",
            actor_user_id: owner,
            connector_slug: "schema-default-promotion",
            source: "api",
            source_event_id: randomUUID(),
          },
        },
      ],
    );
    assert.equal(deletion.rows[0].result.promotedDefaultConnectionId, oldest);
    const saved = await client.query(
      "SELECT is_default, chat_access_allowed FROM connectors WHERE id=$1",
      [oldest],
    );
    assert.deepEqual(saved.rows, [
      {
        is_default: true,
        chat_access_allowed: false,
      },
    ]);
  } finally {
    try {
      await client.query(
        "DELETE FROM connectors WHERE org_id=$1 AND user_id=$1 AND connector_slug='schema-default-promotion'",
        [owner],
      );
      await client.query("DELETE FROM audit_events WHERE org_id=$1", [owner]);
    } finally {
      await client.end();
    }
  }
}

/** Account inserts and operation grants remain independent of Chat selection. */
export async function validateChatConnectorAccessSchema(
  databaseUrl: string,
): Promise<void> {
  const client = new Client({ connectionString: databaseUrl });
  await client.connect();
  const db = drizzle(client, { schema });
  const accountId = randomUUID();
  const threadId = randomUUID();
  const grantId = randomUUID();
  const owner = `chat-access-${randomUUID()}`;
  try {
    const legacyColumn = await client.query(
      `SELECT column_name FROM information_schema.columns
       WHERE table_schema = 'public' AND table_name = 'connectors'
         AND column_name = 'default_enabled_for_chats'`,
    );
    assert.deepEqual(legacyColumn.rows, []);
    await client.query(
      "INSERT INTO chat_threads (id,user_id,org_id) VALUES ($1,$2,$2)",
      [threadId, owner],
    );
    const insertAccount = db
      .insert(connectors)
      .values({
        id: accountId,
        connectorSlug: "schema-chat-access",
        displayName: "Schema account",
        authMethod: "api-token",
        storageVersion: 1,
        userId: owner,
        orgId: owner,
      })
      .returning();
    const [inserted] = await insertAccount;
    assert.ok(inserted);
    assert.equal(inserted.id, accountId);
    assert.equal(inserted.isDefault, true);
    assert.equal(inserted.chatAccessAllowed, true);
    const readAccount = db
      .select()
      .from(connectors)
      .where(eq(connectors.id, accountId));
    assert.deepEqual(await readAccount, [inserted]);
    assert.deepEqual(
      await db.query.connectors.findFirst({
        where: eq(connectors.id, accountId),
      }),
      inserted,
    );
    await assert.rejects(
      client.query(
        "UPDATE connectors SET chat_access_allowed=NULL WHERE id=$1",
        [accountId],
      ),
      { code: "23502", column: "chat_access_allowed" },
    );
    await client.query(
      "INSERT INTO connector_permission_grants (id,org_id,user_id,connector_slug,permission,action) VALUES ($1,$2,$2,'schema-chat-access','read','deny')",
      [grantId, owner],
    );
    await assert.rejects(
      client.query(
        "INSERT INTO connector_permission_grants (org_id,user_id,connector_slug,permission,action) VALUES ($1,$1,'schema-chat-access','read','allow')",
        [owner],
      ),
      { code: "23505", constraint: "uq_connector_permission_grants_builtin" },
    );
    await assert.rejects(
      client.query(
        "INSERT INTO connector_permission_grants (org_id,user_id,connector_slug,permission,action,expires_at) VALUES ($1,$1,'schema-chat-access','write','deny',now())",
        [owner],
      ),
      { code: "23514", constraint: "chk_connector_permission_grants_expiry" },
    );
    await client.query("DELETE FROM connectors WHERE id=$1", [accountId]);
    // Member connector permissions outlive individual accounts and Chats.
    assert.equal(
      (
        await client.query(
          "SELECT id FROM connector_permission_grants WHERE id=$1",
          [grantId],
        )
      ).rows[0].id,
      grantId,
    );
    await client.query("DELETE FROM chat_threads WHERE id=$1", [threadId]);
    assert.deepEqual(
      (
        await client.query(
          "SELECT permission, permission_type FROM connector_permission_grants WHERE id=$1",
          [grantId],
        )
      ).rows,
      [{ permission: "read", permission_type: "http" }],
    );
  } finally {
    await client.query("DELETE FROM connectors WHERE id=$1", [accountId]);
    await client.query("DELETE FROM chat_threads WHERE id=$1", [threadId]);
    await client.query("DELETE FROM connector_permission_grants WHERE id=$1", [
      grantId,
    ]);
    await client.end();
  }
}
