import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import postgres from "postgres";
import { applyPendingMigrations } from "./migration-runner";

/** Keep until the ownership backfill has passed production acceptance. */
export async function validateFeishuConnectionOwnershipMigration(
  databaseUrl: string,
  migrationMillis: number,
) {
  const db = postgres(databaseUrl, { max: 1 });
  const userId = `feishu-ownership-${randomUUID()}`;
  const foreignOrgId = `foreign-${randomUUID()}`;
  const installations: string[] = [];
  const expectedOwners: { id: string; org_id: string }[] = [];
  const legacyId = randomUUID();
  const legacyInstallationId = randomUUID();

  async function retainedState() {
    return {
      connections: [
        ...(await db`SELECT to_jsonb(connection) - 'org_id' AS retained
          FROM feishu_org_connections connection
          WHERE installation_id IN ${db(installations)} ORDER BY id`),
      ],
      installations: [
        ...(await db`SELECT * FROM feishu_org_installations
          WHERE id IN ${db(installations)} ORDER BY id`),
      ],
      accounts: [
        ...(await db`SELECT * FROM connectors WHERE user_id = ${userId} ORDER BY id`),
      ],
      secrets: [
        ...(await db`SELECT * FROM secrets WHERE user_id = ${userId} ORDER BY id`),
      ],
      routes: [
        ...(await db`SELECT * FROM feishu_chat_thread_routes
          WHERE user_id = ${userId} ORDER BY id`),
      ],
      threads: [
        ...(await db`SELECT * FROM chat_threads WHERE user_id = ${userId} ORDER BY id`),
      ],
    };
  }

  try {
    await applyPendingMigrations(db, { beforeMillis: migrationMillis });
    for (const [platform, installationType, removed] of [
      ["feishu", "custom", false],
      ["lark", "custom", true],
      ["lark", "official", false],
    ] as const) {
      const installationId =
        platform === "feishu" ? legacyInstallationId : randomUUID();
      const installationOrgId = `installer-${installationId}`;
      installations.push(installationId);
      await db`INSERT INTO feishu_org_installations
        (id, org_id, app_id, platform, installation_type, removed_at,
         encrypted_app_secret, encrypted_verification_token, encrypted_encrypt_key)
        VALUES (${installationId}, ${installationOrgId}, ${installationId},
          ${platform}, ${installationType}, ${removed ? new Date() : null},
          'retained-app-secret', 'retained-verification-token', 'retained-encrypt-key')`;

      for (const explicit of [false, true]) {
        const orgId = explicit ? foreignOrgId : installationOrgId;
        const definitionId = randomUUID();
        const accountId = randomUUID();
        const connectionId =
          !explicit && platform === "feishu" ? legacyId : randomUUID();
        const threadId = randomUUID();
        const openId = `ou_${connectionId}`;
        await db`INSERT INTO org_custom_connectors
          (id, org_id, slug, display_name, auth_mode, created_by,
           prefix_templates, header_injections)
          VALUES (${definitionId}, ${orgId}, ${`_${platform}-${installationId}`},
            'Retained bot', 'oauth', ${userId},
            '["https://example.test/open-apis/"]',
            '[{"name":"Authorization","valueTemplate":"Bearer {{access_token}}"}]')`;
        await db`INSERT INTO connectors
          (id, custom_connector_id, org_id, user_id, auth_method, storage_version, external_id)
          VALUES (${accountId}, ${definitionId}, ${orgId}, ${userId}, 'oauth', 1, ${openId})`;
        await db`INSERT INTO secrets
          (connector_id, org_id, user_id, name, type, encrypted_value)
          VALUES (${accountId}, ${orgId}, ${userId}, 'access_token', 'connector', 'retained-user-token')`;
        await db`INSERT INTO feishu_org_connections
          (id, installation_id, user_id, feishu_open_id, org_id, connector_id, dm_welcome_sent)
          VALUES (${connectionId}, ${installationId}, ${userId}, ${openId},
            ${explicit ? orgId : null}, ${accountId}, true)`;
        await db`INSERT INTO chat_threads (id, org_id, user_id)
          VALUES (${threadId}, ${orgId}, ${userId})`;
        await db`INSERT INTO feishu_chat_thread_routes
          (connection_id, chat_id, thread_id, user_id, chat_thread_id)
          VALUES (${connectionId}, ${`chat-${connectionId}`}, ${`thread-${connectionId}`},
            ${userId}, ${threadId})`;
        expectedOwners.push({ id: connectionId, org_id: orgId });
      }

      const unlinkedId = randomUUID();
      await db`INSERT INTO feishu_org_connections
        (id, installation_id, user_id, feishu_open_id)
        VALUES (${unlinkedId}, ${installationId}, ${userId}, ${`ou_${unlinkedId}`})`;
      expectedOwners.push({ id: unlinkedId, org_id: installationOrgId });
    }

    // Do not guess an execution organization when the retained account disagrees.
    await db`UPDATE feishu_org_connections SET user_id = ${`different-${userId}`}
      WHERE id = ${legacyId}`;
    const rejectedState = await retainedState();
    await assert.rejects(
      applyPendingMigrations(db, { beforeMillis: migrationMillis + 1 }),
      /Feishu connection ownership audit failed/u,
    );
    assert.deepEqual(await retainedState(), rejectedState);
    assert.deepEqual(
      [
        ...(await db`SELECT id FROM drizzle.__drizzle_migrations WHERE created_at = ${migrationMillis}`),
      ],
      [],
    );
    await db`UPDATE feishu_org_connections SET user_id = ${userId} WHERE id = ${legacyId}`;

    const before = await retainedState();
    await applyPendingMigrations(db, { beforeMillis: migrationMillis + 1 });
    assert.deepEqual(await retainedState(), before);
    const owners = [
      ...(await db`SELECT id, org_id FROM feishu_org_connections
        WHERE installation_id IN ${db(installations)} ORDER BY id`),
    ];
    assert.deepEqual(
      owners,
      expectedOwners.sort((left, right) => {
        return left.id.localeCompare(right.id);
      }),
    );
    await assert.rejects(
      db`INSERT INTO feishu_org_connections (installation_id, user_id, feishu_open_id)
        VALUES (${legacyInstallationId}, ${userId}, 'missing-owner')`,
      { code: "23502", column_name: "org_id" },
    );
    // The supported outgoing API writes explicit ownership and remains legal.
    await db`UPDATE feishu_org_connections SET dm_welcome_sent = true
      WHERE id = ${legacyId} RETURNING *`;
    await applyPendingMigrations(db, { beforeMillis: migrationMillis + 1 });
    assert.deepEqual(await retainedState(), before);
    console.log(
      "Feishu/Lark ownership backfill preserves accounts, tokens and native routes",
    );
  } finally {
    try {
      if (installations.length > 0) {
        await db`DELETE FROM feishu_org_installations WHERE id IN ${db(installations)}`;
        await db`DELETE FROM chat_threads WHERE user_id = ${userId}`;
        await db`DELETE FROM org_custom_connectors WHERE created_by = ${userId}`;
      }
    } finally {
      await db.end();
    }
  }
}
