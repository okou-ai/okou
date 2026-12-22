import { command } from "ccstate";
import { and, eq, inArray, or, sql } from "drizzle-orm";
import { object, uuid } from "zod";
import type { RemoteBatchRequest } from "@okouai/api-contracts/contracts/remote-devices";
import {
  computerAccessHours,
  type ComputerAccessDuration,
} from "@okouai/api-contracts/validators/computer-access";
import {
  remoteBatchItems,
  matchesRemoteScope,
  type RemoteBatchItem,
  remoteApprovalScope,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import { remoteApprovalRequests as requests } from "@okouai/db/schema/remote-approval-request";
import { remoteServiceGrants as grants } from "@okouai/db/schema/remote-service-grant";
import {
  remoteMemberGrants as members,
  remoteShares as shares,
} from "@okouai/db/schema/remote-sharing";
import { parseRawRows } from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";
import { safeJsonParse } from "../utils";
import { auditEventSql, auditDetailsSql } from "./audit-event-sql";
import { computerGrantAllowed } from "./computer-access-limit";
import {
  computerUseHostAvailability$,
  hostAvailabilityFields,
} from "./computer-use.service";
import { recipientAccess, sharedConnection } from "./remote-audience";
import {
  remoteDeviceStatementTime,
  remoteDeviceRunActive,
  type RemoteDeviceOwner,
} from "./remote-device-access";
import {
  ownedConnection,
  readRemoteDeviceDirectory$,
} from "./remote-device-directory";

function payload(request: RemoteBatchRequest) {
  return JSON.stringify([request.items, request.callbackPrompt]);
}

export const requestRemoteBatch$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner,
    runId: string,
    request: RemoteBatchRequest,
    signal: AbortSignal,
  ) => {
    const items = remoteBatchItems.safeParse(safeJsonParse(request.items));
    if (!items.success) {
      return false;
    }
    const active = remoteDeviceRunActive(owner, runId, request.threadId);
    signal.throwIfAborted();
    const result = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(sql`
        INSERT INTO ${requests} (id, thread_id, payload)
        SELECT ${request.actionId}::uuid, ${request.threadId}::uuid, ${payload(request)}
        WHERE ${active}
        ON CONFLICT DO NOTHING
        RETURNING id`),
    );
    signal.throwIfAborted();
    return result.length === 1;
  },
);

type Target = {
  id: string;
  generation: number;
  ownerId: string;
  items: RemoteBatchItem[];
};

function batchWrite(
  owner: RemoteDeviceOwner,
  request: RemoteBatchRequest,
  duration: ComputerAccessDuration,
  devices: Target[],
) {
  const start = remoteDeviceStatementTime();
  const hours = computerAccessHours[duration];
  const expiry =
    hours === null
      ? sql`NULL::timestamp`
      : sql`${start}+${hours}::int*interval '1 hour'`;
  const rows = devices.flatMap((device) => {
    return device.items.flatMap((item) => {
      return item.operations.map((op) => {
        return sql`(${device.id}::uuid,${device.generation}::bigint,${op}::text)`;
      });
    });
  });
  const audit = auditEventSql({
    ...owner,
    threadId: request.threadId,
    type: "remote_device",
    action: "device.access_changed",
    deviceId: sql`d.id`,
    connectionId: sql`d.id`,
    connectionKind: "desktop",
    details: auditDetailsSql({
      displayName: sql`d.display_name`,
      allowed: true,
      expiresAt: expiry,
      permissions: sql`(
        SELECT jsonb_agg(jsonb_build_object(
          'permission', service, 'action', 'allow',
          'expiresAt', to_char(${expiry}, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
        ) ORDER BY service)
        FROM changed WHERE connection_id = d.id
      )`,
    }),
  });
  // Check the policy before locking hosts or grants, in the same order as a
  // tightening. A disallowed duration leaves the nonempty batch with no targets.
  // Both branches depend on the same locked request. A missing host, changed
  // generation, revoked share or denial prevents claiming even one permission.
  // If a denial is inserted concurrently, the NOT NULL constraint on action
  // aborts the entire statement instead of overwriting the denial.
  return sql`
    WITH targets(id, generation, service) AS MATERIALIZED (
      SELECT * FROM (VALUES ${sql.join(rows, sql`, `)}) AS requested
      WHERE ${computerGrantAllowed(owner.orgId, "allow", hours)}
    ), owned AS MATERIALIZED (
      SELECT ${hosts.id} AS id, ${hosts.displayName} AS display_name
      FROM ${hosts}
      WHERE ${ownedConnection(owner)}
        AND (${hosts.id}, ${hosts.connectionGeneration}) IN (SELECT id, generation FROM targets)
        AND NOT (${hosts.accessAllowed} AND (${hosts.accessExpiresAt} IS NULL OR ${hosts.accessExpiresAt} > ${start}))
      ORDER BY ${hosts.id} FOR UPDATE
    ), shared AS MATERIALIZED (
      SELECT ${hosts.id} AS id, ${hosts.displayName} AS display_name
      FROM ${hosts} JOIN ${shares} ON ${recipientAccess(owner)}
      WHERE (${hosts.id}, ${hosts.connectionGeneration}) IN (SELECT id, generation FROM targets)
      ORDER BY ${hosts.id} FOR SHARE OF ${shares}, ${hosts}
    ), devices AS (
      SELECT * FROM owned UNION ALL SELECT * FROM shared
    ), policies AS MATERIALIZED (
      SELECT g.action FROM ${grants} g
      JOIN owned d ON d.id = g.connection_id
      JOIN targets t ON t.id = d.id AND t.service = g.service
      ORDER BY d.id, g.service FOR UPDATE OF g
    ), member_policies AS MATERIALIZED (
      SELECT g.action FROM ${members} g
      JOIN shared d ON d.id = g.connection_id
      JOIN targets t ON t.id = d.id AND t.service = g.service
      WHERE g.user_id = ${owner.userId}
      ORDER BY d.id, g.service FOR UPDATE OF g
    ), claimed AS (
      UPDATE ${requests} SET approved_at = ${start}
      WHERE id = ${request.actionId} AND thread_id = ${request.threadId}
        AND approved_at IS NULL AND payload = ${payload(request)}
        AND EXISTS (
          SELECT 1 FROM ${chatThreads}
          WHERE ${eq(chatThreads.id, request.threadId)}
            AND ${eq(chatThreads.userId, owner.userId)}
            AND ${eq(chatThreads.orgId, owner.orgId)}
        )
        AND (SELECT count(*) FROM devices) = ${devices.length}
        AND NOT EXISTS (SELECT 1 FROM policies WHERE action = 'deny')
        AND NOT EXISTS (SELECT 1 FROM member_policies WHERE action = 'deny')
      RETURNING id
    ), owner_changes AS (
      INSERT INTO ${grants} (connection_id, service, action, expires_at)
      SELECT t.id, t.service, 'allow', ${expiry}
      FROM targets t JOIN owned d ON d.id = t.id CROSS JOIN claimed
      ON CONFLICT (connection_id, service) DO UPDATE SET
        action = CASE WHEN ${grants.action} <> 'deny' THEN 'allow' END,
        expires_at = excluded.expires_at
      WHERE ${grants.action} <> 'allow' OR ${grants.expiresAt} <= ${start}
      RETURNING connection_id, service
    ), member_changes AS (
      INSERT INTO ${members} (connection_id, user_id, service, action, expires_at)
      SELECT t.id, ${owner.userId}, t.service, 'allow', ${expiry}
      FROM targets t JOIN shared d ON d.id = t.id CROSS JOIN claimed
      ON CONFLICT (connection_id, user_id, service) DO UPDATE SET
        action = CASE WHEN ${members.action} <> 'deny' THEN 'allow' END,
        expires_at = excluded.expires_at
      WHERE ${members.action} <> 'allow' OR ${members.expiresAt} <= ${start}
      RETURNING connection_id, service
    ), changed AS (
      SELECT * FROM owner_changes UNION ALL SELECT * FROM member_changes
    )
    SELECT d.id, CASE WHEN EXISTS (SELECT 1 FROM changed WHERE connection_id = d.id)
      THEN ${audit} END AS audit_id
    FROM devices d CROSS JOIN claimed
  `;
}

export const approveRemoteBatch$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    request: RemoteBatchRequest & { expiresIn: ComputerAccessDuration },
    signal: AbortSignal,
  ) => {
    const items = remoteBatchItems.safeParse(safeJsonParse(request.items));
    if (!items.success) {
      return;
    }
    const ids = [
      ...new Set(
        items.data.map((item) => {
          return item.deviceId;
        }),
      ),
    ];
    const rows = await get(db$)
      .select({ host: hostAvailabilityFields })
      .from(hosts)
      .where(
        and(
          inArray(hosts.id, ids),
          or(ownedConnection(owner), sharedConnection(owner)),
        ),
      );
    signal.throwIfAborted();
    if (rows.length !== ids.length) {
      return;
    }
    const directory = await set(
      readRemoteDeviceDirectory$,
      owner,
      undefined,
      signal,
    );
    signal.throwIfAborted();
    const devices: Target[] = [];
    for (const { host: row } of rows) {
      const device = directory.find((d) => {
        return d.id === row.id;
      });
      if (!device || !row.sessionId) {
        return;
      }
      const requested = items.data.filter((item) => {
        return item.deviceId === row.id;
      });
      for (const item of requested) {
        const scope = remoteApprovalScope(device, item.service);
        if (
          !scope ||
          !matchesRemoteScope(item, scope.services) ||
          scope.services.some((p) => {
            return p.action === "deny";
          })
        ) {
          return;
        }
      }
      const availability = await set(computerUseHostAvailability$, row, signal);
      signal.throwIfAborted();
      if (!availability.online) {
        return;
      }
      devices.push({
        id: row.id,
        generation: row.connectionGeneration,
        ownerId: row.userId,
        items: requested,
      });
    }
    signal.throwIfAborted();
    const result = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(
        batchWrite(owner, request, request.expiresIn, devices),
      ),
    );
    signal.throwIfAborted();
    return result.length === devices.length ? devices : undefined;
  },
);
