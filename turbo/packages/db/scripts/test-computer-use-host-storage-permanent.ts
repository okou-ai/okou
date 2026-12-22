import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { and, eq, isNotNull, isNull, sql } from "drizzle-orm";
import { drizzle } from "drizzle-orm/node-postgres";
import { Client } from "pg";

import { schema } from "../src/index";
import { computerUseHosts } from "../src/runtime/computer-use-host";
import { computerUseHosts as physicalHosts } from "../src/schema/computer-use-host";

/** Current host storage contract on replayed and freshly generated schemas. */
export async function validatePermanentComputerUseHostStorage(
  databaseUrl: string,
) {
  const client = new Client({ connectionString: databaseUrl });
  await client.connect();
  const db = drizzle(client, { schema });
  const orgId = `host-storage-${randomUUID()}`;
  const installationId = randomUUID();
  const values = {
    orgId,
    userId: "host-storage-owner",
    installationId,
    displayName: "Session installation",
    sessionId: "sess_host_storage",
    appVersion: "0.52.1",
    osVersion: "15.0",
  };
  try {
    assert.deepEqual(
      (
        await client.query(`SELECT attname FROM pg_catalog.pg_attribute
        WHERE attrelid = 'public.computer_use_hosts'::regclass
          AND attname = 'token_hash' AND NOT attisdropped`)
      ).rows,
      [],
      "The retired host credential must be physically absent",
    );
    assert.equal(
      (
        await client.query(
          `SELECT to_regclass('public.idx_computer_use_hosts_token_hash') AS name`,
        )
      ).rows[0]?.name,
      null,
    );
    const [created] = await db
      .insert(computerUseHosts)
      .values(values)
      .returning();
    assert.ok(created);
    assert.equal(created.hostKind, "desktop");
    assert.equal(created.connectionGeneration, 0);
    assert.equal(created.status, "online");
    assert.equal(created.accessAllowed, false);
    assert.equal(created.accessExpiresAt, null);
    await db
      .update(computerUseHosts)
      .set({ accessAllowed: true })
      .where(eq(computerUseHosts.id, created.id));

    const [reconnected] = await db
      .insert(computerUseHosts)
      .values(values)
      .onConflictDoUpdate({
        target: [
          computerUseHosts.orgId,
          computerUseHosts.userId,
          computerUseHosts.installationId,
        ],
        targetWhere: and(
          isNotNull(computerUseHosts.installationId),
          isNull(computerUseHosts.revokedAt),
        ),
        set: {
          sessionId: "sess_reconnected",
          connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
        },
      })
      .returning();
    assert.equal(reconnected?.id, created.id);
    assert.equal(reconnected?.connectionGeneration, 1);
    assert.equal(reconnected?.sessionId, "sess_reconnected");
    assert.equal(reconnected?.accessAllowed, true);
    assert.deepEqual(reconnected?.createdAt, created.createdAt);
    assert.deepEqual(
      await db.query.computerUseHosts.findFirst({
        where: eq(computerUseHosts.id, created.id),
      }),
      reconnected,
    );
    assert.deepEqual(
      await db
        .select()
        .from(physicalHosts)
        .where(eq(physicalHosts.id, created.id)),
      [
        {
          ...reconnected,
          livenessMode: "heartbeat",
          localPort: null,
          localToken: null,
        },
      ],
      "Physical storage must preserve the runtime row and defaults for the outgoing API",
    );

    const otherUserId = "another-owner";
    const [otherOwner] = await db
      .insert(computerUseHosts)
      .values({
        ...values,
        userId: otherUserId,
      })
      .returning();
    assert.ok(otherOwner);
    assert.equal(otherOwner.accessAllowed, false);
    assert.notEqual(
      otherOwner.id,
      created.id,
      "Installation identity is scoped to its owner",
    );
    const [revoked] = await db
      .update(computerUseHosts)
      .set({
        status: "offline",
        revokedAt: new Date(),
        nodeCredentialHash: null,
      })
      .where(eq(computerUseHosts.id, created.id))
      .returning();
    assert.equal(revoked?.status, "offline");
    assert.equal(revoked?.connectionGeneration, 1);
    assert.equal(revoked?.nodeCredentialHash, null);
    const credentialHash = `gw-hash-${randomUUID()}`;
    const [replacement] = await db
      .insert(computerUseHosts)
      .values({
        ...values,
        nodeCredentialHash: credentialHash,
      })
      .returning();
    assert.ok(replacement);
    assert.equal(replacement.accessAllowed, false);
    assert.equal(replacement.hostKind, "desktop");
    assert.equal(replacement.nodeCredentialHash, credentialHash);
    const [standalone] = await db
      .insert(computerUseHosts)
      .values({
        ...values,
        installationId: randomUUID(),
        hostKind: "standalone",
        sessionId: `gateway:${randomUUID()}`,
      })
      .returning();
    assert.ok(standalone);
    assert.equal(standalone.hostKind, "standalone");
    const [android] = await db
      .insert(computerUseHosts)
      .values({
        ...values,
        installationId: randomUUID(),
        hostKind: "android",
      })
      .returning();
    assert.ok(android);
    assert.equal(android.hostKind, "android");
    await assert.rejects(
      client.query(
        "UPDATE computer_use_hosts SET host_kind = 'invalid' WHERE id = $1",
        [android.id],
      ),
      { code: "23514", constraint: "computer_use_hosts_host_kind_check" },
    );
    assert.notEqual(
      replacement.id,
      created.id,
      "Revoked hosts must not occupy the active installation key",
    );
    assert.deepEqual(
      await db.query.computerUseHosts.findFirst({
        where: eq(computerUseHosts.id, created.id),
      }),
      revoked,
      "A replacement must preserve the historical revoked host",
    );
    console.log(
      "Current host storage preserves installation identity, session generations and revoked history",
    );
  } finally {
    try {
      await db
        .delete(computerUseHosts)
        .where(eq(computerUseHosts.orgId, orgId));
    } finally {
      await client.end();
    }
  }
}
