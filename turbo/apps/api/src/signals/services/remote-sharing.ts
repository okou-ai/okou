import { registeredEndpointSql } from "./computer-use-endpoint";
import { command } from "ccstate";
import {
  and,
  arrayContained,
  arrayContains,
  eq,
  exists,
  inArray,
  notInArray,
  or,
  sql,
} from "drizzle-orm";

import type { RemoteAudience } from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import {
  remoteShares as shares,
  remoteMemberGrants as grants,
  remoteMemberVersions as versions,
} from "@okouai/db/schema/remote-sharing";
import { db$, writeDb$ } from "../external/db";
import { clerk$ } from "../external/clerk";
import {
  publishComputerUseAccessChangedSafely$,
  publishRemoteDevicesChangedSafely$,
} from "../external/realtime";
import { sharedThreadMember$ } from "./shared-thread-access.service";
import type { RemoteDeviceOwner } from "./remote-device-access";
import { remoteConnectionAuditSql } from "./audit-event-sql";
import { shareableHost } from "./remote-audience";

export function audience(
  row: typeof shares.$inferSelect | null,
): RemoteAudience {
  if (!row) {
    return { scope: "private" };
  }
  return row.organization
    ? { scope: "organization" }
    : { scope: "members", userIds: row.members };
}
export const mayUseSharedHost$ = command(
  async ({ set }, actor: RemoteDeviceOwner, signal: AbortSignal) => {
    return Boolean(
      await set(sharedThreadMember$, actor.orgId, actor.userId, signal),
    );
  },
);

const validateRecipients$ = command(
  async (
    { get },
    owner: RemoteDeviceOwner,
    members: string[],
    signal: AbortSignal,
  ) => {
    const result = await get(
      clerk$,
    ).organizations.getOrganizationMembershipList(
      {
        organizationId: owner.orgId,
        userId: members,
        limit: members.length,
      },
      undefined,
      signal,
    );
    signal.throwIfAborted();
    const valid = new Set(
      result.data
        .filter((item) => {
          return item.organization.id === owner.orgId;
        })
        .map((item) => {
          return item.publicUserData?.userId;
        }),
    );
    return members.every((id) => {
      return id !== owner.userId && valid.has(id);
    });
  },
);
function ownedShareable(owner: RemoteDeviceOwner, deviceId: string) {
  return and(
    eq(hosts.id, deviceId),
    eq(hosts.userId, owner.userId),
    eq(hosts.orgId, owner.orgId),
    shareableHost(),
  );
}

const saveAudience$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner,
    policy: typeof shares.$inferInsert,
    restrictAudience: boolean,
    signal: AbortSignal,
  ) => {
    const { deviceId, organization, members } = policy;
    const db = set(writeDb$);
    const fields = {
      id: shares.deviceId,
      organization: shares.organization,
      members: shares.members,
    };
    // Recheck the live row at write time. A concurrent revocation must not be
    // undone by an edit that looked like a reduction before membership lookup.
    const saved = db.$with("saved").as(
      restrictAudience
        ? db
            .update(shares)
            .set({ organization, members })
            .where(
              and(
                eq(shares.deviceId, deviceId),
                exists(
                  db
                    .select({ id: hosts.id })
                    .from(hosts)
                    .where(ownedShareable(owner, deviceId)),
                ),
                or(
                  eq(shares.organization, true),
                  organization
                    ? undefined
                    : arrayContains(shares.members, members),
                ),
              ),
            )
            .returning(fields)
        : db
            .insert(shares)
            .select(
              db
                .select({
                  deviceId: hosts.id,
                  organization: sql`${organization}::boolean`
                    .mapWith(shares.organization)
                    .as("organization"),
                  members: sql`${sql.param(members, shares.members)}::text[]`
                    .mapWith(shares.members)
                    .as("members"),
                })
                .from(hosts)
                .where(ownedShareable(owner, deviceId))
                .for("share"),
            )
            .onConflictDoUpdate({
              target: shares.deviceId,
              set: { organization, members },
            })
            .returning(fields),
    );
    // Commit the new audience and grant removal together. Check the old
    // audience too, so a grant that raced a removal cannot be restored on
    // a later invitation. The CTE reads the pre-update snapshot of shares.
    function outsideAudience(table: typeof grants | typeof versions) {
      return and(
        inArray(table.deviceId, db.select({ id: saved.id }).from(saved)),
        or(
          members.length ? notInArray(table.userId, members) : undefined,
          exists(
            db
              .select({ id: shares.deviceId })
              .from(shares)
              .where(
                and(
                  eq(shares.deviceId, table.deviceId),
                  eq(shares.organization, false),
                  sql`NOT (${table.userId} = ANY(${shares.members}))`,
                ),
              ),
          ),
        ),
      );
    }
    const removed = db
      .$with("removed")
      .as(
        db
          .delete(grants)
          .where(outsideAudience(grants))
          .returning({ userId: grants.userId }),
      );
    const retired = db
      .$with("retired")
      .as(
        db
          .delete(versions)
          .where(outsideAudience(versions))
          .returning({ memberId: versions.memberId }),
      );
    const result = await db
      .with(saved, removed, retired)
      .select({
        id: saved.id,
        // Only expansion of the audience is a share. Saving the same members,
        // reordering them and withdrawing access are not new invitations.
        auditEventId: remoteConnectionAuditSql(
          "connection.node_shared",
          sql`${shares.deviceId} IS NULL OR
           (NOT ${shares.organization} AND (${saved.organization} OR NOT (${arrayContained(saved.members, shares.members)})))
          `,
        ),
      })
      .from(saved)
      .innerJoin(hosts, eq(hosts.id, saved.id))
      .leftJoin(shares, eq(shares.deviceId, saved.id));
    signal.throwIfAborted();
    return result;
  },
);

export const shareConnection$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    deviceId: string,
    {
      access,
      restrictAudience,
    }: { access: RemoteAudience; restrictAudience: boolean },
    signal: AbortSignal,
  ) => {
    const [target] = await get(db$)
      .select({
        deviceId: hosts.id,
        hostKind: hosts.hostKind,
        endpointId: registeredEndpointSql,
      })
      .from(hosts)
      .where(ownedShareable(owner, deviceId));
    signal.throwIfAborted();
    if (!target) {
      return "missing";
    }
    const members =
      access.scope === "members" ? [...new Set(access.userIds)] : [];
    if (access.scope === "private") {
      await set(writeDb$).delete(shares).where(eq(shares.deviceId, deviceId));
    } else {
      if (
        members.length &&
        !(await set(validateRecipients$, owner, members, signal))
      ) {
        return "invalid";
      }
      signal.throwIfAborted();
      const organization = access.scope === "organization";
      const result = await set(
        saveAudience$,
        owner,
        { deviceId, organization, members },
        restrictAudience,
        signal,
      );
      signal.throwIfAborted();
      if (!result.length) {
        return restrictAudience ? "verificationRequired" : "missing";
      }
    }
    signal.throwIfAborted();
    await set(writeDb$).execute(sql`
      SELECT public.remote_device_mutation(h, false)
      FROM ${hosts} h
      WHERE h.id = ${deviceId} AND h.revoked_at IS NULL
    `);
    signal.throwIfAborted();
    set(publishComputerUseAccessChangedSafely$, { ...owner, ...target });
    await set(publishRemoteDevicesChangedSafely$, owner);
    signal.throwIfAborted();
    return "saved";
  },
);

export const removeMemberRemoteAccess$ = command(
  async ({ set }, actor: RemoteDeviceOwner, signal: AbortSignal) => {
    const db = set(writeDb$);
    const organizationHosts = db
      .select({ id: hosts.id })
      .from(hosts)
      .where(eq(hosts.orgId, actor.orgId));
    const owned = db
      .select({ id: hosts.id })
      .from(hosts)
      .where(and(eq(hosts.orgId, actor.orgId), eq(hosts.userId, actor.userId)));
    const affected = await db
      .select({
        deviceId: hosts.id,
        userId: hosts.userId,
        orgId: hosts.orgId,
        hostKind: hosts.hostKind,
        endpointId: registeredEndpointSql,
      })
      .from(hosts)
      .innerJoin(versions, eq(versions.deviceId, hosts.id))
      .where(
        and(
          eq(hosts.orgId, actor.orgId),
          or(eq(hosts.userId, actor.userId), eq(versions.userId, actor.userId)),
        ),
      )
      .groupBy(hosts.id);
    signal.throwIfAborted();
    const selected = and(
      inArray(shares.deviceId, organizationHosts),
      sql`${actor.userId}=ANY(${shares.members})`,
    );
    signal.throwIfAborted();
    const removedShares = await db
      .delete(shares)
      .where(
        or(
          inArray(shares.deviceId, owned),
          and(selected, sql`cardinality(${shares.members})=1`),
        ),
      )
      .returning({ deviceId: shares.deviceId });
    signal.throwIfAborted();
    const updatedShares = await db
      .update(shares)
      .set({ members: sql`array_remove(${shares.members},${actor.userId})` })
      .where(selected)
      .returning({ deviceId: shares.deviceId });
    signal.throwIfAborted();
    const changedShareIds = [
      ...new Set([
        ...removedShares.map((row) => {
          return row.deviceId;
        }),
        ...updatedShares.map((row) => {
          return row.deviceId;
        }),
      ]),
    ];
    if (changedShareIds.length) {
      await db.execute(sql`
        SELECT public.remote_device_mutation(h, false)
        FROM ${hosts} h
        WHERE ${inArray(hosts.id, changedShareIds)} AND h.revoked_at IS NULL
      `);
      signal.throwIfAborted();
    }
    await db
      .delete(grants)
      .where(
        and(
          eq(grants.userId, actor.userId),
          inArray(grants.deviceId, organizationHosts),
        ),
      );
    signal.throwIfAborted();
    await db
      .delete(versions)
      .where(
        and(
          eq(versions.userId, actor.userId),
          inArray(versions.deviceId, organizationHosts),
        ),
      );
    signal.throwIfAborted();
    for (const target of affected) {
      set(publishComputerUseAccessChangedSafely$, target);
    }
  },
);
