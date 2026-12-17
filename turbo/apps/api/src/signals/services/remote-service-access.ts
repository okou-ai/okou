import { sharedConnection } from "./remote-audience";
import { remoteMemberGrants } from "@okouai/db/schema/remote-sharing";
import { verifyClerkComputerUseMembership } from "../external/clerk";
import { command } from "ccstate";
import { and, eq, exists, isNull, or, sql } from "drizzle-orm";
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
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  remoteDeviceAllowed,
  remoteDeviceRunActive,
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
  targetHostId: string;
  runId?: string;
  services: readonly RemoteService[];
  service?: ComputerService;
};
const groupDeadline$ = command(
  async (
    { get },
    params: DeadlineRequest,
    service: ComputerService,
    generation: number,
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
          eq(access.service, service),
          eq(access.action, "allow"),
        ),
      )
      .where(
        and(
          eq(hosts.id, params.targetHostId),
          eq(hosts.orgId, params.orgId),
          isNull(hosts.revokedAt),
          eq(hosts.connectionGeneration, generation),
          or(eq(hosts.userId, params.userId), sharedConnection(params)),
          params.runId
            ? remoteDeviceRunActive(params, params.runId)
            : undefined,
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

// Bind every requested service to the same owner, live registration and Run
// at ticket issuance. A relay alone carries no service capability.
export const serviceDeadline$ = command(
  async (
    { get, set },
    params: DeadlineRequest,
    generation: number,
    signal: AbortSignal,
  ) => {
    if (params.service) {
      return await set(
        groupDeadline$,
        params,
        params.service,
        generation,
        signal,
      );
    }
    const rows = await get(db$)
      .select({
        accessAllowed: hosts.accessAllowed,
        accessExpiresAt: hosts.accessExpiresAt,
        grant: grants,
      })
      .from(hosts)
      .leftJoin(grants, eq(grants.connectionId, hosts.id))
      .where(
        and(
          eq(hosts.id, params.targetHostId),
          eq(hosts.orgId, params.orgId),
          eq(hosts.userId, params.userId),
          isNull(hosts.revokedAt),
          eq(hosts.connectionGeneration, generation),
          params.runId
            ? remoteDeviceRunActive(params, params.runId)
            : undefined,
        ),
      );
    signal.throwIfAborted();
    const [host] = rows;
    if (!host) {
      if (!params.services.length || params.services.includes("desktop")) {
        return undefined;
      }
      const member = await get(db$)
        .select({ grant: remoteMemberGrants })
        .from(hosts)
        .innerJoin(
          remoteMemberGrants,
          and(
            eq(remoteMemberGrants.connectionId, hosts.id),
            eq(remoteMemberGrants.userId, params.userId),
          ),
        )
        .where(
          and(
            sharedConnection(params),
            eq(hosts.id, params.targetHostId),
            eq(hosts.connectionGeneration, generation),
            params.runId
              ? remoteDeviceRunActive(params, params.runId)
              : undefined,
          ),
        );
      signal.throwIfAborted();
      if (
        !member.length ||
        !(await verifyClerkComputerUseMembership(params, signal))
      ) {
        return undefined;
      }
      return deadline(
        servicePolicies(
          false,
          member.map((item) => {
            return item.grant;
          }),
          { accessAllowed: false, accessExpiresAt: null },
          nowDate(),
        ),
        params.services,
      );
    }
    const policies = servicePolicies(
      true,
      rows.flatMap(({ grant }) => {
        return grant ? [grant] : [];
      }),
      host,
      nowDate(),
      {
        resources: true,
      },
    );
    return deadline(policies, params.services);
  },
);
function deadline(
  policies: RemoteServicePolicy[],
  services: readonly RemoteService[],
) {
  const allowed = policies.filter(({ service, action }) => {
    return (
      action === "allow" &&
      (services.length ? services.includes(service) : service !== "desktop")
    );
  });
  if (
    !allowed.length ||
    (services.length && allowed.length !== new Set(services).size)
  ) {
    return undefined;
  }
  // Unscoped relay creation may use any eligible service. The signed ticket
  // independently limits streams to its exact scopes and earliest deadline.
  const times = allowed.map(({ expiresAt }) => {
    return expiresAt ? Date.parse(expiresAt) : Infinity;
  });
  const expiry = services.length ? Math.min(...times) : Math.max(...times);
  return {
    accessExpiresAt: Number.isFinite(expiry) ? new Date(expiry) : null,
  };
}
