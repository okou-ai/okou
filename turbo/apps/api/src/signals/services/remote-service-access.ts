import {
  isNodeHostSessionId,
  NODE_HOST_SESSION_PREFIX,
} from "./computer-use-host-auth.service";
import { sharedConnection } from "./remote-audience";
import { remoteMemberGrants } from "@okouai/db/schema/remote-sharing";
import { verifyClerkComputerUseMembership } from "../external/clerk";
import { command } from "ccstate";
import { and, eq, exists, isNull, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import type { RemoteService } from "@okouai/api-contracts/validators/remote-device-approval";
import type { RemoteServicePolicy } from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHosts as hosts } from "@okouai/db/runtime/computer-use-host";
import { remoteServiceGrants as grants } from "@okouai/db/schema/remote-service-grant";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  remoteDeviceAllowed,
  remoteDeviceRunActive,
  remoteDeviceStatementTime,
  type RemoteDeviceOwner,
} from "./remote-device-access";

export function hasServiceGrants() {
  return exists(
    new QueryBuilder()
      .select({ id: grants.connectionId })
      .from(grants)
      .where(eq(grants.connectionId, hosts.id)),
  );
}

// A Mac grant is projected onto the five existing service rows so older
// readers still enforce the same deadline. A partial set is never authority.
export const macServices = [
  "exec",
  "fs",
  "forward",
  "desktop",
  "resources",
] as const;

export function hasActiveServiceGrant() {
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
      )
      .groupBy(grants.connectionId)
      .having(sql`${hosts.sessionId} LIKE ${NODE_HOST_SESSION_PREFIX + "%"} OR
        (count(*) = ${macServices.length} AND
          (count(${grants.expiresAt}) = 0 OR
           (count(${grants.expiresAt}) = count(*) AND min(${grants.expiresAt}) = max(${grants.expiresAt}))))`),
  );
}

export function computerAccessAllowed() {
  return sql`(${hasActiveServiceGrant()} OR (${remoteDeviceAllowed(hosts)} AND NOT ${hasServiceGrants()}))`;
}

type Grant = typeof grants.$inferSelect;
export function servicePolicies(
  desktop: boolean,
  saved: readonly Grant[],
  legacy: { accessAllowed: boolean; accessExpiresAt: Date | null },
  now: Date,
  { resources, unified }: { resources?: boolean; unified?: boolean } = {},
): RemoteServicePolicy[] {
  const services: RemoteService[] = ["exec", "fs", "forward"];
  if (desktop) {
    services.push("desktop");
  }
  if (resources) {
    services.push("resources");
  }
  // A legacy blanket grant excluded resource access. Never upgrade it
  // implicitly when switching a Mac to the unified model.
  if (unified) {
    const first = saved[0];
    const matches =
      first &&
      saved.length === macServices.length &&
      saved.every((row) => {
        return (
          row.action === first.action &&
          row.expiresAt?.getTime() === first.expiresAt?.getTime()
        );
      });
    const denied = saved.some((row) => {
      return row.action === "deny";
    });
    if (!matches || (first.expiresAt && first.expiresAt <= now)) {
      return services.map((service) => {
        return { service, action: denied ? "deny" : "ask", expiresAt: null };
      });
    }
  }
  return services.map((service) => {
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

// Bind every requested service to the same owner, live registration and Run
// at ticket issuance. A relay alone carries no service capability.
export const serviceDeadline$ = command(
  async (
    { get },
    params: RemoteDeviceOwner & {
      targetHostId: string;
      runId?: string;
      services: readonly RemoteService[];
      servicePermissions: boolean;
    },
    generation: number,
    signal: AbortSignal,
  ) => {
    const rows = await get(db$)
      .select({
        accessAllowed: hosts.accessAllowed,
        accessExpiresAt: hosts.accessExpiresAt,
        sessionId: hosts.sessionId,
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
    const unified =
      !isNodeHostSessionId(host.sessionId ?? "") &&
      (Boolean(host.grant) || params.servicePermissions);
    const policies = servicePolicies(
      true,
      rows.flatMap(({ grant }) => {
        return grant ? [grant] : [];
      }),
      host,
      nowDate(),
      {
        resources: true,
        unified,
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
