import { createHash, randomBytes } from "node:crypto";
import { command } from "ccstate";
import { and, eq, isNull, getTableColumns, sql } from "drizzle-orm";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";

import { nowDate } from "../../lib/time";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";

import { db$, writeDb$ } from "../external/db";
import { publishMemberSignal$ } from "../external/realtime";
import {
  verifyClerkComputerUseMembership,
  verifyClerkComputerUseSession,
} from "../external/clerk";

// Persisted prefixes must also be recognized by older API versions.
const NODE_CREDENTIAL_PREFIX = "okou_gw_";
export const NODE_HOST_SESSION_PREFIX = "gateway:";

export function isNodeHostCredential(token: string): boolean {
  return (
    token.startsWith(NODE_CREDENTIAL_PREFIX) &&
    token.length > NODE_CREDENTIAL_PREFIX.length
  );
}

export function hashNodeHostCredential(credential: string): string {
  return createHash("sha256").update(credential).digest("hex");
}

export function generateNodeHostCredential(): {
  readonly credential: string;
  readonly hash: string;
} {
  const credential = `${NODE_CREDENTIAL_PREFIX}${randomBytes(32).toString("base64url")}`;
  return { credential, hash: hashNodeHostCredential(credential) };
}

export function nodeHostSessionId(connectionId: string): string {
  return `${NODE_HOST_SESSION_PREFIX}${connectionId}`;
}

function isNodeHostSessionId(sessionId: string): boolean {
  return (
    sessionId.startsWith(NODE_HOST_SESSION_PREFIX) &&
    sessionId.length > NODE_HOST_SESSION_PREFIX.length
  );
}

export interface ComputerUseSessionIdentity {
  readonly userId: string;
  readonly orgId: string;
  readonly sessionId: string;
}

export type ComputerUseHostAuthority = ComputerUseSessionIdentity & {
  readonly connectionId: string;
  readonly endpointId?: string;
  readonly connectionGeneration?: number;
};

export interface NodeHostIdentity extends ComputerUseSessionIdentity {
  readonly boundConnectionId: string;
  readonly credentialHash: string;
}

export const resolveNodeHostByCredential$ = command(
  async (
    { get },
    credential: string,
    signal: AbortSignal,
  ): Promise<NodeHostIdentity | null> => {
    if (!isNodeHostCredential(credential)) {
      return null;
    }
    const credentialHash = hashNodeHostCredential(credential);
    const [host] = await get(db$)
      .select({
        id: computerUseHosts.id,
        orgId: computerUseHosts.orgId,
        userId: computerUseHosts.userId,
      })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.nodeCredentialHash, credentialHash),
          isNull(computerUseHosts.revokedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!host) {
      return null;
    }
    return {
      userId: host.userId,
      orgId: host.orgId,
      sessionId: nodeHostSessionId(host.id),
      boundConnectionId: host.id,
      credentialHash,
    };
  },
);

export const verifyComputerUseHostSession$ = command(
  async (
    _accessor,
    identity: ComputerUseSessionIdentity,
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (isNodeHostSessionId(identity.sessionId)) {
      return await verifyClerkComputerUseMembership(identity, signal);
    }
    return await verifyClerkComputerUseSession(identity, signal);
  },
);

// Only registrations negotiated by an endpoint-aware host own an endpoint
// channel. Deployed hosts can still replace their transport during state sync.
export function registeredEndpoint(
  transport:
    | { readonly endpointId: string; readonly endpointRegistration?: boolean }
    | null
    | undefined,
) {
  return transport?.endpointRegistration ? transport.endpointId : undefined;
}

export const registeredEndpointSql =
  sql`CASE WHEN ${computerUseHosts.irohTransport}->>'endpointRegistration' = 'true'
    THEN ${computerUseHosts.irohTransport}->>'endpointId' END`.mapWith(
    nullableDriverValueDecoder(pgTextDecoder),
  );

// Keep generation-only requests until the Desktop, Node and Android floors
// require endpoint registration. Never downgrade a conflicting or missing ID.
function matchesRegistration(authority: ComputerUseHostAuthority) {
  const { endpointId, connectionGeneration } = authority;
  if (endpointId !== undefined && connectionGeneration === undefined) {
    return eq(registeredEndpointSql, endpointId);
  }
  if (endpointId === undefined && connectionGeneration !== undefined) {
    return and(
      isNull(registeredEndpointSql),
      eq(computerUseHosts.connectionGeneration, connectionGeneration),
    );
  }
  return sql`false`;
}

export function computerUseHostAuthorityCondition(
  authority: ComputerUseHostAuthority,
) {
  return and(
    isNull(computerUseHosts.revokedAt),
    eq(computerUseHosts.id, authority.connectionId),
    eq(computerUseHosts.userId, authority.userId),
    eq(computerUseHosts.orgId, authority.orgId),
    eq(computerUseHosts.sessionId, authority.sessionId),
    matchesRegistration(authority),
    eq(computerUseHosts.status, "online"),
  );
}

export const resolveComputerUseHost$ = command(
  async (
    { get, set },
    authority: ComputerUseHostAuthority,
    signal: AbortSignal,
  ) => {
    const condition = computerUseHostAuthorityCondition(authority);
    const [host] = await get(db$)
      .select({
        ...getTableColumns(computerUseHosts),
        rowVersion: sql`${computerUseHosts}.xmin::text`.mapWith(pgTextDecoder),
      })
      .from(computerUseHosts)
      .where(condition)
      .limit(1);
    signal.throwIfAborted();
    if (!host) {
      return null;
    }
    const now = nowDate();
    if (sessionValidationFresh(host.sessionValidatedAt, now)) {
      return host;
    }
    return set(refreshComputerUseHostSession$, authority, now, signal);
  },
);

function sessionValidationFresh(validatedAt: Date | null, now: Date) {
  return validatedAt !== null && now.getTime() - validatedAt.getTime() < 30_000;
}

const refreshComputerUseHostSession$ = command(
  async (
    { set },
    authority: ComputerUseHostAuthority,
    now: Date,
    signal: AbortSignal,
  ) => {
    const condition = computerUseHostAuthorityCondition(authority);
    if (!(await set(verifyComputerUseHostSession$, authority, signal))) {
      const [stopped] = await set(writeDb$)
        .update(computerUseHosts)
        .set({ status: "offline", updatedAt: now })
        .where(condition)
        .returning({
          userId: computerUseHosts.userId,
          orgId: computerUseHosts.orgId,
        });
      signal.throwIfAborted();
      if (stopped) {
        await set(publishMemberSignal$, stopped, "computerUseHostsChanged");
      }
      return null;
    }
    // Stamp the beginning of validation, so a slow provider read never extends
    // the freshness window. A stopped/replaced connection cannot be revived.
    const [validated] = await set(writeDb$)
      .update(computerUseHosts)
      .set({ sessionValidatedAt: now })
      .where(condition)
      .returning({
        ...getTableColumns(computerUseHosts),
        rowVersion: sql`${computerUseHosts}.xmin::text`.mapWith(pgTextDecoder),
      });
    signal.throwIfAborted();
    return validated ?? null;
  },
);

export const checkPresenceAuthority$ = command(
  async (
    { set },
    authority: ComputerUseHostAuthority,
    sessions: ReadonlyMap<string, Date | null> | undefined,
    signal: AbortSignal,
  ) => {
    if (!sessions) {
      return (await set(resolveComputerUseHost$, authority, signal)) !== null;
    }
    const validatedAt = sessions.get(authority.connectionId);
    if (validatedAt === undefined) {
      return false;
    }
    const now = nowDate();
    return (
      sessionValidationFresh(validatedAt, now) ||
      (await set(refreshComputerUseHostSession$, authority, now, signal)) !==
        null
    );
  },
);
