import type { ToolPolicy } from "@okouai/connectors/connector-catalog/artifacts/v5";
import {
  connectorCatalog,
  connectorCatalogEntries as entries,
  connectorToolRoutes as routes,
} from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { and, eq, sql, inArray, type SQL } from "drizzle-orm";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { servingCatalogCondition } from "./catalog-generation";

export interface ToolOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly slug: string;
}

// Normal token rotation never changes this identity. Account replacement,
// provider identity changes and changes to effective scopes invalidate the group.
export function accountBindingSql() {
  return sql`encode(sha256(convert_to(jsonb_agg(jsonb_build_array(
    ${connectors.id},${connectors.authMethod},${connectors.storageVersion},
    ${connectors.externalId},${connectors.externalIssuer},
    case when ${connectors.oauthGrantedScopes} is json array then
       array(select distinct scope from jsonb_array_elements_text(${connectors.oauthGrantedScopes}::jsonb) as scopes(scope) order by scope)
    end)
    order by ${connectors.id})::text,'UTF8')),'hex')`;
}

type RouteOwner = Pick<ToolOwner, "orgId" | "userId"> & {
  slug: string | typeof entries.slug;
};
export function currentBinding(owner: RouteOwner) {
  return sql`(select ${accountBindingSql()} from ${connectors} where
    ${connectors.orgId}=${owner.orgId} and ${connectors.userId}=${owner.userId}
    and ${connectors.connectorSlug}=${owner.slug})`;
}

export function groupCondition(owner: RouteOwner) {
  return and(
    eq(routes.orgId, owner.orgId),
    eq(routes.userId, owner.userId),
    eq(routes.slug, owner.slug),
  );
}

function toolRouteColumns() {
  return {
    slug: entries.slug,
    schemaVersion: connectorCatalog.schemaVersion,
    definition: entries.permissionDefinition,
    catalogHash: connectorCatalog.hash,
    rollout: connectorCatalog.rollout,
    epoch: connectorCatalog.revision,
    mode: routes.mode,
    revision: routes.revision,
    generation: routes.generation,
    binding: routes.binding,
  };
}
export function routeJoin(owner: { orgId: string; userId: string }) {
  return and(
    eq(routes.orgId, owner.orgId),
    eq(routes.userId, owner.userId),
    eq(routes.slug, entries.slug),
    eq(routes.catalogHash, entries.hash),
  );
}

export function toolRouteSelection(
  owner: Pick<ToolOwner, "orgId" | "userId">,
  slugs: readonly string[],
) {
  return {
    columns: {
      ...toolRouteColumns(),
      actual: sql`case when ${entries.permissionDefinition}->>'kind'='mcp-tools'
        then coalesce(${currentBinding({ ...owner, slug: entries.slug })},'') else '' end`.mapWith(
        pgTextDecoder,
      ),
    },
    entry: and(
      eq(entries.hash, connectorCatalog.hash),
      inArray(entries.slug, [...slugs]),
    ),
    route: routeJoin(owner),
    where: servingCatalogCondition(),
  };
}

export type ToolView = {
  kind: "tools";
  policy: ToolPolicy;
  revision: string;
  generation: string;
  epoch: string;
  binding: string;
  catalogHash: string;
};
export type MemberRoute = ToolView | { kind: "http" } | { kind: "unavailable" };

export function memberRoute(
  row:
    | {
        readonly schemaVersion: number;
        readonly definition: typeof entries.$inferSelect.permissionDefinition;
        readonly catalogHash: string;
        readonly mode: string | null;
        readonly revision: string | null;
        readonly generation: string | null;
        readonly epoch: string | null;
        readonly rollout: string | null;
        readonly binding: string | null;
        readonly actual: string;
      }
    | undefined,
): MemberRoute {
  if (!row) {
    return { kind: "unavailable" };
  }
  if (
    row.schemaVersion === 4 ||
    row.definition?.kind === "http" ||
    row.definition?.kind === "none"
  ) {
    return { kind: "http" };
  }
  if (
    row.definition?.kind !== "mcp-tools" ||
    !row.binding ||
    row.binding !== row.actual ||
    !row.generation ||
    !row.revision ||
    !row.epoch
  ) {
    return { kind: "unavailable" };
  }
  if (row.mode === "http") {
    return { kind: "http" };
  }
  if (row.mode !== "tools" || row.rollout !== "active") {
    return { kind: "unavailable" };
  }
  return {
    kind: "tools",
    policy: row.definition,
    revision: row.revision,
    generation: row.generation,
    epoch: row.epoch,
    binding: row.binding,
    catalogHash: row.catalogHash,
  };
}

/** The final credential boundary also sees previously issued Runner manifests. */
export function rawAccessAllowed(owner: RouteOwner): SQL {
  return sql`not exists (select 1 from ${connectorCatalog} c join ${entries} e on e.hash=c.hash and e.slug=${owner.slug}
    where e.permission_definition->>'kind'='mcp-tools' and c.schema_version=5 and c.rollout in ('serving','active','paused')
    and not exists (select 1 from ${routes} where ${groupCondition(owner)}
      and ${routes.catalogHash}=c.hash and ${routes.mode}='http' and ${routes.binding}=${currentBinding(owner)}))`;
}
