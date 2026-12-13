import { sharedConnection } from "./remote-audience";
import { REMOTE_SHARE_CAPABILITY } from "@okouai/api-contracts/contracts/remote-devices";

import { remotePipes, remoteShares } from "@okouai/db/schema/remote-sharing";
import { revokeRemotePipes$ } from "./remote-pipes";
import {
  NODE_DELEGATE_CAPABILITY,
  NODE_RESOURCES_CAPABILITY,
  NODE_WEBRTC_CAPABILITY,
  NODE_MANAGED_RTC_CAPABILITY,
  NODE_TERMINAL_CAPABILITY,
} from "@okouai/api-contracts/contracts/node-tunnel";
import type { RemoteService } from "@okouai/api-contracts/validators/remote-device-approval";
import {
  computerAccessAllowed,
  serviceDeadline$,
  hasServiceGrants,
} from "./remote-service-access";
import { randomUUID } from "node:crypto";
import { trace } from "@opentelemetry/api";
import { HTTPException } from "hono/http-exception";
import { command } from "ccstate";
import { uuid } from "zod";
import { and, or, desc, eq, isNotNull, isNull, sql } from "drizzle-orm";
import type { ComputerUseHost } from "@okouai/api-contracts/contracts/computer-use";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import {
  desktopMinimumSupportedVersion,
  nodeMinimumSupportedVersion,
} from "../../lib/desktop-compatibility";
import { desktopVersionIsSupported } from "../../lib/desktop-version";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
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
  publishUserSignal,
} from "../external/realtime";
import { joinAll, settle, settleIncludingAbort } from "../utils";
import { remoteConnectionAuditSql } from "./audit-event-sql";
import {
  computerUseHostAuthorityCondition,
  nodeHostSessionId,
  NODE_HOST_SESSION_PREFIX,
  generateNodeHostCredential,
  isNodeHostSessionId,
  resolveComputerUseHost$,
  verifyComputerUseHostSession$,
  type ComputerUseHostAuthority,
  type ComputerUseSessionIdentity,
} from "./computer-use-host-auth.service";
import { remoteDeviceRunActive } from "./remote-device-access";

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
  | {
      readonly status: "ok";
      readonly hostId: string;
      readonly hasPendingCommands: false;
    }
  | { readonly status: "invalid_connection" };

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

// Standalone hosts advertised tunnel v2 before adding paired VNC in 1.9.0.
export function supportsScreenSharing(
  sessionId: string,
  appVersion: string,
): boolean {
  return (
    !isNodeHostSessionId(sessionId) ||
    desktopVersionIsSupported(appVersion, "1.9.0")
  );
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

/** Presence replaces only liveness; current server-owned authority is still required. */
export const computerUseHostAvailability$ = command(
  async (
    { set },
    host: Pick<ComputerUseHostRow, keyof typeof hostAvailabilityFields>,
    now: Date,
    signal: AbortSignal,
  ): Promise<HostAvailability> => {
    // Old Desktop -> new API compatibility (#45809). Retire heartbeat-mode
    // registration/selection and its endpoint after a live presence-capable
    // Desktop release and enforced floor exclude old clients, retained hosts
    // are reconciled, and pre-presence API rollback writers are excluded.
    if (host.livenessMode === "heartbeat") {
      return { online: computerUseHostIsOnline(host, now) };
    }
    if (
      !computerUseHostIsOnline({ ...host, lastSeenAt: now }, now) ||
      !host.sessionId
    ) {
      return { online: false };
    }
    const authorization = await settle(
      set(
        resolveComputerUseHost$,
        {
          hostId: host.id,
          orgId: host.orgId,
          userId: host.userId,
          sessionId: host.sessionId,
          connectionGeneration: host.connectionGeneration,
        },
        signal,
      ),
      signal,
    );
    if (!authorization.ok) {
      if (
        clerkReadUnavailable(authorization.error) ||
        clerkRateLimit(authorization.error)
      ) {
        const error = providerUnavailable(
          "Authentication provider is temporarily unavailable",
        );
        throw new HTTPException(error.status, {
          res: Response.json(error.body, { status: error.status }),
          cause: authorization.error,
        });
      }
      throw authorization.error;
    }
    const authorized = authorization.value;

    if (authorized === null) {
      return { online: false };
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

async function publishComputerUseHostsChanged(userId: string): Promise<void> {
  await publishUserSignal([userId], COMPUTER_USE_HOSTS_CHANGED_TOPIC);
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

function desktopRegistrationAudit() {
  return remoteConnectionAuditSql(
    computerUseHosts,
    "desktop",
    sql`CASE WHEN xmax = 0 THEN 'connection.created' ELSE 'connection.updated' END`,
  ).as("audit_event_id");
}

/**
 * Registers or reactivates the Desktop installation's host with one upsert:
 * one active host per (org, user, installation), keeping its id and
 * `created_at` and advancing its connection generation.
 */
interface StartComputerUseHostParams extends ComputerUseSessionIdentity {
  readonly installationId: string;
  readonly livenessMode?: "presence";
  readonly presenceOnly?: boolean;
  readonly hostName: string;
  readonly appVersion: string;
  readonly osVersion: string;
  readonly supportedCapabilities: readonly string[];
  readonly permissions: ComputerUseHostRow["permissions"];
  readonly localPort?: number | null;
}

export const startComputerUseHost$ = command(
  async (
    { set },
    params: StartComputerUseHostParams,
    signal: AbortSignal,
  ): Promise<
    | StartComputerUseHostResult
    | DesktopUpgradeRequired
    | { readonly status: "invalid_session" }
  > => {
    signal.throwIfAborted();
    const db = set(writeDb$);
    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );
    const now = nowDate();
    const livenessMode = params.livenessMode
      ? params.presenceOnly
        ? "presence-only"
        : "presence"
      : "heartbeat";
    if (!(await set(verifyComputerUseHostSession$, params, signal))) {
      return { status: "invalid_session" };
    }
    const minimum = desktopMinimumSupportedVersion();
    if (
      minimum !== null &&
      !desktopVersionIsSupported(params.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }
    const paired = db.$with("registered_desktop_host").as(
      db
        .insert(computerUseHosts)
        .values({
          orgId: params.orgId,
          userId: params.userId,
          installationId: params.installationId,
          displayName,
          sessionId: params.sessionId,
          sessionValidatedAt: now,
          connectionGeneration: 1,
          appVersion,
          osVersion,
          supportedCapabilities,
          permissions: params.permissions,
          livenessMode,
          status: "online",
          lastSeenAt: now,
          localPort: params.localPort ?? null,
          createdAt: now,
          updatedAt: now,
        })
        .onConflictDoUpdate({
          target: [
            computerUseHosts.orgId,
            computerUseHosts.userId,
            computerUseHosts.installationId,
          ],
          targetWhere: and(
            isNotNull(computerUseHosts.installationId),
            isNull(computerUseHosts.revokedAt),
          ),
          set: {
            displayName: sql`CASE WHEN ${computerUseHosts.nameCustomized} THEN ${computerUseHosts.displayName} ELSE ${displayName} END`,
            sessionId: params.sessionId,
            sessionValidatedAt: now,
            connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
            appVersion,
            osVersion,
            supportedCapabilities,
            permissions: params.permissions,
            livenessMode,
            status: "online",
            lastSeenAt: now,
            localPort: params.localPort ?? null,
            updatedAt: now,
          },
        })
        .returning({
          auditEventId: desktopRegistrationAudit(),
          id: computerUseHosts.id,
          orgId: computerUseHosts.orgId,
          userId: computerUseHosts.userId,
          connectionGeneration: computerUseHosts.connectionGeneration,
        }),
    );

    const [host] = await db
      .with(paired)
      .select({
        id: paired.id,
        connectionGeneration: paired.connectionGeneration,
      })
      .from(paired);
    signal.throwIfAborted();
    if (!host) {
      throw new Error("Failed to start computer-use host");
    }
    await publishComputerUseHostsChanged(params.userId);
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
    const minimum = nodeMinimumSupportedVersion();
    if (
      minimum !== null &&
      !desktopVersionIsSupported(params.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }

    const db = set(writeDb$);
    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );
    const now = nowDate();
    const livenessMode = params.livenessMode
      ? params.presenceOnly
        ? "presence-only"
        : "presence"
      : "presence-only";
    const { credential, hash } = generateNodeHostCredential();
    const candidateHostId = randomUUID();

    const paired = db.$with("enrolled_node_host").as(
      db
        .insert(computerUseHosts)
        .values({
          id: candidateHostId,
          orgId: params.orgId,
          userId: params.userId,
          installationId: params.installationId,
          displayName,
          sessionId: nodeHostSessionId(candidateHostId),
          sessionValidatedAt: now,
          nodeCredentialHash: hash,
          connectionGeneration: 0,
          appVersion,
          osVersion,
          supportedCapabilities,
          permissions: params.permissions,
          livenessMode,
          status: "offline",
          lastSeenAt: now,
          createdAt: now,
          updatedAt: now,
        })
        .onConflictDoUpdate({
          target: [
            computerUseHosts.orgId,
            computerUseHosts.userId,
            computerUseHosts.installationId,
          ],
          targetWhere: and(
            isNotNull(computerUseHosts.installationId),
            isNull(computerUseHosts.revokedAt),
          ),
          set: {
            displayName: sql`CASE WHEN ${computerUseHosts.nameCustomized} THEN ${computerUseHosts.displayName} ELSE ${displayName} END`,
            sessionId: sql`${NODE_HOST_SESSION_PREFIX} || ${computerUseHosts.id}::text`,
            sessionValidatedAt: now,
            nodeCredentialHash: hash,
            connectionGeneration: sql`${computerUseHosts.connectionGeneration} + 1`,
            appVersion,
            osVersion,
            supportedCapabilities,
            permissions: params.permissions,
            livenessMode,
            status: "offline",
            lastSeenAt: now,
            updatedAt: now,
          },
        })
        .returning({
          auditEventId: desktopRegistrationAudit(),
          id: computerUseHosts.id,
          orgId: computerUseHosts.orgId,
          userId: computerUseHosts.userId,
        }),
    );

    const [host] = await db.with(paired).select({ id: paired.id }).from(paired);
    signal.throwIfAborted();
    if (!host) {
      throw new Error("Failed to enroll node host");
    }
    await db.delete(remoteShares).where(eq(remoteShares.connectionId, host.id));
    signal.throwIfAborted();
    if (
      !(await set(
        revokeRemotePipes$,
        eq(remotePipes.connectionId, host.id),
        signal,
      ))
    ) {
      throw new Error("Previous registration revocation pending");
    }
    await publishComputerUseHostsChanged(params.userId);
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
      readonly localPort?: number | null;
    },
    signal: AbortSignal,
  ): Promise<
    | StartComputerUseHostResult
    | DesktopUpgradeRequired
    | { readonly status: "invalid_session" }
  > => {
    signal.throwIfAborted();
    if (!(await verifyClerkComputerUseMembership(params, signal))) {
      return { status: "invalid_session" };
    }
    const minimum = nodeMinimumSupportedVersion();
    if (
      minimum !== null &&
      !desktopVersionIsSupported(params.appVersion, minimum)
    ) {
      return { status: "upgrade_required", minimumSupportedVersion: minimum };
    }
    const db = set(writeDb$);

    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );
    const now = nowDate();
    const livenessMode = params.livenessMode
      ? params.presenceOnly
        ? "presence-only"
        : "presence"
      : "heartbeat";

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
      await db
        .delete(remoteShares)
        .where(eq(remoteShares.connectionId, host.id));
      signal.throwIfAborted();
      if (
        !(await set(
          revokeRemotePipes$,
          eq(remotePipes.connectionId, host.id),
          signal,
        ))
      ) {
        throw new Error("Shared registration revocation pending");
      }
    }
    await publishComputerUseHostsChanged(params.userId);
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
          "connection.deleted",
        ).as("audit_event_id"),
        id: computerUseHosts.id,
        userId: computerUseHosts.userId,
        orgId: computerUseHosts.orgId,
        connectionGeneration: computerUseHosts.connectionGeneration,
      });
    signal.throwIfAborted();
    if (!revoked) {
      return { status: "invalid_connection" };
    }
    await db
      .delete(remoteShares)
      .where(eq(remoteShares.connectionId, revoked.id));
    signal.throwIfAborted();
    if (
      !(await set(
        revokeRemotePipes$,
        eq(remotePipes.connectionId, revoked.id),
        signal,
      ))
    ) {
      throw new Error("Waiting for Pipe Worker revocation");
    }
    publishComputerUseAccessRevokedSafely({
      userId: revoked.userId,
      orgId: revoked.orgId,
      hostId: revoked.id,
      connectionGeneration: Math.max(0, revoked.connectionGeneration - 1),
    });
    await publishComputerUseHostsChanged(revoked.userId);
    signal.throwIfAborted();
    return { status: "stopped", hostId: revoked.id };
  },
);

function hostTransport(host: ComputerUseHostRow, delegatedOwner = false) {
  const managed = Boolean(
    host.sessionId &&
    isNodeHostSessionId(host.sessionId) &&
    host.supportedCapabilities.includes(REMOTE_SHARE_CAPABILITY),
  );
  return {
    ownerId: host.userId,
    managed,
    webRtc:
      (!managed ||
        delegatedOwner ||
        host.supportedCapabilities.includes(NODE_MANAGED_RTC_CAPABILITY)) &&
      host.supportedCapabilities.includes(NODE_WEBRTC_CAPABILITY),
    localPort: managed ? null : host.localPort,
  };
}

const availableCommandHosts$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly runId?: string;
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
        return set(computerUseHostAvailability$, host, now, signal);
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
  readonly terminal?: boolean;
  readonly orgId: string;
  readonly userId: string;
  readonly targetHostId: string;
  readonly services: readonly RemoteService[];
  readonly servicePermissions: boolean;
  readonly requiredCapability: string;
}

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
        readonly webRtc: boolean;
        readonly localPort: number | null;
        readonly maxTtlSeconds?: number;
        readonly accessDeadline?: number;
      }
    | { readonly status: "not_authorized" }
    | { readonly status: "host_offline" }
    | { readonly status: "host_unsupported" }
  > => {
    const now = nowDate();
    const { hasHosts, onlineHosts } = await set(
      availableCommandHosts$,
      {
        orgId: params.orgId,
        userId: params.userId,
        ...(params.runId !== null ? { runId: params.runId } : {}),
        targetHostId: params.targetHostId,
      },
      now,
      signal,
    );
    signal.throwIfAborted();
    if (!hasHosts) {
      return { status: "not_authorized" };
    }
    const host = onlineHosts.find((candidate) => {
      return candidate.id === params.targetHostId;
    });
    if (!host) {
      return { status: "host_offline" };
    }
    if (
      !host.supportedCapabilities.includes(params.requiredCapability) ||
      (params.terminal &&
        !host.supportedCapabilities.includes(NODE_TERMINAL_CAPABILITY)) ||
      (params.services.includes("resources") &&
        !host.supportedCapabilities.includes(NODE_RESOURCES_CAPABILITY))
    ) {
      return { status: "host_unsupported" };
    }
    const allowedBase = {
      status: "allowed" as const,
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      ...hostTransport(
        host,
        params.requiredCapability === NODE_DELEGATE_CAPABILITY &&
          host.userId === params.userId,
      ),
    };
    const device = await set(
      serviceDeadline$,
      { ...params, runId: params.runId ?? undefined },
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

/**
 * Access for a browser on the same machine as the user's own host. The same
 * machine is trusted, so it needs no Remote Device approval; the ticket it
 * backs is honored only on the node's loopback link, which only a browser on
 * that machine can reach.
 */
export const resolveLoopbackNodeAccess$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly targetHostId: string;
      readonly requiredCapability: string;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "allowed";
        readonly hostId: string;
        readonly localPort: number;
      }
    | { readonly status: "unavailable" }
  > => {
    const [host] = await get(db$)
      .select()
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.id, params.targetHostId),
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
          isNotNull(computerUseHosts.localPort),
          sql`NOT ${hasServiceGrants()}`,
          sql`NOT (${computerUseHosts.supportedCapabilities} @> jsonb_build_array(${REMOTE_SHARE_CAPABILITY}::text))`,
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!host?.localPort) {
      return { status: "unavailable" };
    }
    const { online } = await set(
      computerUseHostAvailability$,
      host,
      nowDate(),
      signal,
    );
    signal.throwIfAborted();
    if (!online) {
      return { status: "unavailable" };
    }
    if (!host.supportedCapabilities.includes(params.requiredCapability)) {
      return { status: "unavailable" };
    }
    return { status: "allowed", hostId: host.id, localPort: host.localPort };
  },
);

function supportsBrowserService(
  host: ComputerUseHostRow,
  params: {
    remoteDesktop?: boolean;
    terminal?: boolean;
    requiredCapability: string;
    services: readonly RemoteService[];
  },
) {
  if (
    params.remoteDesktop &&
    (!host.sessionId || !supportsScreenSharing(host.sessionId, host.appVersion))
  ) {
    return false;
  }
  if (
    !host.supportedCapabilities.includes(params.requiredCapability) ||
    (params.terminal &&
      !host.supportedCapabilities.includes(NODE_TERMINAL_CAPABILITY)) ||
    (params.services.includes("resources") &&
      !host.supportedCapabilities.includes(NODE_RESOURCES_CAPABILITY))
  ) {
    return false;
  }
  return true;
}

export const resolveBrowserNodeAccess$ = command(
  async (
    { get, set },
    params: NodeAccessParams & {
      readonly remoteDesktop?: boolean;
      readonly ownerSession: boolean;
    },
    signal: AbortSignal,
  ): Promise<
    | {
        readonly status: "allowed";
        readonly hostId: string;
        readonly connectionGeneration: number;
        readonly ownerId: string;
        readonly managed: boolean;
        readonly ownerSession: boolean;
        readonly webRtc: boolean;
        readonly localPort: number | null;
        readonly maxTtlSeconds?: number;
        readonly accessDeadline?: number;
      }
    | { readonly status: "not_found" }
    | { readonly status: "device_access_required" }
    | { readonly status: "host_offline" }
    | { readonly status: "host_unsupported" }
  > => {
    const now = nowDate();
    const [existing] = await get(db$)
      .select({
        id: computerUseHosts.id,
        deviceAllowed:
          sql`(${computerAccessAllowed()} OR ${sharedConnection(params)})`.mapWith(
            pgBooleanDecoder,
          ),
      })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.id, params.targetHostId),
          eq(computerUseHosts.orgId, params.orgId),
          or(
            eq(computerUseHosts.userId, params.userId),
            sharedConnection(params),
          ),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!existing) {
      return { status: "not_found" };
    }
    if (!params.ownerSession && !existing.deviceAllowed) {
      return { status: "device_access_required" };
    }

    const { onlineHosts } = await set(
      availableCommandHosts$,
      {
        orgId: params.orgId,
        userId: params.userId,
        targetHostId: params.targetHostId,
        ownerSession: params.ownerSession,
      },
      now,
      signal,
    );
    signal.throwIfAborted();
    const host = onlineHosts.find((candidate) => {
      return candidate.id === params.targetHostId;
    });
    if (!host) {
      return { status: "host_offline" };
    }
    if (!supportsBrowserService(host, params)) {
      return { status: "host_unsupported" };
    }
    // Terminal is a dedicated member action. Never extend this exception to
    // general browser services, even when they use the same permission.
    if (
      params.terminal &&
      host.userId !== params.userId &&
      !(await verifyClerkComputerUseMembership(params, signal))
    ) {
      return { status: "not_found" };
    }
    const ownerSession =
      params.ownerSession &&
      (params.terminal === true ||
        (host.userId === params.userId &&
          (!hostTransport(host).managed ||
            host.supportedCapabilities.includes(NODE_RESOURCES_CAPABILITY))));
    const device = ownerSession
      ? { accessExpiresAt: null }
      : await set(serviceDeadline$, params, host.connectionGeneration, signal);
    signal.throwIfAborted();
    if (!device) {
      return { status: "device_access_required" };
    }
    if (device.accessExpiresAt !== null) {
      const remainingSeconds = Math.floor(
        (device.accessExpiresAt.getTime() - nowDate().getTime()) / 1000,
      );
      if (remainingSeconds <= 0) {
        return { status: "device_access_required" };
      }
      return {
        status: "allowed",
        hostId: host.id,
        connectionGeneration: host.connectionGeneration,
        ...hostTransport(host),
        ownerSession,
        accessDeadline: Math.floor(device.accessExpiresAt.getTime() / 1000),
        maxTtlSeconds: remainingSeconds,
      };
    }
    return {
      status: "allowed",
      hostId: host.id,
      connectionGeneration: host.connectionGeneration,
      ...hostTransport(host),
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

/**
 * The heartbeat refreshes a host row that already exists without a transaction:
 * one plain read, and a write only when the host went offline, its reported
 * state changed, or its liveness stamp is getting stale.
 */
export const heartbeatComputerUseHost$ = command(
  async (
    { set },
    params: ComputerUseHostAuthority & {
      readonly hostName: string;
      readonly appVersion: string;
      readonly osVersion: string;
      readonly supportedCapabilities: readonly string[];
      readonly permissions: ComputerUseHostRow["permissions"];
      readonly localPort?: number | null;
    },
    signal: AbortSignal,
  ): Promise<HeartbeatComputerUseHostResult> => {
    const db = set(writeDb$);

    const displayName = normalizeHostName(params.hostName);
    const appVersion = normalizeVersion(params.appVersion);
    const osVersion = normalizeOsVersion(params.osVersion);
    const supportedCapabilities = normalizeCapabilities(
      params.supportedCapabilities,
    );

    const host = await set(resolveComputerUseHost$, params, signal);
    signal.throwIfAborted();
    if (!host) {
      return { status: "invalid_connection" };
    }

    const now = nowDate();
    const nextLocalPort =
      params.localPort !== undefined ? params.localPort : host.localPort;
    const stateChanged =
      (!host.nameCustomized && host.displayName !== displayName) ||
      host.appVersion !== appVersion ||
      host.osVersion !== osVersion ||
      !sameStringArray(host.supportedCapabilities, supportedCapabilities) ||
      !samePermissions(host.permissions, params.permissions) ||
      host.localPort !== nextLocalPort;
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
        localPort: nextLocalPort,
        status: "online",
        lastSeenAt: now,
        updatedAt: now,
      })
      .where(
        and(
          computerUseHostAuthorityCondition(params),
          sql`${computerUseHosts}.xmin = ${host.rowVersion}::xid`,
        ),
      )
      .returning({ id: computerUseHosts.id });
    signal.throwIfAborted();
    if (
      updated.length > 0 &&
      (stateChanged || !computerUseHostIsOnline(host, now))
    ) {
      await publishComputerUseHostsChanged(host.userId);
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
    if (!(await set(resolveComputerUseHost$, params, signal))) {
      return { status: "invalid_connection" };
    }
    const now = nowDate();
    const [stopped] = await db
      .update(computerUseHosts)
      .set({
        status: "offline",
        localPort: null,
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
    await publishComputerUseHostsChanged(stopped.userId);
    signal.throwIfAborted();
    return { status: "stopped", hostId: stopped.id };
  },
);

export const listComputerUseHosts$ = command(
  async (
    { get, set },
    params: {
      readonly orgId: string;
      readonly userId: string;
      readonly deviceRunId?: string;
    },
    signal: AbortSignal,
  ): Promise<{ readonly hosts: readonly ComputerUseHost[] }> => {
    const db = get(db$);
    const now = nowDate();
    const hosts = await db
      .select()
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.orgId, params.orgId),
          eq(computerUseHosts.userId, params.userId),
          isNull(computerUseHosts.revokedAt),
          params.deviceRunId
            ? and(
                remoteDeviceRunActive(params, params.deviceRunId),
                computerAccessAllowed(),
              )
            : undefined,
        ),
      )
      .orderBy(desc(computerUseHosts.lastSeenAt));
    signal.throwIfAborted();
    return {
      hosts: await joinAll(
        hosts.map(async (host) => {
          return serializeHost(
            host,
            await set(computerUseHostAvailability$, host, now, signal),
          );
        }),
      ),
    };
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
