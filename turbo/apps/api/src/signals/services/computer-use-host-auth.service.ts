import { createHash, randomBytes } from "node:crypto";
import { command } from "ccstate";
import { and, eq, isNull, getTableColumns, sql } from "drizzle-orm";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";

import { nowDate } from "../../lib/time";
import { pgTextDecoder } from "../../lib/db-structured-result";

import { db$, writeDb$ } from "../external/db";
import { publishUserSignal } from "../external/realtime";
import {
  verifyClerkComputerUseMembership,
  verifyClerkComputerUseSession,
} from "../external/clerk";

const GATEWAY_CREDENTIAL_PREFIX = "okou_gw_";
const GATEWAY_HOST_SESSION_PREFIX = "gateway:";

export function isGatewayHostCredential(token: string): boolean {
  return (
    token.startsWith(GATEWAY_CREDENTIAL_PREFIX) &&
    token.length > GATEWAY_CREDENTIAL_PREFIX.length
  );
}

export function hashGatewayHostCredential(credential: string): string {
  return createHash("sha256").update(credential).digest("hex");
}

export function generateGatewayHostCredential(): {
  readonly credential: string;
  readonly hash: string;
} {
  const credential = `${GATEWAY_CREDENTIAL_PREFIX}${randomBytes(32).toString("base64url")}`;
  return { credential, hash: hashGatewayHostCredential(credential) };
}

export function gatewayHostSessionId(hostId: string): string {
  return `${GATEWAY_HOST_SESSION_PREFIX}${hostId}`;
}

export function isGatewayHostSessionId(sessionId: string): boolean {
  return (
    sessionId.startsWith(GATEWAY_HOST_SESSION_PREFIX) &&
    sessionId.length > GATEWAY_HOST_SESSION_PREFIX.length
  );
}

export interface ComputerUseSessionIdentity {
  readonly userId: string;
  readonly orgId: string;
  readonly sessionId: string;
}

export type ComputerUseHostAuthority = ComputerUseSessionIdentity & {
  readonly hostId: string;
  readonly connectionGeneration: number;
};

export interface GatewayHostIdentity extends ComputerUseSessionIdentity {
  readonly boundHostId: string;
  readonly credentialHash: string;
}

export const resolveGatewayHostByCredential$ = command(
  async (
    { get },
    credential: string,
    signal: AbortSignal,
  ): Promise<GatewayHostIdentity | null> => {
    if (!isGatewayHostCredential(credential)) {
      return null;
    }
    const credentialHash = hashGatewayHostCredential(credential);
    const [host] = await get(db$)
      .select({
        id: computerUseHosts.id,
        orgId: computerUseHosts.orgId,
        userId: computerUseHosts.userId,
      })
      .from(computerUseHosts)
      .where(
        and(
          eq(computerUseHosts.gatewayCredentialHash, credentialHash),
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
      sessionId: gatewayHostSessionId(host.id),
      boundHostId: host.id,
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
    if (isGatewayHostSessionId(identity.sessionId)) {
      return await verifyClerkComputerUseMembership(identity, signal);
    }
    return await verifyClerkComputerUseSession(identity, signal);
  },
);

export function computerUseHostAuthorityCondition(
  authority: ComputerUseHostAuthority,
) {
  return and(
    isNull(computerUseHosts.revokedAt),
    eq(computerUseHosts.id, authority.hostId),
    eq(computerUseHosts.userId, authority.userId),
    eq(computerUseHosts.orgId, authority.orgId),
    eq(computerUseHosts.sessionId, authority.sessionId),
    eq(computerUseHosts.connectionGeneration, authority.connectionGeneration),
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
    if (
      host.sessionValidatedAt &&
      now.getTime() - host.sessionValidatedAt.getTime() < 30_000
    ) {
      return host;
    }
    if (!(await set(verifyComputerUseHostSession$, authority, signal))) {
      const [stopped] = await set(writeDb$)
        .update(computerUseHosts)
        .set({ status: "offline", updatedAt: now })
        .where(condition)
        .returning({ userId: computerUseHosts.userId });
      signal.throwIfAborted();
      if (stopped) {
        await publishUserSignal([stopped.userId], "computerUseHostsChanged");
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
