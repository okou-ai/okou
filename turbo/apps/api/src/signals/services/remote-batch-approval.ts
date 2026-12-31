import { now } from "../../lib/time";
import { chatActionRequests } from "@okouai/db/schema/chat-action-request";
import type { ChatActionDecision } from "@okouai/api-contracts/contracts/chat-actions";
import {
  decisionWrite$,
  type ActionRow,
  type ActionWrite,
} from "./chat-action-continuation";
import { registeredEndpointSql } from "./computer-use-endpoint";
import { command } from "ccstate";
import { and, eq, inArray, isNull, or, sql, type SQL } from "drizzle-orm";
import { object, uuid } from "zod";
import type {
  RemoteBatchRequest,
  RemoteRunBatchRequest,
} from "@okouai/api-contracts/contracts/remote-devices";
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
  ownedConnection,
  type RemoteDeviceOwner,
} from "./remote-device-access";
import { readRemoteDeviceDirectory$ } from "./remote-device-directory";

function payload(request: RemoteBatchRequest) {
  return "callbackPrompt" in request
    ? JSON.stringify([request.items, request.callbackPrompt])
    : request.items;
}

export const requestRemoteBatch$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner,
    credentialActive: SQL,
    request: RemoteRunBatchRequest,
    signal: AbortSignal,
  ) => {
    const items = remoteBatchItems.safeParse(safeJsonParse(request.items));
    if (!items.success) {
      return false;
    }
    const result = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(sql`
        INSERT INTO ${requests} (id, org_id, user_id, thread_id, payload)
        SELECT ${request.actionId}::uuid, ${owner.orgId}, ${owner.userId}, ${request.threadId}::uuid, ${payload(request)}
        WHERE ${credentialActive}
        ON CONFLICT DO NOTHING
        RETURNING id`),
    );
    signal.throwIfAborted();
    return result.length === 1;
  },
);

function approvalOwner(owner: RemoteDeviceOwner, request: RemoteBatchRequest) {
  const owned = and(
    eq(requests.userId, owner.userId),
    eq(requests.orgId, owner.orgId),
  );
  if (!("threadId" in request)) {
    return and(owned, isNull(requests.threadId));
  }
  // Outgoing APIs only recorded the thread. Remove this branch once those
  // writers and rollback targets retire and no pending ownerless requests
  // remain (#60703). A stored principal always takes precedence.
  const legacy = sql`(${requests.userId} IS NULL AND ${requests.orgId} IS NULL AND EXISTS (
          SELECT 1 FROM ${chatThreads}
          WHERE ${eq(chatThreads.id, request.threadId)}
            AND ${eq(chatThreads.userId, owner.userId)}
            AND ${eq(chatThreads.orgId, owner.orgId)}
        ))`;
  return and(eq(requests.threadId, request.threadId), or(owned, legacy));
}

export function standaloneRequest(owner: RemoteDeviceOwner, actionId: string) {
  return and(
    eq(requests.id, actionId),
    eq(requests.orgId, owner.orgId),
    eq(requests.userId, owner.userId),
    isNull(requests.threadId),
  );
}

export const readStandaloneRequest$ = command(
  async (
    { get },
    owner: RemoteDeviceOwner,
    actionId: string,
    active: SQL | undefined,
    signal: AbortSignal,
  ) => {
    const [action] = await get(db$)
      .select({
        args: chatActionRequests.arguments,
        outcome: chatActionRequests.outcome,
        expiresAt: chatActionRequests.expiresAt,
      })
      .from(chatActionRequests)
      .where(
        and(
          eq(chatActionRequests.id, actionId),
          eq(chatActionRequests.userId, owner.userId),
          eq(chatActionRequests.orgId, owner.orgId),
          eq(chatActionRequests.actionType, "remote.access"),
          isNull(chatActionRequests.chatThreadId),
          active,
        ),
      );
    signal.throwIfAborted();
    if (action && "items" in action.args) {
      const status =
        action.outcome === "approved"
          ? ("approved" as const)
          : action.outcome === null && action.expiresAt.getTime() > now()
            ? ("pending" as const)
            : ("denied" as const);
      return { actionId, items: JSON.stringify(action.args.items), status };
    }
    const [row] = await get(db$)
      .select({
        items: requests.payload,
        approved: requests.approvedAt,
        denied: requests.deniedAt,
      })
      .from(requests)
      .where(and(standaloneRequest(owner, actionId), active))
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return;
    }
    const status = row.approved
      ? ("approved" as const)
      : row.denied
        ? ("denied" as const)
        : ("pending" as const);
    return { actionId, items: row.items, status };
  },
);

type Target = {
  id: string;
  endpointId: string;
  ownerId: string;
  items: RemoteBatchItem[];
};

type BatchWriteRequest =
  RemoteBatchRequest | { write: ActionWrite; threadId: string | null };

function batchWrite(
  owner: RemoteDeviceOwner,
  request: BatchWriteRequest,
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
        return sql`(${device.id}::uuid,${device.endpointId}::text,${op}::text)`;
      });
    });
  });
  const audit = auditEventSql({
    ...owner,
    threadId: "threadId" in request ? request.threadId : null,
    type: "remote_device",
    action: "device.access_changed",
    deviceId: sql`d.id`,
    connectionId: sql`d.id`,
    connectionKind: sql`d.host_kind`,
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
  const resource = sql`(SELECT count(*) FROM devices) = ${devices.length}
        AND NOT EXISTS (SELECT 1 FROM policies WHERE action = 'deny')
        AND NOT EXISTS (SELECT 1 FROM member_policies WHERE action = 'deny')
        AND ${computerGrantAllowed(owner.orgId, "allow", hours)}`;
  const claim =
    "write" in request
      ? request.write.claim(
          resource,
          sql`jsonb_build_object('grantUntil',to_char(${expiry},'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'))`,
        )
      : sql`
      UPDATE ${requests} SET approved_at = ${start}
      WHERE id = ${request.actionId}
        AND approved_at IS NULL AND denied_at IS NULL AND payload = ${payload(request)}
        AND ${approvalOwner(owner, request)}
        AND ${resource}
      RETURNING id`;
  // Both branches depend on the same locked request. A missing host, changed
  // endpoint, revoked share or denial prevents claiming even one permission.
  // If a denial is inserted concurrently, the NOT NULL constraint on action
  // aborts the entire statement instead of overwriting the denial.
  return sql`
    WITH targets(id, endpoint_id, service) AS (VALUES ${sql.join(rows, sql`, `)}),
    owned AS MATERIALIZED (
      SELECT ${hosts.id} AS id, ${hosts.displayName} AS display_name, ${hosts.hostKind} AS host_kind
      FROM ${hosts}
      WHERE ${ownedConnection(owner)}
        AND (${hosts.id}, ${registeredEndpointSql}) IN (SELECT id, endpoint_id FROM targets) AND ${hosts.status} = 'online'
        AND NOT (${hosts.accessAllowed} AND (${hosts.accessExpiresAt} IS NULL OR ${hosts.accessExpiresAt} > ${start}))
      ORDER BY ${hosts.id} FOR UPDATE
    ), shared AS MATERIALIZED (
      SELECT ${hosts.id} AS id, ${hosts.displayName} AS display_name, ${hosts.hostKind} AS host_kind
      FROM ${hosts} JOIN ${shares} ON ${recipientAccess(owner)}
      WHERE (${hosts.id}, ${registeredEndpointSql}) IN (SELECT id, endpoint_id FROM targets) AND ${hosts.status} = 'online'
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
      ${claim}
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
    ${"write" in request ? request.write.continuation : sql.empty()}
    SELECT d.id, CASE WHEN EXISTS (SELECT 1 FROM changed WHERE connection_id = d.id)
      THEN ${audit} END AS audit_id
    FROM devices d CROSS JOIN claimed
  `;
}

type ChatBatch = {
  row: ActionRow;
  decision: Extract<ChatActionDecision, { choice: "approve" }>;
  items: RemoteBatchItem[];
};

// The receipt and grants are inserted by the same guarded statement. A
// rejected claim never queues a message describing access that was not given.
function remoteReceipt(request: ChatBatch, devices: Target[]) {
  const granted = new Set(
    devices.map((device) => {
      return device.id;
    }),
  );
  const results = request.items.map(({ deviceId, service }) => {
    return {
      deviceId,
      service,
      status: granted.has(deviceId) ? "granted" : "offline",
    };
  });
  const text = [
    request.row.resumePrompt,
    "Device access results. Offline devices received no access from this decision.",
    JSON.stringify({
      actionId: request.row.id,
      duration: request.decision.duration,
      results,
    }),
  ].join("\n");
  return {
    message: {
      version: 1 as const,
      parts: [{ type: "additional_info" as const, text }],
    },
  };
}

function deviceIds(items: RemoteBatchItem[]) {
  return [
    ...new Set(
      items.map((item) => {
        return item.deviceId;
      }),
    ),
  ];
}

function remoteClaim(write: ActionWrite, ids: string[], devices: Target[]) {
  const onlineIds = new Set(
    devices.map((device) => {
      return device.id;
    }),
  );
  const offlineDeviceIds = ids.filter((id) => {
    return !onlineIds.has(id);
  });
  const receipt = sql`${JSON.stringify({ offlineDeviceIds })}::jsonb`;
  return (guard: SQL, facts?: SQL) => {
    return write.claim(guard, facts ? sql`${receipt} || ${facts}` : receipt);
  };
}

export const approveRemoteBatch$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    request: (RemoteBatchRequest | ChatBatch) & {
      expiresIn: ComputerAccessDuration;
    },
    signal: AbortSignal,
  ) => {
    const items =
      "row" in request
        ? request.items
        : remoteBatchItems.safeParse(safeJsonParse(request.items)).data;
    if (!items) {
      return;
    }
    const chat = "row" in request && request.row.chatThreadId !== null;
    const ids = deviceIds(items);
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
      if (!device) {
        return;
      }
      const requested = items.filter((item) => {
        return item.deviceId === row.id;
      });
      if (
        !requested.every((item) => {
          const scope = remoteApprovalScope(device, item.service);
          return (
            scope &&
            matchesRemoteScope(item, scope.services) &&
            scope.services.every((policy) => {
              return policy.action !== "deny";
            })
          );
        })
      ) {
        return;
      }
      const online =
        row.sessionId &&
        row.irohTransport &&
        (await set(computerUseHostAvailability$, row, signal)).online;
      signal.throwIfAborted();
      if (!online || !row.irohTransport) {
        if (chat) {
          continue;
        }
        return;
      }
      devices.push({
        id: row.id,
        endpointId: row.irohTransport.endpointId,
        ownerId: row.userId,
        items: requested,
      });
    }
    signal.throwIfAborted();
    let batch: BatchWriteRequest;
    if ("row" in request) {
      const write = await set(
        decisionWrite$,
        request.row,
        request.decision,
        signal,
        remoteReceipt(request, devices),
      );
      signal.throwIfAborted();
      if (!write) {
        return;
      }
      const claim = remoteClaim(write, ids, devices);
      // Even a wholly offline batch has a decision and exactly one receipt.
      if (!devices.length) {
        const guard = computerGrantAllowed(
          owner.orgId,
          "allow",
          computerAccessHours[request.expiresIn],
        );
        const [claimed] = parseRawRows(
          object({ id: uuid() }),
          await set(writeDb$).execute(
            sql`WITH claimed AS (${claim(guard)})${write.continuation} SELECT id FROM claimed`,
          ),
        );
        signal.throwIfAborted();
        return claimed ? devices : undefined;
      }
      batch = {
        write: { ...write, claim },
        threadId: request.row.chatThreadId,
      };
    } else {
      batch = request;
    }
    const result = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(
        batchWrite(owner, batch, request.expiresIn, devices),
      ),
    );
    signal.throwIfAborted();
    return result.length === devices.length ? devices : undefined;
  },
);
