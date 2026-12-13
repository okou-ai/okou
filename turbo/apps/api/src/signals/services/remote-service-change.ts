import { sharedConnection, recipientAccess } from "./remote-audience";
import {
  remoteMemberGrants as memberGrants,
  remoteShares as shares,
} from "@okouai/db/schema/remote-sharing";
import { mayUseSharedHost$ } from "./remote-sharing";
import {
  REMOTE_SHARE_CAPABILITY,
  type RemoteServiceChange,
} from "@okouai/api-contracts/contracts/remote-devices";
import { isNodeHostSessionId } from "./computer-use-host-auth.service";
import {
  nodeOwnerAccessEnabled$,
  servicePermissionsEnabled$,
} from "./remote-service-feature";
import {
  NODE_RESOURCES_CAPABILITY,
  NODE_TUNNEL_CAPABILITY,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import { remoteServiceGrants as grants } from "@okouai/db/schema/remote-service-grant";
import { command } from "ccstate";
import { and, eq, gt, sql, or } from "drizzle-orm";
import { boolean, object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";
import { auditEventSql, auditDetailsSql } from "./audit-event-sql";
import { supportsScreenSharing } from "./computer-use.service";
import {
  remoteDeviceStatementTime,
  type RemoteDeviceOwner,
} from "./remote-device-access";
import { ownedConnection } from "./remote-device-directory";
import {
  hasActiveServiceGrant,
  hasServiceGrants,
  macServices,
} from "./remote-service-access";

const hours = { "1h": 1, "24h": 24, "7d": 168, always: null } as const;

function servicePolicyChange(
  owner: RemoteDeviceOwner,
  deviceId: string,
  change: RemoteServiceChange,
) {
  const approval = change.action === "approve";
  const action = approval ? "allow" : change.action;
  const duration = approval
    ? 1
    : change.action === "allow"
      ? hours[change.expiresIn]
      : null;
  const timestamp = remoteDeviceStatementTime();
  const expiry =
    duration === null
      ? sql`NULL::timestamp`
      : sql`${timestamp} + ${duration}::integer * interval '1 hour'`;
  const threadId = approval ? change.threadId : undefined;
  const audit = auditEventSql({
    orgId: owner.orgId,
    userId: owner.userId,
    type: "remote_device",
    action: "device.access_changed",
    deviceId,
    connectionId: deviceId,
    connectionKind: "desktop",
    threadId,
    details: auditDetailsSql({
      displayName: sql`saved.display_name`,
      permission: change.service,
      allowed: action === "allow",
      expiresAt: expiry,
    }),
  });
  const cutoff = action === "allow" ? expiry : timestamp;
  const mac = change.service === "mac";
  const targets = mac ? macServices : [change.service];
  const selected = sql.join(
    targets.map((service) => {
      return sql`(${service}::text)`;
    }),
    sql`,`,
  );
  const mayApprove = mac
    ? sql`NOT EXISTS (
      SELECT 1 FROM ${grants} WHERE ${grants.connectionId}=${hosts.id} AND ${eq(grants.action, "deny")}
    ) AND NOT ${hasActiveServiceGrant()}`
    : sql`true`;
  const revoked =
    (approval && !mac) || (action === "allow" && duration === null)
      ? sql`false`
      : sql`COALESCE(
      (SELECT bool_or(${eq(grants.action, "allow")} AND
          (${grants.expiresAt} IS NULL OR ${gt(grants.expiresAt, cutoff)})
        )
        FROM ${grants}
        WHERE ${grants.connectionId}=saved.id AND (${mac} OR ${grants.service}=${change.service})),
      saved.access_allowed AND
        (saved.access_expires_at IS NULL OR saved.access_expires_at > ${cutoff}),
      false)`;
  const ownedThread = threadId
    ? sql`EXISTS (SELECT 1 FROM ${chatThreads} WHERE ${and(eq(chatThreads.id, threadId), eq(chatThreads.orgId, owner.orgId), eq(chatThreads.userId, owner.userId))})`
    : sql`TRUE`;
  return {
    approval,
    action,
    timestamp,
    expiry,
    audit,
    ownedThread,
    revoked,
    mac,
    selected,
    mayApprove,
    targetCount: targets.length,
  };
}

export const changeRemoteService$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    deviceId: string,
    change: RemoteServiceChange,
    signal: AbortSignal,
  ) => {
    if (
      change.service === "resources" &&
      !(await get(nodeOwnerAccessEnabled$))
    ) {
      return undefined;
    }
    const enabled = await get(servicePermissionsEnabled$);
    signal.throwIfAborted();
    const policy = servicePolicyChange(owner, deviceId, change);
    const { approval, action, timestamp, expiry, audit, mac } = policy;
    const [host] = await get(db$)
      .select({
        userId: hosts.userId,
        capabilities: hosts.supportedCapabilities,
        sessionId: hosts.sessionId,
        appVersion: hosts.appVersion,
        generation: hosts.connectionGeneration,
      })
      .from(hosts)
      .where(
        or(
          ownedConnection(hosts, owner, deviceId),
          and(eq(hosts.id, deviceId), sharedConnection(owner)),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!host) {
      return undefined;
    }
    if (
      change.service === "resources" &&
      !host.capabilities.includes(NODE_RESOURCES_CAPABILITY)
    ) {
      return undefined;
    }
    if (!host.sessionId || mac === isNodeHostSessionId(host.sessionId)) {
      return undefined;
    }
    const desktop = supportsScreenSharing(host.sessionId, host.appVersion);
    if (change.service === "desktop" && !desktop) {
      return undefined;
    }
    if (host.userId !== owner.userId) {
      if (
        change.service === "resources" ||
        change.service === "desktop" ||
        !(await set(mayUseSharedHost$, owner, signal))
      ) {
        return undefined;
      }
      // Serialize with audience edits. A removed member cannot insert a stale
      // grant after the owner's cleanup and regain it on a later invitation.
      const rows = parseRawRows(
        object({ id: uuid() }),
        await set(writeDb$).execute(sql`
       WITH saved AS (
         SELECT ${hosts.id} AS id,${hosts.displayName} AS display_name
         FROM ${hosts} JOIN ${shares} ON ${recipientAccess(owner)}
         WHERE ${eq(hosts.id, deviceId)}
         AND ${eq(hosts.connectionGeneration, host.generation)} AND ${policy.ownedThread}
         FOR SHARE OF ${shares}
       ), changed AS (
          INSERT INTO ${memberGrants} (connection_id,user_id,service,action,expires_at)
          SELECT id,${owner.userId},${change.service},${action},${expiry} FROM saved
          ON CONFLICT(connection_id,user_id,service) DO UPDATE SET action=excluded.action,expires_at=excluded.expires_at
          WHERE NOT ${approval} OR ${memberGrants.action}='ask' OR ${memberGrants.expiresAt}<=${timestamp}
          RETURNING connection_id
       ) SELECT saved.id, ${audit} AS audit_event_id FROM saved JOIN changed ON changed.connection_id=saved.id
      `),
      );
      return rows[0]
        ? { id: deviceId, revoked: false, managed: true }
        : undefined;
    }
    const managed = Boolean(
      !mac && host.capabilities.includes(REMOTE_SHARE_CAPABILITY),
    );
    const canEdit = enabled || managed;
    const rows = parseRawRows(
      object({ id: uuid(), revoked: boolean() }),
      await set(writeDb$).execute(sql`
    WITH owned AS MATERIALIZED (
      SELECT id, display_name, access_allowed, access_expires_at, ${desktop}::boolean AS desktop
      FROM ${hosts} WHERE ${ownedConnection(hosts, owner, deviceId)}
        AND (${canEdit} OR ${hasServiceGrants()})
        AND (NOT ${approval} OR ((${mac} OR NOT access_allowed OR access_expires_at <= ${timestamp}) AND ${policy.mayApprove}))
        AND ${hosts.supportedCapabilities} @> jsonb_build_array(${NODE_TUNNEL_CAPABILITY}::text)
        AND ${eq(hosts.connectionGeneration, host.generation)}
        AND ${policy.ownedThread}
      FOR UPDATE
    ), saved AS (
      UPDATE ${hosts} SET access_allowed=false, access_expires_at=NULL
      FROM owned WHERE ${hosts.id}=owned.id
      RETURNING owned.*
    ), changed AS (
      INSERT INTO ${grants} (connection_id,service,action,expires_at)
      SELECT id,target.service,${action}::text,${expiry} FROM saved
      CROSS JOIN (VALUES ${policy.selected}) AS target(service)
      UNION ALL
      SELECT id,other.service,'allow',access_expires_at FROM saved
      CROSS JOIN (VALUES ('exec'),('fs'),('forward'),('desktop')) AS other(service)
      WHERE NOT ${mac} AND access_allowed AND (access_expires_at IS NULL OR access_expires_at > ${timestamp})
        AND other.service <> ${change.service} AND (other.service <> 'desktop' OR desktop)
      ON CONFLICT (connection_id,service) DO UPDATE
        SET action=excluded.action,expires_at=excluded.expires_at
        WHERE (${mac} OR excluded.service=${change.service}) AND
          (NOT ${approval} OR (${mac} AND ${grants.action}<>'deny') OR ${grants.action}='ask' OR ${grants.expiresAt} <= ${timestamp})
      RETURNING connection_id,service
    ) SELECT saved.id, ${policy.revoked} AS revoked, ${audit} AS audit_event_id FROM saved
      WHERE (SELECT count(*) FROM changed WHERE ${mac} OR changed.service=${change.service})=${policy.targetCount}
  `),
    );
    signal.throwIfAborted();
    return rows[0] ? { ...rows[0], managed } : undefined;
  },
);
