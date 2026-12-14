import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { Client } from "pg";

/** Account deletion and its retained audit identity commit as one mutation. */
export async function validatePermanentConnectorDeletionAudit(
  databaseUrl: string,
) {
  const client = new Client({ connectionString: databaseUrl });
  await client.connect();
  const accountId = randomUUID();
  const orgId = `connector-audit-${randomUUID()}`;
  const userId = `user-${randomUUID()}`;
  const input = {
    orgId,
    userId,
    sourceId: accountId,
    connectorSlug: "openai",
    projections: {},
    revocations: [],
  };
  const remove = (payload: object) => {
    return client.query<{ result: { kind: string } }>(
      "SELECT public.delete_builtin_connector_local_state($1::jsonb, NULL::timestamp) AS result",
      [JSON.stringify(payload)],
    );
  };
  try {
    await client.query(
      `INSERT INTO connectors
        (id, connector_slug, auth_method, automatic_auth_type, storage_version, org_id, user_id, display_name)
       VALUES ($1, 'openai', 'api-token', 'none', 1, $2, $3, 'Retained account')`,
      [accountId, orgId, userId],
    );
    await assert.rejects(remove(input), {
      code: "23502",
      table: "audit_events",
      column: "org_id",
    });
    const retained = await client.query(
      "SELECT id FROM connectors WHERE id = $1",
      [accountId],
    );
    assert.equal(retained.rows.length, 1);

    const auditedInput = {
      ...input,
      auditEvent: {
        org_id: orgId,
        user_id: userId,
        type: "connector",
        action: "account.disconnected",
        outcome: "success",
        actor_type: "user",
        actor_user_id: userId,
        connector_slug: "openai",
        source: "api",
        source_event_id: randomUUID(),
      },
    };
    const deleted = await remove(auditedInput);
    assert.equal(deleted.rows[0]?.result.kind, "deleted");
    const repeated = await remove(auditedInput);
    assert.equal(repeated.rows[0]?.result.kind, "missing");
    const accounts = await client.query(
      "SELECT id FROM connectors WHERE id = $1",
      [accountId],
    );
    assert.equal(accounts.rows.length, 0);
    const history = await client.query(
      `SELECT org_id, user_id, action, account_id, details
       FROM audit_events WHERE org_id = $1 AND user_id = $2`,
      [orgId, userId],
    );
    assert.deepEqual(history.rows, [
      {
        org_id: orgId,
        user_id: userId,
        action: "account.disconnected",
        account_id: accountId,
        details: { displayName: "Retained account" },
      },
    ]);
  } finally {
    await client.query("DELETE FROM connectors WHERE id = $1", [accountId]);
    await client.query("DELETE FROM audit_events WHERE org_id = $1", [orgId]);
    await client.end();
  }
}
