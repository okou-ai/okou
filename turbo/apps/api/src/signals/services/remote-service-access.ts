import { registeredEndpointSql } from "./computer-use-endpoint";
import { sharedConnection } from "./remote-audience";
import { verifyClerkComputerUseMembership } from "../external/clerk";
import { command } from "ccstate";
import { and, eq, exists, isNull, or, sql, type SQL } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import type {
  ComputerService,
  RemoteService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import type { RemoteServicePolicy } from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import {
  remoteComputerServices as access,
  remoteServiceGrants as grants,
} from "@okouai/db/schema/remote-service-grant";
import { db$ } from "../external/db";
import {
  remoteDeviceAllowed,
  remoteDeviceStatementTime,
  type RemoteDeviceOwner,
} from "./remote-device-access";

function hasServiceGrants() {
  return exists(
    new QueryBuilder()
      .select({ id: grants.connectionId })
      .from(grants)
      .where(eq(grants.connectionId, hosts.id)),
  );
}

function hasActiveServiceGrant() {
  return exists(
    new QueryBuilder()
      .select({ id: grants.connectionId })
      .from(grants)
      .where(
        and(
          eq(grants.connectionId, hosts.id),
          eq(grants.action, "allow"),
          sql`(${grants.expiresAt} IS NULL OR ${grants.expiresAt} > ${remoteDeviceStatementTime()})`,
        ),
      ),
  );
}

export function computerAccessAllowed() {
  return sql`(${hasActiveServiceGrant()} OR (${remoteDeviceAllowed(hosts)} AND NOT ${hasServiceGrants()}))`;
}

export function availableServices(desktop: boolean, resources: boolean) {
  const services: RemoteService[] = ["exec", "fs", "forward"];
  if (desktop) {
    services.push("desktop");
  }
  if (resources) {
    services.push("resources");
  }
  return services;
}

type Grant = typeof grants.$inferSelect;
export function servicePolicies(
  desktop: boolean,
  saved: readonly Grant[],
  legacy: { accessAllowed: boolean; accessExpiresAt: Date | null },
  now: Date,
  { resources }: { resources?: boolean } = {},
): RemoteServicePolicy[] {
  return availableServices(desktop, resources ?? false).map((service) => {
    const grant = saved.find((item) => {
      return item.service === service;
    });
    const inherited =
      service !== "resources" && saved.length === 0 && legacy.accessAllowed;
    const expiresAt = grant
      ? grant.expiresAt
      : inherited
        ? legacy.accessExpiresAt
        : null;
    if (expiresAt && expiresAt <= now) {
      return { service, action: "ask", expiresAt: null };
    }
    return {
      service,
      action: grant?.action ?? (inherited ? "allow" : "ask"),
      expiresAt: expiresAt?.toISOString() ?? null,
    };
  });
}

type DeadlineRequest = RemoteDeviceOwner & {
  connectionId: string;
  credentialActive: SQL | undefined;
  services: readonly RemoteService[];
  service: ComputerService;
};

export const serviceDeadline$ = command(
  async (
    { get },
    params: DeadlineRequest,
    endpointId: string,
    signal: AbortSignal,
  ) => {
    const [grant] = await get(db$)
      .select({ ownerId: hosts.userId, accessExpiresAt: access.expiresAt })
      .from(hosts)
      .innerJoin(
        access,
        and(
          eq(access.connectionId, hosts.id),
          eq(access.userId, params.userId),
          eq(access.service, params.service),
          eq(access.action, "allow"),
        ),
      )
      .where(
        and(
          eq(hosts.id, params.connectionId),
          eq(hosts.orgId, params.orgId),
          isNull(hosts.revokedAt),
          eq(registeredEndpointSql, endpointId),
          eq(hosts.status, "online"),
          or(eq(hosts.userId, params.userId), sharedConnection(params)),
          params.credentialActive,
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!grant) {
      return undefined;
    }
    if (grant.ownerId !== params.userId) {
      if (
        params.services.includes("resources") ||
        params.services.includes("desktop") ||
        !(await verifyClerkComputerUseMembership(params, signal))
      ) {
        return undefined;
      }
      signal.throwIfAborted();
    }
    return { accessExpiresAt: grant.accessExpiresAt };
  },
);
