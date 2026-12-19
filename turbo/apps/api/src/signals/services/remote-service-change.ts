import { sharedConnection, recipientAccess } from "./remote-audience";
import {
  remoteMemberGrants as memberGrants,
  remoteMemberVersions as versions,
  remoteShares as shares,
} from "@okouai/db/schema/remote-sharing";
import { mayUseSharedHost$ } from "./remote-sharing";
import {
  REMOTE_SHARE_CAPABILITY,
  type RemoteServiceChange,
} from "@okouai/api-contracts/contracts/remote-devices";
import { isNodeHostSessionId } from "./computer-use-host-auth.service";
import {
  NODE_SCREEN_CAPABILITY,
  NODE_RESOURCES_CAPABILITY,
  NODE_TUNNEL_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
  NODE_V3_PRESENCE,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import { remoteServiceGrants as grants } from "@okouai/db/schema/remote-service-grant";
import { command } from "ccstate";
import { and, eq, gt, sql, or } from "drizzle-orm";
import { boolean, object, string, uuid } from "zod";
import {
  parseRawRows,
  pgTimestampWithoutTimezoneToDateSchema,
} from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";
import { auditEventSql, auditDetailsSql } from "./audit-event-sql";
import {
  remoteDeviceStatementTime,
  type RemoteDeviceOwner,
} from "./remote-device-access";
import { availableServices } from "./remote-service-access";
import { ownedConnection } from "./remote-device-directory";
import {
  remoteServiceGroup,
  remoteServiceSchema,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { computerAccessHours } from "@okouai/api-contracts/validators/computer-access";
import { computerGrantAllowed } from "./computer-access-limit";

// Installed iOS sends a connection ID with no service. This target is
// internal to approval and cannot be selected through service settings.
export type ServiceChange =
  | RemoteServiceChange
  | {
      service: "ios-connection";
      action: "approve";
      threadId: string;
    };

const savedChange = object({
  id: uuid(),
  displayName: string(),
  expiresAt: pgTimestampWithoutTimezoneToDateSchema.nullable(),
});

function serviceTargets(
  service: ServiceChange["service"],
  includeDesktop: boolean,
  includeResources: boolean,
) {
  const batch = service === "all" || service === "mac";
  // Installed iOS confirms the entire device. Include only operations
  // available to this recipient, preserving denials and longer grants.
  const legacyNode = service === "ios-connection";
  const control = service === "control";
  const targets = batch
    ? remoteServiceSchema.options
    : legacyNode
      ? availableServices(includeDesktop, includeResources)
      : control
        ? availableServices(includeDesktop, includeResources).filter((item) => {
            return remoteServiceGroup(item) === "control";
          })
        : [service];
  const selected = sql.join(
    targets.map((item) => {
      return sql`(${item}::text)`;
    }),
    sql`,`,
  );
  return { batch, legacyNode, control, targets, selected };
}

function serviceGrantHours(change: ServiceChange) {
  if (change.action === "approve") {
    return "expiresIn" in change && change.expiresIn
      ? computerAccessHours[change.expiresIn]
      : 1;
  }
  return change.action === "allow"
    ? computerAccessHours[change.expiresIn]
    : null;
}

function servicePolicyChange(
  owner: RemoteDeviceOwner,
  deviceId: string,
  change: ServiceChange,
  {
    desktop: includeDesktop,
    resources: includeResources,
  }: { desktop: boolean; resources: boolean },
) {
  const approval = change.action === "approve";
  const action = approval ? "allow" : change.action;
  const duration = serviceGrantHours(change);
  const timestamp = remoteDeviceStatementTime();
  const expiry =
    duration === null
      ? sql`NULL::timestamp`
      : sql`${timestamp} + ${duration}::integer * interval '1 hour'`;
  const threadId = approval ? change.threadId : undefined;
  const cutoff = action === "allow" ? expiry : timestamp;
  const { batch, legacyNode, control, targets, selected } = serviceTargets(
    change.service,
    includeDesktop,
    includeResources,
  );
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
      permissions: sql`(SELECT jsonb_agg(jsonb_build_object(
          'permission', service, 'action', 'allow',
          'expiresAt', to_char(expires_at, 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')
        ) ORDER BY service) FROM changed WHERE service IN (VALUES ${selected}))`,
      allowed: action === "allow",
      expiresAt: expiry,
    }),
  });
  // Existing clients have no way to represent a partial decision. Do not let
  // an old confirmation replace a custom grant or undo an explicit denial.
  const mayApprove =
    batch || control
      ? sql`NOT EXISTS (
      SELECT 1 FROM ${grants} WHERE ${grants.connectionId}=${hosts.id}
        AND ${grants.service} IN (VALUES ${selected})
        AND (${eq(grants.action, "deny")} OR
          (${change.service === "mac"} AND ${eq(grants.action, "allow")} AND
           (${grants.expiresAt} IS NULL OR ${gt(grants.expiresAt, timestamp)})))
    )`
      : sql`true`;
  const revoked =
    approval || (action === "allow" && duration === null)
      ? sql`false`
      : sql`COALESCE(
      (SELECT bool_or(${eq(grants.action, "allow")} AND
          (${grants.expiresAt} IS NULL OR ${gt(grants.expiresAt, cutoff)})
        )
        FROM ${grants}
        WHERE ${grants.connectionId}=owned.id AND ${grants.service} IN (VALUES ${selected})),
      owned.access_allowed AND
        (owned.access_expires_at IS NULL OR owned.access_expires_at > ${cutoff}),
      false)`;
  const ownedThread = threadId
    ? sql`EXISTS (SELECT 1 FROM ${chatThreads} WHERE ${and(eq(chatThreads.id, threadId), eq(chatThreads.orgId, owner.orgId), eq(chatThreads.userId, owner.userId))})`
    : sql`TRUE`;
  return {
    approval,
    action,
    timestamp,
    expiry,
    ownedThread,
    withinLimit: computerGrantAllowed(owner.orgId, action, duration),
    revoked,
    batch,
    selected,
    targets,
    mayApprove,
    legacyNode,
    // Existing clients grant one hour. Never shorten a longer grant.
    replaceThrough:
      legacyNode || (control && approval && !("expiresIn" in change))
        ? expiry
        : timestamp,
    memberMayApprove:
      control && approval
        ? sql`NOT EXISTS (
      SELECT 1 FROM ${memberGrants}
      WHERE ${memberGrants.connectionId}=${hosts.id} AND ${eq(memberGrants.userId, owner.userId)}
        AND ${memberGrants.service} IN (VALUES ${selected}) AND ${eq(memberGrants.action, "deny")}
    )`
        : sql`true`,
    result: sql`saved.id, saved.display_name AS "displayName", ${expiry} AS "expiresAt", ${audit} AS audit_event_id`,
    changed:
      legacyNode || batch || control
        ? sql`EXISTS (SELECT 1 FROM changed)`
        : sql`(SELECT count(*) FROM changed WHERE changed.service IN (VALUES ${selected}))=${targets.length}`,
  };
}

function supportsTarget(
  service: ServiceChange["service"],
  capabilities: readonly string[],
  desktop: boolean,
  node: boolean,
  own: boolean,
) {
  switch (service) {
    case "all":
    case "mac": {
      return !node && own;
    }
    case "resources": {
      return capabilities.includes(NODE_RESOURCES_CAPABILITY);
    }
    case "desktop": {
      return desktop;
    }
    default: {
      return true;
    }
  }
}

// Advance revocations atomically with the grant change. A regrant between
// notification and fetch must never resurrect a session closed by this write.
function saveHostAccess(policy: ReturnType<typeof servicePolicyChange>) {
  const control = policy.targets.some((target) => {
    return target !== "forward";
  });
  const network = policy.targets.includes("forward");
  return sql`previous AS (
      SELECT owned.*, ${policy.revoked} AS revoked FROM owned
    ), saved AS (
      UPDATE ${hosts} SET access_allowed=false, access_expires_at=NULL,
        control_revocation=control_revocation + CASE WHEN ${control} AND previous.revoked THEN 1 ELSE 0 END,
        network_revocation=network_revocation + CASE WHEN ${network} AND previous.revoked THEN 1 ELSE 0 END
      FROM previous WHERE ${hosts.id}=previous.id
      RETURNING previous.*
    )`;
}

// The sibling CTE reads the previous grant snapshot. Only a lost or
// shortened operation advances its group, once even for a batch decision.
function advanceMemberVersions(owner: RemoteDeviceOwner) {
  return sql`revoked AS (
         SELECT changed.connection_id,
           bool_or(changed.service <> 'forward')::int AS control,
           bool_or(changed.service = 'forward')::int AS network
         FROM changed
         JOIN ${memberGrants} previous ON previous.connection_id=changed.connection_id
           AND previous.user_id=${owner.userId} AND previous.service=changed.service
         WHERE previous.action='allow' AND (
           changed.action <> 'allow' OR (changed.expires_at IS NOT NULL AND
             (previous.expires_at IS NULL OR previous.expires_at > changed.expires_at))
         )
         GROUP BY changed.connection_id
       ), advanced AS (
         INSERT INTO ${versions} (connection_id,user_id,control,network)
         SELECT connection_id,${owner.userId},control,network FROM revoked
         ON CONFLICT(connection_id,user_id) DO UPDATE SET
           control=${versions.control}+excluded.control,
           network=${versions.network}+excluded.network
       )`;
}

export const changeRemoteService$ = command(
  async (
    { get, set },
    owner: RemoteDeviceOwner,
    deviceId: string,
    requested: ServiceChange,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const [host] = await get(db$)
      .select({
        userId: hosts.userId,
        capabilities: hosts.supportedCapabilities,
        sessionId: hosts.sessionId,
        generation: hosts.connectionGeneration,
      })
      .from(hosts)
      .where(
        or(
          ownedConnection(owner, deviceId),
          and(eq(hosts.id, deviceId), sharedConnection(owner)),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!host?.sessionId) {
      return undefined;
    }
    const node = isNodeHostSessionId(host.sessionId);
    const change =
      requested.service === "ios-connection" && !node
        ? { ...requested, service: "mac" as const }
        : requested;
    const desktop = host.capabilities.includes(NODE_SCREEN_CAPABILITY);
    const own = host.userId === owner.userId;
    const policy = servicePolicyChange(owner, deviceId, change, {
      desktop: desktop && own,
      resources: own && host.capabilities.includes(NODE_RESOURCES_CAPABILITY),
    });
    const { approval, action, timestamp, expiry, batch, legacyNode } = policy;
    if (
      !supportsTarget(change.service, host.capabilities, desktop, node, own)
    ) {
      return undefined;
    }
    if (!own) {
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
        savedChange,
        await set(writeDb$).execute(sql`
       WITH saved AS (
         SELECT ${hosts.id} AS id,${hosts.displayName} AS display_name
         FROM ${hosts} JOIN ${shares} ON ${recipientAccess(owner)}
         WHERE ${eq(hosts.id, deviceId)}
         AND ${eq(hosts.connectionGeneration, host.generation)} AND ${policy.ownedThread}
         AND ${policy.memberMayApprove} AND ${policy.withinLimit}
         FOR SHARE OF ${shares}
       ), changed AS (
          INSERT INTO ${memberGrants} (connection_id,user_id,service,action,expires_at)
          SELECT id,${owner.userId},target.service,${action},${expiry} FROM saved
          CROSS JOIN (VALUES ${policy.selected}) AS target(service)
          ON CONFLICT(connection_id,user_id,service) DO UPDATE SET action=excluded.action,expires_at=excluded.expires_at
          WHERE NOT ${approval} OR ${memberGrants.action}='ask' OR ${memberGrants.expiresAt}<=${policy.replaceThrough}
          RETURNING connection_id,service,action,expires_at
       ), ${advanceMemberVersions(owner)} SELECT ${policy.result} FROM saved WHERE EXISTS (SELECT 1 FROM changed)
      `),
      );
      return rows[0]
        ? {
            ...rows[0],
            services: policy.targets,
            revoked: false,
            managed: true,
            hostOwnerId: host.userId,
          }
        : undefined;
    }
    const managed = node && host.capabilities.includes(REMOTE_SHARE_CAPABILITY);
    const rows = parseRawRows(
      savedChange.extend({ revoked: boolean() }),
      await set(writeDb$).execute(sql`
    WITH owned AS MATERIALIZED (
      SELECT id, display_name, access_allowed, access_expires_at, ${desktop}::boolean AS desktop
      FROM ${hosts} WHERE ${ownedConnection(owner, deviceId)}
        AND (NOT ${approval} OR ((${batch} OR NOT access_allowed OR access_expires_at <= ${timestamp}) AND ${policy.mayApprove}))
        AND (${hosts.supportedCapabilities} @> jsonb_build_array(${NODE_TUNNEL_CAPABILITY}::text)
          OR ${hosts.supportedCapabilities} @> jsonb_build_array(${NODE_TUNNEL_V3_CAPABILITY}::text, ${NODE_V3_PRESENCE}::text))
        AND ${eq(hosts.connectionGeneration, host.generation)}
        AND ${policy.ownedThread} AND ${policy.withinLimit}
      FOR UPDATE
    ), ${saveHostAccess(policy)}, changed AS (
      INSERT INTO ${grants} (connection_id,service,action,expires_at)
      SELECT id,target.service,${action}::text,${expiry} FROM saved
      CROSS JOIN (VALUES ${policy.selected}) AS target(service)
      UNION ALL
      SELECT id,other.service,'allow',access_expires_at FROM saved
      CROSS JOIN (VALUES ('exec'),('fs'),('forward'),('desktop')) AS other(service)
      WHERE ${node && !legacyNode} AND access_allowed AND (access_expires_at IS NULL OR access_expires_at > ${timestamp})
        AND other.service NOT IN (VALUES ${policy.selected}) AND (other.service <> 'desktop' OR desktop)
      ON CONFLICT (connection_id,service) DO UPDATE
        SET action=excluded.action,expires_at=excluded.expires_at
        WHERE excluded.service IN (VALUES ${policy.selected}) AND
          (NOT ${approval} OR ${grants.action}='ask' OR ${grants.expiresAt} <= ${policy.replaceThrough})
          AND (NOT ${batch && action === "allow"} OR ${grants.action}<>'deny'
            OR (NOT ${approval} AND (
              SELECT count(*) FROM ${grants} previous WHERE previous.connection_id=excluded.connection_id AND previous.action='deny'
            )=${remoteServiceSchema.options.length}))
      RETURNING connection_id,service,expires_at
    ) SELECT ${policy.result}, saved.revoked FROM saved
      WHERE ${policy.changed}
  `),
    );
    signal.throwIfAborted();
    return rows[0]
      ? {
          ...rows[0],
          services: policy.targets,
          managed,
          hostOwnerId: host.userId,
        }
      : undefined;
  },
);
