import { command } from "ccstate";
import {
  and,
  arrayContained,
  arrayContains,
  eq,
  exists,
  inArray,
  ne,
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
  remotePipes as pipes,
} from "@okouai/db/schema/remote-sharing";
import { db$, writeDb$ } from "../external/db";
import { clerk$ } from "../external/clerk";
import {
  publishComputerUseAccessChangedSafely,
  publishRemoteDevicesChangedSafely,
} from "../external/realtime";
import { sharedThreadMember$ } from "./shared-thread-access.service";
import type { RemoteDeviceOwner } from "./remote-device-access";
import { revokeRemotePipes$, departedPipes } from "./remote-pipes";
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
function ownedShareable(owner: RemoteDeviceOwner, connectionId: string) {
  return and(
    eq(hosts.id, connectionId),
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
    const { connectionId, organization, members } = policy;
    const db = set(writeDb$);
    const fields = {
      id: shares.connectionId,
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
                eq(shares.connectionId, connectionId),
                exists(
                  db
                    .select({ id: hosts.id })
                    .from(hosts)
                    .where(ownedShareable(owner, connectionId)),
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
                  connectionId: hosts.id,
                  organization: sql`${organization}::boolean`
                    .mapWith(shares.organization)
                    .as("organization"),
                  members: sql`${sql.param(members, shares.members)}::text[]`
                    .mapWith(shares.members)
                    .as("members"),
                })
                .from(hosts)
                .where(ownedShareable(owner, connectionId))
                .for("share"),
            )
            .onConflictDoUpdate({
              target: shares.connectionId,
              set: { organization, members },
            })
            .returning(fields),
    );
    // Commit the new audience and grant removal together. Check the old
    // audience too, so a grant that raced a removal cannot be restored on
    // a later invitation. The CTE reads the pre-update snapshot of shares.
    function outsideAudience(table: typeof grants | typeof versions) {
      return and(
        inArray(table.connectionId, db.select({ id: saved.id }).from(saved)),
        or(
          members.length ? notInArray(table.userId, members) : undefined,
          exists(
            db
              .select({ id: shares.connectionId })
              .from(shares)
              .where(
                and(
                  eq(shares.connectionId, table.connectionId),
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
          hosts,
          "desktop",
          "connection.node_shared",
          sql`${shares.connectionId} IS NULL OR
           (NOT ${shares.organization} AND (${saved.organization} OR NOT (${arrayContained(saved.members, shares.members)})))
          `,
        ),
      })
      .from(saved)
      .innerJoin(hosts, eq(hosts.id, saved.id))
      .leftJoin(shares, eq(shares.connectionId, saved.id));
    signal.throwIfAborted();
    return result;
  },
);

export const shareConnection$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    connectionId: string,
    {
      access,
      restrictAudience,
    }: { access: RemoteAudience; restrictAudience: boolean },
    signal: AbortSignal,
  ) => {
    const [target] = await get(db$)
      .select({
        hostId: hosts.id,
        supportedCapabilities: hosts.supportedCapabilities,
        connectionGeneration: hosts.connectionGeneration,
      })
      .from(hosts)
      .where(ownedShareable(owner, connectionId));
    signal.throwIfAborted();
    if (!target) {
      return "missing";
    }
    const members =
      access.scope === "members" ? [...new Set(access.userIds)] : [];
    if (access.scope === "private") {
      await set(writeDb$)
        .delete(shares)
        .where(eq(shares.connectionId, connectionId));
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
        { connectionId, organization, members },
        restrictAudience,
        signal,
      );
      signal.throwIfAborted();
      if (!result.length) {
        return restrictAudience ? "verificationRequired" : "missing";
      }
    }
    signal.throwIfAborted();
    publishComputerUseAccessChangedSafely({ ...owner, ...target });
    const confirmed =
      access.scope === "organization" ||
      (await set(
        revokeRemotePipes$,
        and(
          eq(pipes.connectionId, connectionId),
          ne(pipes.userId, owner.userId),
          members.length ? notInArray(pipes.userId, members) : undefined,
        ),
        signal,
      ));
    signal.throwIfAborted();
    await publishRemoteDevicesChangedSafely(owner);
    signal.throwIfAborted();
    return confirmed ? "saved" : "pending";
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
        hostId: hosts.id,
        userId: hosts.userId,
        orgId: hosts.orgId,
        supportedCapabilities: hosts.supportedCapabilities,
        connectionGeneration: hosts.connectionGeneration,
      })
      .from(hosts)
      .innerJoin(versions, eq(versions.connectionId, hosts.id))
      .where(
        and(
          eq(hosts.orgId, actor.orgId),
          or(eq(hosts.userId, actor.userId), eq(versions.userId, actor.userId)),
        ),
      )
      .groupBy(hosts.id);
    signal.throwIfAborted();
    const selected = and(
      inArray(shares.connectionId, organizationHosts),
      sql`${actor.userId}=ANY(${shares.members})`,
    );
    signal.throwIfAborted();
    await db
      .delete(shares)
      .where(
        or(
          inArray(shares.connectionId, owned),
          and(selected, sql`cardinality(${shares.members})=1`),
        ),
      );
    signal.throwIfAborted();
    await db
      .update(shares)
      .set({ members: sql`array_remove(${shares.members},${actor.userId})` })
      .where(selected);
    signal.throwIfAborted();
    await db
      .delete(grants)
      .where(
        and(
          eq(grants.userId, actor.userId),
          inArray(grants.connectionId, organizationHosts),
        ),
      );
    signal.throwIfAborted();
    await db
      .delete(versions)
      .where(
        and(
          eq(versions.userId, actor.userId),
          inArray(versions.connectionId, organizationHosts),
        ),
      );
    signal.throwIfAborted();
    for (const target of affected) {
      publishComputerUseAccessChangedSafely(target);
    }
    return set(
      revokeRemotePipes$,
      departedPipes(actor.orgId, actor.userId),
      signal,
    );
  },
);
