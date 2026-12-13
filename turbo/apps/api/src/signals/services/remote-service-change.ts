import { servicePermissionsEnabled$ } from "./remote-service-feature";
import { NODE_TUNNEL_CAPABILITY } from "@okouai/api-contracts/contracts/node-tunnel";
import type { RemoteServiceChange } from "@okouai/api-contracts/contracts/remote-devices";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import { remoteServiceGrants as grants } from "@okouai/db/schema/remote-service-grant";
import { command } from "ccstate";
import { and, eq, gt, sql } from "drizzle-orm";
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
import { hasServiceGrants } from "./remote-service-access";

const hours = { "1h": 1, "24h": 24, "7d": 168, always: null } as const;

export const changeRemoteService$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    deviceId: string,
    change: RemoteServiceChange,
    signal: AbortSignal,
  ) => {
    const enabled = await get(servicePermissionsEnabled$);
    signal.throwIfAborted();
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
    const [host] = await get(db$)
      .select({
        sessionId: hosts.sessionId,
        appVersion: hosts.appVersion,
        generation: hosts.connectionGeneration,
      })
      .from(hosts)
      .where(ownedConnection(hosts, owner, deviceId))
      .limit(1);
    signal.throwIfAborted();
    if (!host) {
      return undefined;
    }
    const desktop = Boolean(
      host.sessionId &&
      host.appVersion &&
      supportsScreenSharing(host.sessionId, host.appVersion),
    );
    if (change.service === "desktop" && !desktop) {
      return undefined;
    }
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
    // Lock this registration and retire the legacy grant in the same statement
    // that copies its remaining lifetime to the other existing services.
    const cutoff = action === "allow" ? expiry : timestamp;
    const revoked =
      approval || (action === "allow" && duration === null)
        ? sql`false`
        : sql`COALESCE(
      (SELECT ${eq(grants.action, "allow")} AND
          (${grants.expiresAt} IS NULL OR ${gt(grants.expiresAt, cutoff)})
        FROM ${grants}
        WHERE ${grants.connectionId}=saved.id AND ${eq(grants.service, change.service)}),
      saved.access_allowed AND
        (saved.access_expires_at IS NULL OR saved.access_expires_at > ${cutoff}),
      false)`;
    const ownedThread = threadId
      ? sql`EXISTS (SELECT 1 FROM ${chatThreads} WHERE ${and(eq(chatThreads.id, threadId), eq(chatThreads.orgId, owner.orgId), eq(chatThreads.userId, owner.userId))})`
      : sql`TRUE`;
    const rows = parseRawRows(
      object({ id: uuid(), revoked: boolean() }),
      await set(writeDb$).execute(sql`
    WITH owned AS MATERIALIZED (
      SELECT id, display_name, access_allowed, access_expires_at, ${desktop}::boolean AS desktop
      FROM ${hosts} WHERE ${ownedConnection(hosts, owner, deviceId)}
        AND (${enabled} OR ${hasServiceGrants()})
        AND (NOT ${approval} OR NOT access_allowed OR access_expires_at <= ${timestamp})
        AND ${hosts.supportedCapabilities} @> jsonb_build_array(${NODE_TUNNEL_CAPABILITY}::text)
        AND ${eq(hosts.connectionGeneration, host.generation)}
        AND ${ownedThread}
      FOR UPDATE
    ), saved AS (
      UPDATE ${hosts} SET access_allowed=false, access_expires_at=NULL
      FROM owned WHERE ${hosts.id}=owned.id
      RETURNING owned.*
    ), changed AS (
      INSERT INTO ${grants} (connection_id,service,action,expires_at)
      SELECT id,${change.service}::text,${action}::text,${expiry} FROM saved
      UNION ALL
      SELECT id,other.service,'allow',access_expires_at FROM saved
      CROSS JOIN (VALUES ('exec'),('fs'),('forward'),('desktop')) AS other(service)
      WHERE access_allowed AND (access_expires_at IS NULL OR access_expires_at > ${timestamp})
        AND other.service <> ${change.service} AND (other.service <> 'desktop' OR desktop)
      ON CONFLICT (connection_id,service) DO UPDATE
        SET action=excluded.action,expires_at=excluded.expires_at
        WHERE excluded.service=${change.service} AND
          (NOT ${approval} OR ${grants.action}='ask' OR ${grants.expiresAt} <= ${timestamp})
      RETURNING connection_id,service
    ) SELECT saved.id, ${revoked} AS revoked, ${audit} AS audit_event_id FROM saved JOIN changed ON changed.connection_id=saved.id
      WHERE changed.service=${change.service}
  `),
    );
    signal.throwIfAborted();
    return rows[0];
  },
);
