import { registeredEndpointSql } from "./computer-use-endpoint";
import { sharedConnection, recipientAccess } from "./remote-audience";
import {
  remoteMemberGrants as memberGrants,
  remoteMemberVersions as versions,
  remoteShares as shares,
} from "@okouai/db/schema/remote-sharing";
import { mayUseSharedHost$ } from "./remote-sharing";
import type { RemoteServiceChange } from "@okouai/api-contracts/contracts/remote-devices";
import {
  NODE_SCREEN_CAPABILITY,
  NODE_RESOURCES_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
  NODE_V3_PRESENCE,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import { remoteServiceGrants as grants } from "@okouai/db/schema/remote-service-grant";
import { command } from "ccstate";
import { and, eq, gt, sql, or } from "drizzle-orm";
import { object, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";
import { auditEventSql, auditDetailsSql } from "./audit-event-sql";
import {
  remoteDeviceStatementTime,
  ownedConnection,
  type RemoteDeviceOwner,
} from "./remote-device-access";
import { availableServices } from "./remote-service-access";
import {
  remoteServiceGroup,
  remoteServiceSchema,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { computerAccessHours } from "@okouai/api-contracts/validators/computer-access";
import { computerGrantAllowed } from "./computer-access-limit";

const savedChange = object({ id: uuid() });

function serviceTargets(
  service: RemoteServiceChange["service"],
  includeDesktop: boolean,
  includeResources: boolean,
) {
  const batch = service === "all" || service === "mac";
  const control = service === "control";
  const targets = batch
    ? remoteServiceSchema.options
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
  return { batch, control, targets, selected };
}

function servicePolicyChange(
  owner: RemoteDeviceOwner,
  deviceId: string,
  change: RemoteServiceChange,
  {
    desktop: includeDesktop,
    resources: includeResources,
  }: { desktop: boolean; resources: boolean },
) {
  const { action } = change;
  const duration =
    action === "allow" ? computerAccessHours[change.expiresIn] : null;
  const timestamp = remoteDeviceStatementTime();
  const expiry =
    duration === null
      ? sql`NULL::timestamp`
      : sql`${timestamp} + ${duration}::integer * interval '1 hour'`;
  const cutoff = action === "allow" ? expiry : timestamp;
  const { batch, control, targets, selected } = serviceTargets(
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
    connectionKind: sql`saved.host_kind`,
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
  const revoked =
    action === "allow" && duration === null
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
  return {
    action,
    timestamp,
    expiry,
    withinLimit: computerGrantAllowed(owner.orgId, action, duration),
    revoked,
    batch,
    selected,
    targets,
    result: sql`saved.id, ${audit} AS audit_event_id`,
    changed:
      batch || control
        ? sql`EXISTS (SELECT 1 FROM changed)`
        : sql`(SELECT count(*) FROM changed WHERE changed.service IN (VALUES ${selected}))=${targets.length}`,
  };
}

function supportsTarget(
  service: RemoteServiceChange["service"],
  capabilities: readonly string[],
  desktop: boolean,
  mac: boolean,
  own: boolean,
) {
  switch (service) {
    case "all":
    case "mac": {
      return mac && own;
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
    change: RemoteServiceChange,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const [host] = await get(db$)
      .select({
        userId: hosts.userId,
        hostKind: hosts.hostKind,
        capabilities: hosts.supportedCapabilities,
        endpointId: registeredEndpointSql,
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
    if (!host) {
      return undefined;
    }
    const standalone = host.hostKind === "standalone";
    const mac = host.hostKind === "desktop";
    const desktop = host.capabilities.includes(NODE_SCREEN_CAPABILITY);
    const own = host.userId === owner.userId;
    const policy = servicePolicyChange(owner, deviceId, change, {
      desktop: desktop && own,
      resources: own && host.capabilities.includes(NODE_RESOURCES_CAPABILITY),
    });
    const { action, timestamp, expiry, batch } = policy;
    if (!supportsTarget(change.service, host.capabilities, desktop, mac, own)) {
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
         SELECT ${hosts.id} AS id, ${hosts.displayName} AS display_name, ${hosts.hostKind} AS host_kind
         FROM ${hosts} JOIN ${shares} ON ${recipientAccess(owner)}
         WHERE ${eq(hosts.id, deviceId)}
         AND ${registeredEndpointSql} IS NOT DISTINCT FROM ${host.endpointId}::text
         AND ${policy.withinLimit}
         FOR SHARE OF ${shares}
       ), changed AS (
          INSERT INTO ${memberGrants} (connection_id,user_id,service,action,expires_at)
          SELECT id,${owner.userId},target.service,${action},${expiry} FROM saved
          CROSS JOIN (VALUES ${policy.selected}) AS target(service)
          ON CONFLICT(connection_id,user_id,service) DO UPDATE SET action=excluded.action,expires_at=excluded.expires_at
          RETURNING connection_id,service,action,expires_at
       ), ${advanceMemberVersions(owner)} SELECT ${policy.result} FROM saved WHERE EXISTS (SELECT 1 FROM changed)
      `),
      );
      return rows[0] ? { hostOwnerId: host.userId } : undefined;
    }
    const rows = parseRawRows(
      savedChange,
      await set(writeDb$).execute(sql`
    WITH owned AS MATERIALIZED (
      SELECT id, display_name, host_kind, access_allowed, access_expires_at, ${desktop}::boolean AS desktop
      FROM ${hosts} WHERE ${ownedConnection(owner, deviceId)}
        AND ${hosts.supportedCapabilities} @> jsonb_build_array(${NODE_TUNNEL_V3_CAPABILITY}::text, ${NODE_V3_PRESENCE}::text)
        AND ${registeredEndpointSql} IS NOT DISTINCT FROM ${host.endpointId}::text
        AND ${policy.withinLimit}
      FOR UPDATE
    ), ${saveHostAccess(policy)}, changed AS (
      INSERT INTO ${grants} (connection_id,service,action,expires_at)
      SELECT id,target.service,${action}::text,${expiry} FROM saved
      CROSS JOIN (VALUES ${policy.selected}) AS target(service)
      UNION ALL
      SELECT id,other.service,'allow',access_expires_at FROM saved
      CROSS JOIN (VALUES ('exec'),('fs'),('forward'),('desktop')) AS other(service)
      WHERE ${standalone} AND access_allowed AND (access_expires_at IS NULL OR access_expires_at > ${timestamp})
        AND other.service NOT IN (VALUES ${policy.selected}) AND (other.service <> 'desktop' OR desktop)
      ON CONFLICT (connection_id,service) DO UPDATE
        SET action=excluded.action,expires_at=excluded.expires_at
        WHERE excluded.service IN (VALUES ${policy.selected})
          AND (NOT ${batch && action === "allow"} OR ${grants.action}<>'deny' OR (
              SELECT count(*) FROM ${grants} previous WHERE previous.connection_id=excluded.connection_id AND previous.action='deny'
            )=${remoteServiceSchema.options.length})
      RETURNING connection_id,service,expires_at
    ) SELECT ${policy.result} FROM saved
      WHERE ${policy.changed}
  `),
    );
    signal.throwIfAborted();
    return rows[0] ? { hostOwnerId: host.userId } : undefined;
  },
);
