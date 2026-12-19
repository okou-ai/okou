import {
  nodeAccessVersion$,
  type NodeAccessVersion,
} from "./node-access-versions";
import { ORG_PLAN_ENTITLEMENT_TIER_VALUES } from "./org-plan-entitlement-tier-values";
import { pgIntegerDecoder } from "../../lib/db-structured-result";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { sharedConnection } from "./remote-audience";
import { REMOTE_SHARE_CAPABILITY } from "@okouai/api-contracts/contracts/remote-devices";

import { remotePipes, remoteShares } from "@okouai/db/schema/remote-sharing";
import { nodeRequest } from "./pipe-grant";
import { revokeRemotePipes$ } from "./remote-pipes";
import {
  NODE_DELEGATE_CAPABILITY,
  supportsServiceSessions,
  supportsTunnelV3,
  v3HostCapabilities,
  NODE_TUNNEL_CAPABILITY,
  supportsV3ServiceSessions,
  NODE_RESOURCES_CAPABILITY,
  NODE_WEBRTC_CAPABILITY,
  NODE_RENDEZVOUS_CAPABILITY,
  NODE_TRICKLE_CAPABILITY,
  NODE_MANAGED_RTC_CAPABILITY,
  NODE_TERMINAL_CAPABILITY,
  NODE_SCREEN_CAPABILITY,
  type IrohHostTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";
import type { ComputerUseIrohTransport } from "@okouai/db/jsonb-contracts/computer-use-host";
import type {
  ComputerService,
  RemoteService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import {
  computerAccessAllowed,
  serviceDeadline$,
} from "./remote-service-access";
import { randomUUID } from "node:crypto";
import { trace } from "@opentelemetry/api";
import { HTTPException } from "hono/http-exception";
import { command } from "ccstate";
import { uuid } from "zod";
import { and, or, desc, eq, isNull, sql } from "drizzle-orm";
import type { ComputerUseHost } from "@okouai/api-contracts/contracts/computer-use";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import {
  desktopMinimumSupportedVersion,
  nodeMinimumSupportedVersion,
} from "../../lib/desktop-compatibility";
import { desktopVersionIsSupported } from "../../lib/desktop-version";
import { providerUnavailable } from "../../lib/error";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import {
  clerkRateLimit,
  clerkReadUnavailable,
  verifyClerkComputerUseMembership,
} from "../external/clerk";
import { db$, writeDb$ } from "../external/db";
import {
  computerUseHostPresence,
  type HostAvailability,
  publishComputerUseAccessRevokedSafely,
  publishMemberSignal,
} from "../external/realtime";
import { joinAll, settle, settleIncludingAbort } from "../utils";
import { remoteConnectionAuditSql } from "./audit-event-sql";
import {
  computerUseHostAuthorityCondition,
  nodeHostSessionId,
  NODE_HOST_SESSION_PREFIX,
  generateNodeHostCredential,
  isNodeHostSessionId,
  checkPresenceAuthority$,
  resolveComputerUseHost$,
  verifyComputerUseHostSession$,
  type ComputerUseHostAuthority,
  type ComputerUseSessionIdentity,
} from "./computer-use-host-auth.service";
import { remoteDeviceRunActive } from "./remote-device-access";
import {
  verifyIrohTransportRegistration,
  isTunnelV3Enabled,
} from "./iroh-transport";

const COMPUTER_USE_HOST_CLOSED_AFTER_MS = 90 * 1000;
const COMPUTER_USE_HOSTS_CHANGED_TOPIC = "computerUseHostsChanged";
const L = logger("ComputerUse");

const DEFAULT_COMPUTER_USE_AUTOMATION_PERMISSIONS = {
  chrome: {
    status: "unknown",
    updatedAt: null,
    reason: null,
  },
  safari: {
    status: "unknown",
    updatedAt: null,
    reason: null,
  },
} as const;

type ComputerUseHostRow = typeof computerUseHosts.$inferSelect;

interface StartComputerUseHostResult {
  readonly status: "started";
  readonly hostId: string;
  readonly connectionGeneration: number;
  readonly livenessMode: "heartbeat" | "presence" | "presence-only";
}

type HeartbeatComputerUseHostResult =
  | DesktopUpgradeRequired
  | {
      readonly status: "ok";
      readonly hostId: string;
      readonly hasPendingCommands: false;
    }
  | { readonly status: "invalid_connection" }
  | { readonly status: "invalid_iroh_transport" };

type StopComputerUseHostResult =
  | { readonly status: "stopped"; readonly hostId: string }
  | { readonly status: "invalid_connection" };

type DesktopUpgradeRequired = {
  readonly status: "upgrade_required";
  readonly minimumSupportedVersion: string;
};

type ClaimNextComputerUseHostCommandResult =
  | DesktopUpgradeRequired
  | { readonly status: "invalid_connection" }
  | { readonly status: "idle" };

function normalizeHostName(hostName: string): string {
  return hostName.trim().slice(0, 253);
}

function normalizeVersion(version: string): string {
  return version.trim().slice(0, 64);
}

function normalizeOsVersion(version: string): string {
  return version.trim().slice(0, 128);
}

function normalizeCapabilities(capabilities: readonly string[]): string[] {
  return [
    ...new Set(
      capabilities.map((capability) => {
        return capability.trim();
      }),
    ),
  ]
    .filter((capability) => {
      return capability.length > 0;
    })
    .slice(0, 50);
}

function sameStringArray(
  left: readonly string[],
  right: readonly string[],
): boolean {
  return (
    left.length === right.length &&
    left.every((value, index) => {
      return value === right[index];
    })
  );
}

function samePermissions(
  left: ComputerUseHostRow["permissions"],
  right: ComputerUseHostRow["permissions"],
): boolean {
  const normalizedLeft = normalizeHostPermissions(left);
  const normalizedRight = normalizeHostPermissions(right);
  return (
    normalizedLeft.accessibility === normalizedRight.accessibility &&
    normalizedLeft.screenRecording === normalizedRight.screenRecording &&
    JSON.stringify(normalizedLeft.automation) ===
      JSON.stringify(normalizedRight.automation)
  );
}

function sameIrohTransport(
  left: ComputerUseIrohTransport | null | undefined,
  right: ComputerUseIrohTransport | null | undefined,
): boolean {
  return JSON.stringify(left ?? null) === JSON.stringify(right ?? null);
}

function verifyHostIrohTransport(
  irohTransport: IrohHostTransport | null | undefined,
  installationId: string | null,
  now: Date,
):
  | {
      readonly ok: true;
      readonly value: ComputerUseIrohTransport | null | undefined;
    }
  | { readonly ok: false } {
  if (irohTransport === undefined) {
    return { ok: true, value: undefined };
  }
  if (irohTransport === null) {
    return { ok: true, value: null };
  }
  if (installationId === null) {
    return { ok: false };
  }
  const verified = verifyIrohTransportRegistration(
    irohTransport,
    installationId,
    Math.floor(now.getTime() / 1000),
  );
  return verified ? { ok: true, value: verified } : { ok: false };
}

function normalizeHostPermissions(
  permissions: ComputerUseHostRow["permissions"],
): ComputerUseHost["permissions"] {
  return {
    accessibility: permissions.accessibility,
    screenRecording: permissions.screenRecording,
    automation: {
      chrome: {
        ...DEFAULT_COMPUTER_USE_AUTOMATION_PERMISSIONS.chrome,
        ...permissions.automation?.chrome,
      },
      safari: {
        ...DEFAULT_COMPUTER_USE_AUTOMATION_PERMISSIONS.safari,
        ...permissions.automation?.safari,
      },
    },
  };
}

function hostMinimumSupportedVersion(sessionId: string | null): string | null {
  return sessionId !== null && isNodeHostSessionId(sessionId)
    ? nodeMinimumSupportedVersion()
    : desktopMinimumSupportedVersion();
}

function computerUseHostIsOnline(
  host: {
    readonly status: string;
    readonly appVersion: string;
    readonly sessionId: string | null;
    readonly revokedAt: Date | null;
    readonly lastSeenAt: Date;
  },
  now: Date,
): boolean {
  const minimum = hostMinimumSupportedVersion(host.sessionId);
  return (
    host.sessionId !== null &&
    (minimum === null || desktopVersionIsSupported(host.appVersion, minimum)) &&
    host.status === "online" &&
    host.revokedAt === null &&
    now.getTime() - host.lastSeenAt.getTime() <=
      COMPUTER_USE_HOST_CLOSED_AFTER_MS
  );
}

export const hostAvailabilityFields = Object.freeze({
  supportedCapabilities: computerUseHosts.supportedCapabilities,
  id: computerUseHosts.id,
  orgId: computerUseHosts.orgId,
  userId: computerUseHosts.userId,
  sessionId: computerUseHosts.sessionId,
  appVersion: computerUseHosts.appVersion,
  status: computerUseHosts.status,
  lastSeenAt: computerUseHosts.lastSeenAt,
  revokedAt: computerUseHosts.revokedAt,
  connectionGeneration: computerUseHosts.connectionGeneration,
  livenessMode: computerUseHosts.livenessMode,
});

type AvailabilityHost = Pick<
  ComputerUseHostRow,
  keyof typeof hostAvailabilityFields
>;

function presenceAuthority(
  host: AvailabilityHost,
  now: Date,
): ComputerUseHostAuthority | undefined {
  if (
    host.livenessMode === "heartbeat" ||
    !host.sessionId ||
    !computerUseHostIsOnline({ ...host, lastSeenAt: now }, now)
  ) {
    return undefined;
  }
  return {
    hostId: host.id,
    orgId: host.orgId,
    userId: host.userId,
    sessionId: host.sessionId,
    connectionGeneration: host.connectionGeneration,
  };
}

/** Presence replaces only liveness; current server-owned authority is still required. */
export const computerUseHostAvailability$ = command(
  async (
    { set },
    host: AvailabilityHost,
    now: Date,
    signal: AbortSignal,
    options?: { sessions?: ReadonlyMap<string, Date | null>; v3?: boolean },
  ): Promise<HostAvailability> => {
    if (
      options?.v3 &&
      (host.livenessMode !== "presence-only" ||
        !supportsTunnelV3(host.supportedCapabilities))
    ) {
      return { online: false };
    }
    // Old Desktop -> new API compatibility (#45809). Retire heartbeat-mode
    // registration/selection and its endpoint after a live presence-capable
    // Desktop release and enforced floor exclude old clients, retained hosts
    // are reconciled, and pre-presence API rollback writers are excluded.
    if (host.livenessMode === "heartbeat") {
      return { online: computerUseHostIsOnline(host, now) };
    }
    const authority = presenceAuthority(host, now);
    if (!authority) {
      return { online: false };
    }
    const authorization = await settle(
      set(checkPresenceAuthority$, authority, options?.sessions, signal),
      signal,
    );
    if (!authorization.ok) {
      if (
        clerkReadUnavailable(authorization.error) ||
        clerkRateLimit(authorization.error)
      ) {
        throw providerUnavailableException(
          "Authentication provider is temporarily unavailable",
          authorization.error,
        );
      }
      throw authorization.error;
    }
    if (!authorization.value) {
      return { online: false };
    }
    if (
      !options?.v3 &&
      host.supportedCapabilities.includes(NODE_RENDEZVOUS_CAPABILITY)
    ) {
      // An unreachable rendezvous is unknown presence, not an offline host.
      const presence = await settle(nodeRequest(authority, signal), signal);
      if (!presence.ok) {
        throw providerUnavailableException(
          "Computer presence is temporarily unavailable",
          presence.error,
        );
      }
      return { online: presence.value };
    }
    const span = trace
      .getTracer("computer-use")
      .startSpan("computer_use.host.availability", {
        attributes: {
          "computer_use.host_id": host.id,
          "computer_use.connection_generation": host.connectionGeneration,
          "computer_use.liveness_mode": host.livenessMode,
        },
      });
    const result = await settleIncludingAbort(async () => {
      const presence = await settle(
        computerUseHostPresence(host, signal),
        signal,
      );
      span.setAttribute(
        "computer_use.presence.outcome",
        presence.ok
          ? presence.value.online
            ? "present"
            : "absent"
          : "unavailable",
      );
      if (
        host.livenessMode === "presence" &&
        computerUseHostIsOnline(host, now)
      ) {
        span.setAttributes({
          "computer_use.availability.source": "legacy_http",
          "computer_use.online": true,
        });
        L.debug("Computer-use host availability evaluated", {
          hostId: host.id,
          connectionGeneration: host.connectionGeneration,
          mode: host.livenessMode,
          source: "legacy_http",
          online: true,
        });
        return presence.ok && presence.value.online
          ? presence.value
          : { online: true };
      }
      span.setAttribute("computer_use.availability.source", "ably_presence");
      if (!presence.ok) {
        throw presence.error;
      }
      span.setAttribute("computer_use.online", presence.value.online);
      L.debug("Computer-use host availability evaluated", {
        hostId: host.id,
        connectionGeneration: host.connectionGeneration,
        mode: host.livenessMode,
        source: "ably_presence",
        online: presence.value.online,
      });
      return presence.value;
    });
    if (signal.aborted) {
      span.end();
      signal.throwIfAborted();
    }
    span.end();
    if (!result.ok) {
      throw result.error;
    }
    return result.value;
  },
);

function providerUnavailableException(
  message: string,
  cause: unknown,
): HTTPException {
  const error = providerUnavailable(message);
  return new HTTPException(error.status, {
    res: Response.json(error.body, { status: error.status }),
    cause,
  });
}

async function publishComputerUseHostsChanged(owner: {
  readonly userId: string;
  readonly orgId: string;
}): Promise<void> {
  await publishMemberSignal(owner, COMPUTER_USE_HOSTS_CHANGED_TOPIC);
}

function serializeHost(
  row: ComputerUseHostRow,
  { online, ablyLatencyMs }: HostAvailability,
) {
  return {
    id: row.id,
    hostName: row.displayName,
    displayName: row.displayName,
    appVersion: row.appVersion,
    osVersion: row.osVersion,
    supportedCapabilities: row.supportedCapabilities,
    permissions: normalizeHostPermissions(row.permissions),
    ...(ablyLatencyMs === undefined ? {} : { ablyLatencyMs }),
    status: online ? ("online" as const) : ("offline" as const),
    lastSeenAt: row.lastSeenAt.toISOString(),
    createdAt: row.createdAt.toISOString(),
  };
}

export interface RunThreadContext {
  readonly threadId: string;
  readonly threadTitle: string | null;
}

export const resolveRunThreadContext$ = command(
  async (
    { get },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId: string;
    },
    signal: AbortSignal,
  ): Promise<RunThreadContext | null> => {
    if (!uuid().safeParse(params.runId).success) {
      return null;
    }
    const [row] = await get(db$)
      .select({
        threadId: chatThreads.id,
        threadTitle: chatThreads.title,
      })
      .from(activeAgentRuns)
      .innerJoin(chatThreads, eq(chatThreads.id, activeAgentRuns.chatThreadId))
      .where(
        and(
          eq(activeAgentRuns.runId, params.runId),
          eq(activeAgentRuns.orgId, params.orgId),
          eq(activeAgentRuns.userId, params.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const trimmedTitle = row.threadTitle?.trim() || null;
    return {
      threadId: row.threadId,
      threadTitle: trimmedTitle,
    };
  },
);

interface StartComputerUseHostParams extends ComputerUseSessionIdentity {
  readonly installationId: string;
  readonly livenessMode?: "presence";
  readonly presenceOnly?: boolean;
  readonly hostName: string;
  readonly appVersion: string;
  readonly osVersion: string;
  readonly supportedCapabilities: readonly string[];
  readonly permissions: ComputerUseHostRow["permissions"];
  readonly irohTransport?: IrohHostTransport | null;
}

function checkMinimumHostVersion(
  appVersion: string,
  minimum: string | null,
): DesktopUpgradeRequired | null {
  return minimum !== null && !desktopVersionIsSupported(appVersion, minimum)
    ? { status: "upgrade_required", minimumSupportedVersion: minimum }
    : null;
}

function normalizeHostRegistration(params: {
  readonly hostName: string;
  readonly appVersion: string;
  readonly osVersion: string;
  readonly supportedCapabilities: readonly string[];
}) {
  return {
    displayName: normalizeHostName(params.hostName),
    appVersion: normalizeVersion(params.appVersion),
    osVersion: normalizeOsVersion(params.osVersion),
    supportedCapabilities: normalizeCapabilities(params.supportedCapabilities),
  };
}

function resolveHostLivenessMode(
  params: {
    readonly livenessMode?: "presence";
    readonly presenceOnly?: boolean;
  },
  fallback: "heartbeat" | "presence-only",
): "heartbeat" | "presence" | "presence-only" {
  return params.livenessMode
    ? params.presenceOnly
      ? "presence-only"
      : "presence"
    : fallback;
}

const clearHostSharesAndRevokePipes$ = command(
  async (
    { set },
    hostId: string,
    pendingMessage: string,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(writeDb$)
      .delete(remoteShares)
      .where(eq(remoteShares.connectionId, hostId));
    signal.throwIfAborted();
    if (
      !(await set(
        revokeRemotePipes$,
        eq(remotePipes.connectionId, hostId),
        signal,
      ))
    ) {
      throw new Error(pendingMessage);
    }
  },
);

type ComputerLimitReached = {
  readonly status: "computer_limit_reached";
  readonly limit: number;
};

// Both registration paths consume the same per-member allowance. Reconnecting
// updates the original row even after a downgrade or before slots were assigned.
type RegisterInstallationParams = (
  | StartComputerUseHostParams
  | (EnrollNodeHostParams & { readonly credentialHash: string })
) & {
  readonly verifiedIrohTransport?: ComputerUseIrohTransport | null;
};

const registerInstallation$ = command(
  async ({ set }, params: RegisterInstallationParams, signal: AbortSignal) => {
    const db = set(writeDb$);
    const hosts = computerUseHosts;
    const node = "credentialHash" in params;
    const { displayName, appVersion, osVersion, supportedCapabilities } =
      normalizeHostRegistration(params);
    const now = nowDate();
    const livenessMode = resolveHostLivenessMode(
      params,
      node ? "presence-only" : "heartbeat",
    );
    const status = node ? "offline" : "online";
    const candidateId = randomUUID();
    const owned = and(
      eq(hosts.orgId, params.orgId),
      eq(hosts.userId, params.userId),
      isNull(hosts.revokedAt),
    );
    const fields = {
      id: hosts.id,
      connectionGeneration: hosts.connectionGeneration,
    };
    const plan = db.$with("computer_plan").as(
      db
        .select({
          maxHosts:
            sql`COALESCE(${orgPlanEntitlements.computerLimit}, ${ORG_PLAN_ENTITLEMENT_TIER_VALUES["limited-free-1"].computerLimit}::int)`
              .mapWith(pgIntegerDecoder)
              .as("max_hosts"),
        })
        .from(sql`(SELECT 1) AS workspace`)
        .leftJoin(
          orgPlanEntitlements,
          eq(orgPlanEntitlements.orgId, params.orgId),
        ),
    );
    const active = db.$with("active_hosts").as(
      db
        .select({
          slot: hosts.planSlot,
          installationId: hosts.installationId,
        })
        .from(hosts)
        .where(owned),
    );
    // Count legacy and out-of-tier slots too. Offer remaining slots in order:
    // concurrent registrations can take different slots, while the installation
    // unique index permits only one successful insert per request.
    const inserted = db.$with("added_host", fields).as(sql`
      INSERT INTO ${hosts} (
        id, org_id, user_id, installation_id, plan_slot, display_name,
        session_id, session_validated_at, gateway_credential_hash, connection_generation,
        app_version, os_version, supported_capabilities, permissions, liveness_mode,
        iroh_transport, status, last_seen_at, created_at, updated_at
      )
      SELECT ${candidateId}, ${params.orgId}, ${params.userId}, ${params.installationId},
        slot, ${displayName}, ${node ? nodeHostSessionId(candidateId) : params.sessionId},
        ${sql.param(now, hosts.sessionValidatedAt)}, ${node ? params.credentialHash : null},
        ${node ? 0 : 1}, ${appVersion}, ${osVersion},
        ${sql.param(supportedCapabilities, hosts.supportedCapabilities)},
        ${sql.param(params.permissions, hosts.permissions)}, ${livenessMode},
        ${sql.param(params.verifiedIrohTransport ?? null, hosts.irohTransport)}, ${status},
        ${sql.param(now, hosts.lastSeenAt)}, ${sql.param(now, hosts.createdAt)}, ${sql.param(now, hosts.updatedAt)}
      FROM ${plan}, generate_series(1, ${plan.maxHosts}) AS slots(slot)
      WHERE NOT EXISTS (SELECT 1 FROM ${active} WHERE ${active.installationId} = ${params.installationId})
        AND NOT EXISTS (SELECT 1 FROM ${active} WHERE ${active.slot} = slots.slot)
      ORDER BY slot
      LIMIT GREATEST(0, (SELECT ${plan.maxHosts} FROM ${plan}) - (SELECT count(*) FROM ${active}))
      ON CONFLICT DO NOTHING
      RETURNING id, connection_generation,
        ${remoteConnectionAuditSql(hosts, "desktop", node ? "connection.node_added" : "connection.created")} AS audit_event_id
    `);
    const [row] = await db
      .with(plan, active, inserted)
      .select({
        limit: plan.maxHosts,
        inserted: {
          id: inserted.id,
          connectionGeneration: inserted.connectionGeneration,
        },
      })
      .from(plan)
      .leftJoin(inserted, sql`true`);
    signal.throwIfAborted();
    if (!row) {
      throw new Error("Missing computer plan");
    }
    if (row.inserted) {
      return { status: "registered" as const, ...row.inserted, livenessMode };
    }
    // A concurrent first start of the same installation can win the insert.
    // A fresh statement sees that winner and advances its generation as usual.
    const [host] = await db
      .update(hosts)
      .set({
        displayName: sql`CASE WHEN ${hosts.nameCustomized} THEN ${hosts.displayName} ELSE ${displayName} END`,
        sessionId: node
          ? sql`${NODE_HOST_SESSION_PREFIX} || ${hosts.id}::text`
          : params.sessionId,
        sessionValidatedAt: now,
        nodeCredentialHash: node ? params.credentialHash : undefined,
        connectionGeneration: sql`${hosts.connectionGeneration} + 1`,
        appVersion,
        osVersion,
        supportedCapabilities,
        permissions: params.permissions,
        livenessMode,
        ...(params.verifiedIrohTransport !== undefined
          ? { irohTransport: params.verifiedIrohTransport }
          : {}),
        status,
        lastSeenAt: now,
        updatedAt: now,
      })
      .where(and(owned, eq(hosts.installationId, params.installationId)))
      .returning({
        ...fields,
        auditEventId: remoteConnectionAuditSql(
          hosts,
          "desktop",
          "connection.updated",
        ).as("audit_event_id"),
      });
    signal.throwIfAborted();
    return host
      ? { status: "registered" as const, ...host, livenessMode }
      : { status: "computer_limit_reached" as const, limit: row.limit };
  },
);

export const startComputerUseHost$ = command(
  async (
    { set },
    params: StartComputerUseHostParams,
    signal: AbortSignal,
  ): Promise<
    | StartComputerUseHostResult
    | ComputerLimitReached
    | DesktopUpgradeRequired
    | { readonly status: "invalid_session" }
    | { readonly status: "invalid_iroh_transport" }
  > => {
    signal.throwIfAborted();
    if (!(await set(verifyComputerUseHostSession$, params, signal))) {
      return { status: "invalid_session" };
    }
    const upgradeRequired = checkMinimumHostVersion(
      params.appVersion,
      desktopMinimumSupportedVersion(),
    );
    if (upgradeRequired) {
      return upgradeRequired;
    }
    const verifiedIroh = verifyHostIrohTransport(
      params.irohTransport,
      params.installationId,
      nowDate(),
    );
    if (!verifiedIroh.ok) {
      return { status: "invalid_iroh_transport" };
    }
    const host = await set(
      registerInstallation$,
      { ...params, verifiedIrohTransport: verifiedIroh.value },
      signal,
    );
    if (host.status === "computer_limit_reached") {
      return host;
    }
    await publishComputerUseHostsChanged(params);
    signal.throwIfAborted();
    return {
      status: "started",
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      livenessMode: host.livenessMode,
    };
  },
);

/**
 * Enrolls an okou-node host via an interactive Clerk OAuth Device Flow token
 * and issues a per-host credential hash bound strictly to that single host row.
 */
interface EnrollNodeHostParams {
  readonly userId: string;
  readonly orgId: string;
  readonly installationId: string;
  readonly livenessMode?: "presence";
  readonly presenceOnly?: boolean;
  readonly hostName: string;
  readonly appVersion: string;
  readonly osVersion: string;
  readonly supportedCapabilities: readonly string[];
  readonly permissions: ComputerUseHostRow["permissions"];
}

type EnrollNodeHostResult =
  | ComputerLimitReached
  | {
      readonly status: "enrolled";
      readonly hostId: string;
      readonly hostCredential: string;
    }
  | DesktopUpgradeRequired
  | { readonly status: "invalid_session" };

export const enrollNodeComputerUseHost$ = command(
  async (
    { set },
    params: EnrollNodeHostParams,
    signal: AbortSignal,
  ): Promise<EnrollNodeHostResult> => {
    signal.throwIfAborted();
    if (!(await verifyClerkComputerUseMembership(params, signal))) {
      return { status: "invalid_session" };
    }
    const upgradeRequired = checkMinimumHostVersion(
      params.appVersion,
      nodeMinimumSupportedVersion(),
    );
    if (upgradeRequired) {
      return upgradeRequired;
    }

    const { credential, hash } = generateNodeHostCredential();
    const host = await set(
      registerInstallation$,
      { ...params, credentialHash: hash },
      signal,
    );
    if (host.status === "computer_limit_reached") {
      return host;
    }
    await set(
      clearHostSharesAndRevokePipes$,
      host.id,
      "Previous registration revocation pending",
      signal,
    );
    await publishComputerUseHostsChanged(params);
    signal.throwIfAborted();
    return {
      status: "enrolled",
      hostId: host.id,
      hostCredential: credential,
    };
  },
);

/**
 * Starts an already-enrolled okou-node host authenticated by its per-host
 * credential. Never inserts a new row, so deleted or revoked hosts cannot resurrect.
 */
export const startNodeComputerUseHost$ = command(
  async (
    { set },
    params: {
      readonly hostId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly credentialHash: string;
      readonly livenessMode?: "presence";
      readonly presenceOnly?: boolean;
      readonly hostName: string;
      readonly appVersion: string;
      readonly osVersion: string;
      readonly supportedCapabilities: readonly string[];
      readonly permissions: ComputerUseHostRow["permissions"];
      readonly irohTransport?: IrohHostTransport | null;
    },
    signal: AbortSignal,
  ): Promise<
    | StartComputerUseHostResult
    | DesktopUpgradeRequired
    | { readonly status: "invalid_session" }
    | { readonly status: "invalid_iroh_transport" }
  > => {
    signal.throwIfAborted();
    if (!(await verifyClerkComputerUseMembership(params, signal))) {
      return { status: "invalid_session" };
    }
    const upgradeRequired = checkMinimumHostVersion(
      params.appVersion,
      nodeMinimumSupportedVersion(),
    );
    if (upgradeRequired) {
      return upgradeRequired;
    }
    const db = set(writeDb$);

    const { displayName, appVersion, osVersion, supportedCapabilities } =
      normalizeHostRegistration(params);
    const now = nowDate();
    const livenessMode = resolveHostLivenessMode(params, "heartbeat");

    let verifiedIrohValue: ComputerUseIrohTransport | null | undefined =
      params.irohTransport === null ? null : undefined;
    if (params.irohTransport) {
      const [existing] = await db
        .select({ installationId: computerUseHosts.installationId })
        .from(computerUseHosts)
        .where(
          and(
            eq(computerUseHosts.id, params.hostId),
            eq(computerUseHosts.orgId, params.orgId),
            eq(computerUseHosts.userId, params.userId),
            eq(computerUseHosts.nodeCredentialHash, params.credentialHash),
            isNull(computerUseHosts.revokedAt),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!existing) {
        return { status: "invalid_session" };
      }
      const verified = verifyHostIrohTransport(
        params.irohTransport,
        existing.installationId,
        now,
      );
      if (!verified.ok) {
        return { status: "invalid_iroh_transport" };
      }
      verifiedIrohValue = verified.value;
    }

    const [host] = await db
      .update(computerUseHosts)
      .set({
        displayName: sql`CASE WHEN ${computerUseHosts.nameCustomized} THEN ${computerUseHosts.displayName} ELSE ${displayName} END`,
        sessionId: nodeHostSessionId(params.hostId),
        sessionValidatedAt: now,
        connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
        appVersion,
        osVersion,
        supportedCapabilities,
        permissions: params.permissions,
        livenessMode,
        ...(verifiedIrohValue !== undefined
          ? { irohTransport: verifiedIrohValue }
          : {}),
        status: "online",
        lastSeenAt: now,
        updatedAt: now,
      })
      .where(
        and(
          eq(computerUseHosts.id, params.hostId),
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          eq(computerUseHosts.nodeCredentialHash, params.credentialHash),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .returning({
        id: computerUseHosts.id,
        connectionGeneration: computerUseHosts.connectionGeneration,
      });
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_session" };
    }
    if (!supportedCapabilities.includes(REMOTE_SHARE_CAPABILITY)) {
      await set(
        clearHostSharesAndRevokePipes$,
        host.id,
        "Shared registration revocation pending",
        signal,
      );
    }
    await publishComputerUseHostsChanged(params);
    signal.throwIfAborted();
    return {
      status: "started",
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      livenessMode,
    };
  },
);

/**
 * Permanently revokes a node host's per-host credential, takes it offline,
 * and signals any live connection to retire active pipes.
 */
export const revokeNodeComputerUseHost$ = command(
  async (
    { set },
    params: {
      readonly hostId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly credentialHash?: string;
      readonly sessionId?: string;
    },
    signal: AbortSignal,
  ): Promise<StopComputerUseHostResult> => {
    const db = set(writeDb$);
    const now = nowDate();
    const [revoked] = await db
      .update(computerUseHosts)
      .set({
        status: "offline",
        revokedAt: now,
        nodeCredentialHash: null,
        irohTransport: null,
        connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
        updatedAt: now,
      })
      .where(
        and(
          eq(computerUseHosts.id, params.hostId),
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
        auditEventId: remoteConnectionAuditSql(
          computerUseHosts,
          "desktop",
          "connection.node_removed",
          sql`${computerUseHosts.sessionId} LIKE ${NODE_HOST_SESSION_PREFIX + "%"}`,
        ).as("audit_event_id"),
        id: computerUseHosts.id,
        userId: computerUseHosts.userId,
        orgId: computerUseHosts.orgId,
        supportedCapabilities: computerUseHosts.supportedCapabilities,
        connectionGeneration: computerUseHosts.connectionGeneration,
      });
    signal.throwIfAborted();
    if (!revoked) {
      return { status: "invalid_connection" };
    }
    await set(
      clearHostSharesAndRevokePipes$,
      revoked.id,
      "Waiting for Pipe Worker revocation",
      signal,
    );
    publishComputerUseAccessRevokedSafely({
      userId: revoked.userId,
      orgId: revoked.orgId,
      hostId: revoked.id,
      supportedCapabilities: revoked.supportedCapabilities,
      connectionGeneration: Math.max(0, revoked.connectionGeneration - 1),
    });
    await publishComputerUseHostsChanged(revoked);
    signal.throwIfAborted();
    return { status: "stopped", hostId: revoked.id };
  },
);

function hostTransport(
  host: ComputerUseHostRow,
  useV3: boolean,
  delegatedOwner = false,
) {
  const managed = Boolean(
    host.sessionId &&
    isNodeHostSessionId(host.sessionId) &&
    host.supportedCapabilities.includes(REMOTE_SHARE_CAPABILITY),
  );
  const irohTransport = host.irohTransport ?? null;
  return {
    ownerId: host.userId,
    serviceSessions: useV3
      ? supportsV3ServiceSessions(host.supportedCapabilities)
      : supportsServiceSessions(host.supportedCapabilities),
    managed,
    rendezvous: host.supportedCapabilities.includes(NODE_RENDEZVOUS_CAPABILITY),
    trickle: host.supportedCapabilities.includes(NODE_TRICKLE_CAPABILITY),
    webRtc:
      (!managed ||
        delegatedOwner ||
        host.supportedCapabilities.includes(NODE_MANAGED_RTC_CAPABILITY)) &&
      host.supportedCapabilities.includes(NODE_WEBRTC_CAPABILITY),
    v3Presence: supportsTunnelV3(host.supportedCapabilities),
    irohTransport,
  };
}

const availableCommandHosts$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId?: string;
      readonly v3Presence?: boolean;
      readonly ownerSession?: boolean;
      readonly targetHostId: string;
    },
    now: Date,
    signal: AbortSignal,
  ) => {
    const hosts = await get(db$)
      .select()
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.orgId, params.orgId),
          or(
            and(
              eq(computerUseHosts.userId, params.userId),
              params.ownerSession ? undefined : computerAccessAllowed(),
            ),
            sharedConnection(params),
          ),
          isNull(computerUseHosts.revokedAt),
          eq(computerUseHosts.id, params.targetHostId),
          params.runId
            ? remoteDeviceRunActive(params, params.runId)
            : undefined,
        ),
      )
      .orderBy(desc(computerUseHosts.lastSeenAt));
    signal.throwIfAborted();
    const availability = await joinAll(
      hosts.map((host) => {
        return set(computerUseHostAvailability$, host, now, signal, {
          v3: params.v3Presence === true,
        });
      }),
    );
    signal.throwIfAborted();
    return {
      hasHosts: hosts.length > 0,
      onlineHosts: hosts.filter((_, index) => {
        return availability[index]?.online;
      }),
    };
  },
);

interface NodeAccessParams {
  readonly v3Presence?: boolean;
  readonly service?: ComputerService;
  readonly terminal?: boolean;
  readonly orgId: string;
  readonly userId: string;
  readonly targetHostId: string;
  readonly services: readonly RemoteService[];
  readonly requiredCapability: string;
}

const resolveOnlineTargetHost$ = command(
  async (
    { set },
    params: NodeAccessParams & {
      readonly runId?: string | null;
      readonly ownerSession?: boolean;
      readonly requireScreenForDesktop?: boolean;
    },
    signal: AbortSignal,
  ) => {
    const { hasHosts, onlineHosts } = await set(
      availableCommandHosts$,
      {
        orgId: params.orgId,
        userId: params.userId,
        targetHostId: params.targetHostId,
        v3Presence: params.v3Presence === true,
        ...(params.runId !== undefined && params.runId !== null
          ? { runId: params.runId }
          : {}),
        ...(params.ownerSession !== undefined
          ? { ownerSession: params.ownerSession }
          : {}),
      },
      nowDate(),
      signal,
    );
    signal.throwIfAborted();
    if (!hasHosts) {
      return { status: "not_found" as const };
    }
    const host = onlineHosts.find((candidate) => {
      return candidate.id === params.targetHostId;
    });
    if (!host) {
      return { status: "host_offline" as const };
    }
    if (
      (params.requireScreenForDesktop &&
        params.services.includes("desktop") &&
        !host.supportedCapabilities.includes(NODE_SCREEN_CAPABILITY)) ||
      !host.supportedCapabilities.includes(params.requiredCapability) ||
      (params.terminal &&
        !host.supportedCapabilities.includes(NODE_TERMINAL_CAPABILITY)) ||
      (params.services.includes("resources") &&
        !host.supportedCapabilities.includes(NODE_RESOURCES_CAPABILITY))
    ) {
      return { status: "host_unsupported" as const };
    }
    return { status: "online" as const, host };
  },
);

/**
 * Verifies that the target host currently has active Remote Device access and
 * advertises the capability the grant needs before minting it, returning the
 * remaining TTL in seconds so a pipe never outlives its approval.
 */
export const resolveGrantedNodeAccess$ = command(
  async (
    { set },
    params: NodeAccessParams & { readonly runId: string | null },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "allowed";
        readonly hostId: string;
        readonly connectionGeneration: number;
        readonly ownerId: string;
        readonly managed: boolean;
        readonly accessVersion?: NodeAccessVersion;
        readonly webRtc: boolean;
        readonly rendezvous: boolean;
        readonly serviceSessions: boolean;
        readonly trickle: boolean;
        readonly v3Presence: boolean;
        readonly irohTransport: ComputerUseIrohTransport | null;
        readonly maxTtlSeconds?: number;
        readonly accessDeadline?: number;
      }
    | { readonly status: "not_authorized" }
    | { readonly status: "host_offline" }
    | { readonly status: "host_unsupported" }
  > => {
    const resolved = await set(resolveOnlineTargetHost$, params, signal);
    if (resolved.status !== "online") {
      return resolved.status === "not_found"
        ? { status: "not_authorized" }
        : resolved;
    }
    const { host } = resolved;
    const accessVersion = params.v3Presence
      ? await set(nodeAccessVersion$, host, params, signal)
      : undefined;
    if (accessVersion === null) {
      return { status: "not_authorized" };
    }
    const allowedBase = {
      accessVersion,
      status: "allowed" as const,
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      ...hostTransport(
        host,
        params.v3Presence === true,
        params.requiredCapability === NODE_DELEGATE_CAPABILITY &&
          host.userId === params.userId,
      ),
    };
    const device = await set(
      serviceDeadline$,
      {
        ...params,
        runId: params.runId ?? undefined,
      },
      host.connectionGeneration,
      signal,
    );
    signal.throwIfAborted();
    if (!device) {
      return { status: "not_authorized" };
    }
    if (device.accessExpiresAt !== null) {
      const remainingSeconds = Math.floor(
        (device.accessExpiresAt.getTime() - nowDate().getTime()) / 1000,
      );
      if (remainingSeconds <= 0) {
        return { status: "not_authorized" };
      }
      return {
        ...allowedBase,
        accessDeadline: Math.floor(device.accessExpiresAt.getTime() / 1000),
        maxTtlSeconds: remainingSeconds,
      };
    }
    return allowedBase;
  },
);

export const resolveBrowserNodeAccess$ = command(
  async (
    { set },
    params: NodeAccessParams,
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "allowed";
        readonly hostId: string;
        readonly connectionGeneration: number;
        readonly ownerId: string;
        readonly managed: boolean;
        readonly accessVersion?: NodeAccessVersion;
        readonly ownerSession: boolean;
        readonly webRtc: boolean;
        readonly rendezvous: boolean;
        readonly serviceSessions: boolean;
        readonly trickle: boolean;
        readonly v3Presence: boolean;
        readonly irohTransport: ComputerUseIrohTransport | null;
      }
    | { readonly status: "not_found" }
    | { readonly status: "host_offline" }
    | { readonly status: "host_unsupported" }
  > => {
    const resolved = await set(
      resolveOnlineTargetHost$,
      { ...params, ownerSession: true, requireScreenForDesktop: true },
      signal,
    );
    if (resolved.status !== "online") {
      return resolved;
    }
    const { host } = resolved;
    if (
      host.userId !== params.userId &&
      !(await verifyClerkComputerUseMembership(params, signal))
    ) {
      return { status: "not_found" };
    }
    signal.throwIfAborted();
    const accessVersion = params.v3Presence
      ? await set(nodeAccessVersion$, host, params, signal)
      : undefined;
    if (accessVersion === null) {
      return { status: "not_found" };
    }
    const transport = hostTransport(host, params.v3Presence === true);
    // Older managed nodes reject the user-session mask. This only affects
    // wire encoding, never whether an interactive request needs an agent grant.
    const ownerSession =
      !transport.managed ||
      host.supportedCapabilities.includes(NODE_RESOURCES_CAPABILITY) ||
      params.terminal === true ||
      params.services.includes("desktop");
    return {
      status: "allowed",
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      ...transport,
      accessVersion,
      ownerSession,
    };
  },
);

/**
 * How stale `last_seen_at` may get before a heartbeat rewrites an otherwise
 * unchanged host row. Well inside the online window, so a host that keeps
 * sending heartbeats stays online even when a refresh or two is lost.
 */
const COMPUTER_USE_HOST_LIVENESS_REFRESH_MS = 30 * 1000;

function computerUseHostLivenessIsFresh(
  host: {
    readonly appVersion: string;
    readonly sessionId: string | null;
    readonly status: string;
    readonly revokedAt: Date | null;
    readonly lastSeenAt: Date;
  },
  now: Date,
): boolean {
  return (
    computerUseHostIsOnline(host, now) &&
    now.getTime() - host.lastSeenAt.getTime() <
      COMPUTER_USE_HOST_LIVENESS_REFRESH_MS
  );
}

function hostUpdateCapabilities(
  registered: readonly string[],
  advertised: string[],
) {
  return supportsTunnelV3(registered) &&
    !registered.includes(NODE_TUNNEL_CAPABILITY)
    ? v3HostCapabilities(advertised)
    : advertised;
}

/**
 * The heartbeat refreshes a host row that already exists without a transaction:
 * one plain read, and a write only when the host went offline, its reported
 * state changed, or its liveness stamp is getting stale.
 */
export const heartbeatComputerUseHost$ = command(
  async (
    { set },
    params: ComputerUseHostAuthority & {
      readonly kind: "heartbeat" | "state";
      readonly hostName: string;
      readonly appVersion: string;
      readonly osVersion: string;
      readonly supportedCapabilities: readonly string[];
      readonly permissions: ComputerUseHostRow["permissions"];
      readonly irohTransport?: IrohHostTransport | null;
    },
    signal: AbortSignal,
  ): Promise<HeartbeatComputerUseHostResult> => {
    const db = set(writeDb$);
    const {
      displayName,
      appVersion,
      osVersion,
      supportedCapabilities: advertised,
    } = normalizeHostRegistration(params);

    const host = await set(resolveComputerUseHost$, params, signal);
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_connection" };
    }

    if (params.kind === "state") {
      const upgradeRequired = checkMinimumHostVersion(
        appVersion,
        hostMinimumSupportedVersion(host.sessionId),
      );
      if (upgradeRequired) {
        return upgradeRequired;
      }
    }

    const supportedCapabilities = hostUpdateCapabilities(
      host.supportedCapabilities,
      advertised,
    );
    const now = nowDate();
    const verifiedIroh = verifyHostIrohTransport(
      params.irohTransport,
      host.installationId,
      now,
    );
    if (!verifiedIroh.ok) {
      return { status: "invalid_iroh_transport" };
    }
    const irohChanged =
      verifiedIroh.value !== undefined &&
      !sameIrohTransport(host.irohTransport, verifiedIroh.value);
    const stateChanged =
      (!host.nameCustomized && host.displayName !== displayName) ||
      host.appVersion !== appVersion ||
      host.osVersion !== osVersion ||
      !sameStringArray(host.supportedCapabilities, supportedCapabilities) ||
      !samePermissions(host.permissions, params.permissions) ||
      irohChanged;
    if (!stateChanged && computerUseHostLivenessIsFresh(host, now)) {
      return { status: "ok", hostId: host.id, hasPendingCommands: false };
    }

    const updated = await db
      .update(computerUseHosts)
      .set({
        displayName: host.nameCustomized ? host.displayName : displayName,
        appVersion,
        osVersion,
        supportedCapabilities,
        permissions: params.permissions,
        ...(verifiedIroh.value !== undefined
          ? { irohTransport: verifiedIroh.value }
          : {}),
        status: "online",
        lastSeenAt: now,
        updatedAt: now,
      })
      .where(
        and(
          computerUseHostAuthorityCondition(params),
          sql`${computerUseHosts}.xmin = ${host.rowVersion}::xid`,
        ),
      );
    signal.throwIfAborted();
    if (
      (updated.rowCount ?? 0) > 0 &&
      (stateChanged || !computerUseHostIsOnline(host, now))
    ) {
      await publishComputerUseHostsChanged(host);
      signal.throwIfAborted();
    }
    return { status: "ok", hostId: host.id, hasPendingCommands: false };
  },
);

/** End exactly the authenticated generation; stale connections cannot stop its replacement. */
export const stopComputerUseHost$ = command(
  async (
    { set },
    params: ComputerUseHostAuthority,
    signal: AbortSignal,
  ): Promise<StopComputerUseHostResult> => {
    const db = set(writeDb$);
    const host = await set(resolveComputerUseHost$, params, signal);
    if (!host) {
      return { status: "invalid_connection" };
    }
    const now = nowDate();
    const [stopped] = await db
      .update(computerUseHosts)
      .set({
        status: "offline",
        localToken: null,
        connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
        updatedAt: now,
      })
      .where(computerUseHostAuthorityCondition(params))
      .returning({
        auditEventId: remoteConnectionAuditSql(
          computerUseHosts,
          "desktop",
          "session.ended",
        ).as("audit_event_id"),
        id: computerUseHosts.id,
        userId: computerUseHosts.userId,
      });
    signal.throwIfAborted();
    if (!stopped) {
      return { status: "invalid_connection" };
    }
    await publishComputerUseHostsChanged(host);
    signal.throwIfAborted();
    return { status: "stopped", hostId: stopped.id };
  },
);

function ownedHostsCondition(params: {
  readonly orgId: string;
  readonly userId: string;
  readonly deviceRunId?: string;
}) {
  return and(
    eq(computerUseHosts.orgId, params.orgId),
    eq(computerUseHosts.userId, params.userId),
    isNull(computerUseHosts.revokedAt),
    params.deviceRunId
      ? and(
          remoteDeviceRunActive(params, params.deviceRunId),
          computerAccessAllowed(),
        )
      : undefined,
  );
}

/**
 * Registration state only, kept so installed clients that still read the
 * list's `status` decode it without a presence provider. Rollout fallback:
 * - Old web App -> API: pages from before the per-host detail route read
 *   list `status` for presence. Gate: `web-client-compatibility.json`
 *   excludes those builds.
 * - iOS -> API: `ChatComputerHost` decodes `status` from
 *   `/api/remotes/overview` as required. Gate: iOS stops decoding it and
 *   `ios-client-compatibility.json` excludes builds that still do.
 * Remove this and `status` from the list contract once both gates pass.
 */
function registeredAvailability(
  host: ComputerUseHostRow,
  now: Date,
): HostAvailability {
  return {
    online:
      host.livenessMode === "heartbeat"
        ? computerUseHostIsOnline(host, now)
        : presenceAuthority(host, now) !== undefined,
  };
}

/** Inventory without presence, so one unreachable host cannot fail the list. */
export const listComputerUseHosts$ = command(
  async (
    { get },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly deviceRunId?: string;
    },
    signal: AbortSignal,
  ): Promise<{ readonly hosts: readonly ComputerUseHost[] }> => {
    const now = nowDate();
    const hosts = await get(db$)
      .select()
      .from(computerUseHosts)
      .where(ownedHostsCondition(params))
      .orderBy(desc(computerUseHosts.lastSeenAt));
    signal.throwIfAborted();
    return {
      hosts: hosts.map((host) => {
        return serializeHost(host, registeredAvailability(host, now));
      }),
    };
  },
);

/** One owned host with live presence; `null` when it is not visible. */
export const readComputerUseHost$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly hostId: string;
      readonly deviceRunId?: string;
    },
    signal: AbortSignal,
  ): Promise<ComputerUseHost | null> => {
    const now = nowDate();
    const [host] = await get(db$)
      .select()
      .from(computerUseHosts)
      .where(
        and(
          ownedHostsCondition(params),
          eq(computerUseHosts.id, params.hostId),
        ),
      );
    signal.throwIfAborted();
    if (!host) {
      return null;
    }
    // Reuse this snapshot's validated session instead of re-reading the host.
    const sessions = new Map<string, Date | null>(
      presenceAuthority(host, now) ? [[host.id, host.sessionValidatedAt]] : [],
    );
    const availability = await set(
      computerUseHostAvailability$,
      host,
      now,
      signal,
      {
        sessions,
        v3: isTunnelV3Enabled(
          await set(
            loadUserFeatureSwitchContext$,
            params.orgId,
            params.userId,
            signal,
          ),
        ),
      },
    );
    signal.throwIfAborted();
    return serializeHost(host, availability);
  },
);

/**
 * Release 2 compatibility shim for Desktop 1.6.0 and okou-node 1.5.0, which
 * still call `POST /commands/next` once on Ably connect. Validates host
 * authority and minimum version floor without reading `computer_use_commands`,
 * then returns `{ status: "idle" }`. Remove in Release 3 once floors rise past
 * Desktop 1.6.0 and okou-node 1.5.0.
 */
export const claimNextComputerUseHostCommand$ = command(
  async (
    { set },
    params: ComputerUseHostAuthority,
    signal: AbortSignal,
  ): Promise<ClaimNextComputerUseHostCommandResult> => {
    const host = await set(resolveComputerUseHost$, params, signal);
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_connection" };
    }
    const minimum = hostMinimumSupportedVersion(host.sessionId);
    if (
      minimum !== null &&
      !desktopVersionIsSupported(host.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }
    return { status: "idle" };
  },
);
