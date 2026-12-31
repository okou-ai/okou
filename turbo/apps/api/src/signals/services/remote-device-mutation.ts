import { randomUUID } from "node:crypto";
import { command } from "ccstate";
import { and, eq, isNull, sql, type SQL } from "drizzle-orm";
import type { PgUpdateSetSource } from "drizzle-orm/pg-core";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { remoteDeviceEvents } from "@okouai/db/schema/remote-device-event";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { remoteConnectionAuditSql } from "./audit-event-sql";
import { registeredEndpointSql } from "./computer-use-endpoint";
import {
  NODE_HOST_SESSION_PREFIX,
  nodeHostSessionId,
} from "./computer-use-host-auth.service";
import {
  ownedConnection,
  connectionFields,
  type RemoteDeviceOwner,
} from "./remote-device-access";

type Host = typeof computerUseHosts.$inferSelect;
type Registration = Pick<
  Host,
  | "orgId"
  | "userId"
  | "hostKind"
  | "displayName"
  | "appVersion"
  | "osVersion"
  | "permissions"
  | "supportedCapabilities"
> & {
  readonly installationId: string;
  readonly hasLocalAgentSession?: boolean;
  readonly verifiedIrohTransport?: Host["irohTransport"];
} & ({ readonly credentialHash: string } | { readonly sessionId: string });

// Publication belongs to the affected row, including the winning id on upsert.
function remoteDeviceMutation(removed = false) {
  return sql`public.remote_device_mutation(${computerUseHosts}, ${removed})`.mapWith(
    nullableDriverValueDecoder(remoteDeviceEvents.seqId),
  );
}

export const registerInstallation$ = command(
  async ({ set }, params: Registration, signal: AbortSignal) => {
    const db = set(writeDb$);
    const hosts = computerUseHosts;
    const node = "credentialHash" in params;
    const { displayName, appVersion, osVersion, supportedCapabilities } =
      params;
    const now = nowDate();
    const status = node ? "offline" : "online";
    const candidateId = randomUUID();
    const registration = {
      hasLocalAgentSession: params.hasLocalAgentSession ?? false,
      appVersion,
      osVersion,
      supportedCapabilities,
      permissions: params.permissions,
      irohTransport: params.verifiedIrohTransport ?? null,
      sessionValidatedAt: now,
      nodeCredentialHash: node ? params.credentialHash : undefined,
      status,
      lastSeenAt: now,
      updatedAt: now,
    };

    // Reconnect the same installation atomically. A different host kind cannot
    // take over its identity, and only the first enrollment records node_added.
    const [host] = await db
      .insert(hosts)
      .values({
        ...registration,
        id: candidateId,
        orgId: params.orgId,
        userId: params.userId,
        installationId: params.installationId,
        hostKind: params.hostKind,
        displayName,
        sessionId: node ? nodeHostSessionId(candidateId) : params.sessionId,
        createdAt: now,
      })
      .onConflictDoUpdate({
        target: [hosts.orgId, hosts.userId, hosts.installationId],
        targetWhere: sql`${hosts.installationId} IS NOT NULL AND ${hosts.revokedAt} IS NULL`,
        setWhere: eq(hosts.hostKind, params.hostKind),
        set: {
          ...registration,
          displayName: sql`CASE WHEN ${hosts.nameCustomized} THEN ${hosts.displayName} ELSE ${displayName} END`,
          sessionId: node
            ? sql`${NODE_HOST_SESSION_PREFIX} || ${hosts.id}::text`
            : params.sessionId,
        },
      })
      .returning({
        id: hosts.id,
        streamSeq: remoteDeviceMutation(),
        ...(node && {
          auditEventId: remoteConnectionAuditSql(
            "connection.node_added",
            eq(hosts.id, candidateId),
          ),
        }),
      });
    signal.throwIfAborted();
    return host
      ? { status: "registered" as const, ...host }
      : { status: "invalid_host_profile" as const };
  },
);

type DeviceChange = Pick<
  PgUpdateSetSource<typeof computerUseHosts>,
  | "displayName"
  | "nameCustomized"
  | "sessionId"
  | "sessionValidatedAt"
  | "hasLocalAgentSession"
  | "appVersion"
  | "osVersion"
  | "supportedCapabilities"
  | "permissions"
  | "irohTransport"
  | "status"
  | "lastSeenAt"
  | "updatedAt"
>;

export const updateRemoteDevice$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner & { readonly connectionId: string },
    guard: SQL | undefined,
    change: DeviceChange,
    signal: AbortSignal,
  ) => {
    const [row] = await set(writeDb$)
      .update(computerUseHosts)
      .set(change)
      .where(and(ownedConnection(owner, owner.connectionId), guard))
      .returning({
        ...connectionFields(),
        streamSeq: remoteDeviceMutation(),
      });
    signal.throwIfAborted();
    return row;
  },
);

export type RevokeDevice = RemoteDeviceOwner & {
  readonly connectionId: string;
  readonly credentialHash?: string;
  readonly sessionId?: string;
};

export const revokeRemoteDevice$ = command(
  async ({ set }, params: RevokeDevice, signal: AbortSignal) => {
    const db = set(writeDb$);
    const now = nowDate();
    const [revoked] = await db
      .update(computerUseHosts)
      .set({
        status: "offline",
        revokedAt: now,
        nodeCredentialHash: null,
        irohTransport: null,
        updatedAt: now,
      })
      .where(
        and(
          eq(computerUseHosts.id, params.connectionId),
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
          params.credentialHash
            ? eq(computerUseHosts.nodeCredentialHash, params.credentialHash)
            : params.sessionId
              ? eq(computerUseHosts.sessionId, params.sessionId)
              : undefined,
        ),
      )
      .returning({
        streamSeq: remoteDeviceMutation(),
        auditEventId: remoteConnectionAuditSql(
          "connection.node_removed",
          eq(computerUseHosts.hostKind, "standalone"),
        ).as("audit_event_id"),
        id: computerUseHosts.id,
        userId: computerUseHosts.userId,
        orgId: computerUseHosts.orgId,
        hostKind: computerUseHosts.hostKind,
        // UPDATE clears the transport. The statement snapshot still identifies
        // the channel to notify, including on PostgreSQL 17.
        endpointId: sql`(SELECT previous.iroh_transport->>'endpointId'
            FROM ${computerUseHosts} previous
            WHERE previous.id = ${computerUseHosts}.id)`.mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
      });
    signal.throwIfAborted();
    return revoked;
  },
);

export const deleteRemoteDevice$ = command(
  async (
    { set },
    owner: RemoteDeviceOwner,
    deviceId: string,
    guard: SQL | undefined,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const [deleted] = await db
      .delete(computerUseHosts)
      .where(and(ownedConnection(owner, deviceId), guard))
      .returning({
        streamSeq: remoteDeviceMutation(true),
        id: computerUseHosts.id,
        hostKind: computerUseHosts.hostKind,
        endpointId: registeredEndpointSql,
        auditEventId: remoteConnectionAuditSql(
          "connection.node_removed",
          eq(computerUseHosts.hostKind, "standalone"),
        ).as("audit_event_id"),
      });
    signal.throwIfAborted();
    return deleted;
  },
);
