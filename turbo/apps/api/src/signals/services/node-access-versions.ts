import { registeredEndpointSql } from "./computer-use-endpoint";
import { command } from "ccstate";
import { and, eq, or, sql } from "drizzle-orm";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import {
  remoteMemberVersions as versions,
  remoteShares as shares,
} from "@okouai/db/schema/remote-sharing";
import { db$, writeDb$ } from "../external/db";
import { recipientAccess } from "./remote-audience";
import type { RemoteDeviceOwner } from "./remote-device-access";

export interface NodeAccessVersion {
  memberId?: string;
  control: number;
  network: number;
}

const fields = Object.freeze({
  memberId: versions.memberId,
  control: versions.control,
  network: versions.network,
});

// Snapshot before checking the grant. A concurrent restriction can invalidate
// this ticket, but can never give an old authorization a newer version.
export const nodeAccessVersion$ = command(
  async (
    { get, set },
    host: typeof hosts.$inferSelect,
    actor: RemoteDeviceOwner,
    signal: AbortSignal,
  ): Promise<NodeAccessVersion | null> => {
    if (!host.irohTransport) {
      return null;
    }
    if (host.userId === actor.userId) {
      return {
        control: host.controlRevocation,
        network: host.networkRevocation,
      };
    }
    const [existing] = await get(db$)
      .select(fields)
      .from(versions)
      .where(
        and(
          eq(versions.connectionId, host.id),
          eq(versions.userId, actor.userId),
        ),
      );
    signal.throwIfAborted();
    if (existing) {
      return existing;
    }
    // Also covers browser-only members and grants predating the version table.
    const db = set(writeDb$);
    const [created] = await db
      .insert(versions)
      .select(
        db
          .select({
            connectionId: shares.connectionId,
            userId: sql`${actor.userId}::text`
              .mapWith(versions.userId)
              .as("user_id"),
            memberId: sql`gen_random_uuid()`
              .mapWith(versions.memberId)
              .as("member_id"),
            control: sql`0`.mapWith(versions.control).as("control"),
            network: sql`0`.mapWith(versions.network).as("network"),
          })
          .from(hosts)
          .innerJoin(shares, recipientAccess(actor))
          .where(
            and(
              eq(hosts.id, host.id),
              eq(registeredEndpointSql, host.irohTransport.endpointId),
              eq(hosts.status, "online"),
            ),
          )
          .for("share", { of: shares }),
      )
      .onConflictDoUpdate({
        target: [versions.connectionId, versions.userId],
        set: { userId: actor.userId },
      })
      .returning(fields);
    signal.throwIfAborted();
    return created ?? null;
  },
);

export const nodeMemberVersions$ = command(
  async ({ get }, connectionId: string, signal: AbortSignal) => {
    const rows = await get(db$)
      .select(fields)
      .from(versions)
      .innerJoin(shares, eq(shares.connectionId, versions.connectionId))
      .where(
        and(
          eq(versions.connectionId, connectionId),
          or(
            eq(shares.organization, true),
            sql`${versions.userId} = ANY(${shares.members})`,
          ),
        ),
      );
    signal.throwIfAborted();
    return rows;
  },
);
