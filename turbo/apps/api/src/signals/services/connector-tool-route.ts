import { alias } from "drizzle-orm/pg-core";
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

// #56599 removes the temporary baseline and group selector. Endpoint trust and
// member authorization must survive removal of the HTTP projection.
export const workspaceServices: ReadonlyMap<string, readonly string[]> =
  Object.freeze(
    new Map([
      ["gmail", ["gmail"]],
      ["google-drive", ["drive", "slides"]],
      ["google-docs", ["docs"]],
      ["google-sheets", ["sheets"]],
      ["google-calendar", ["calendar"]],
      ["google-contacts", ["people"]],
    ]),
  );
export function validServiceEndpoints(slug: string, policy: ToolPolicy) {
  const allowed = workspaceServices.get(slug);
  return (
    allowed !== undefined &&
    allowed.length === Object.keys(policy.servers).length &&
    allowed.every((id) => {
      const host = id === "people" ? id : id + "mcp";
      return (
        policy.servers[id]?.endpoint ===
        "https://" + host + ".googleapis.com/mcp/v1"
      );
    })
  );
}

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

export function currentBinding(owner: {
  orgId: string;
  userId: string;
  slug: string | typeof entries.slug;
}) {
  return sql`(select ${accountBindingSql()} from ${connectors} where
    ${connectors.orgId}=${owner.orgId} and ${connectors.userId}=${owner.userId}
    and ${connectors.connectorSlug}=${owner.slug})`;
}

export function groupCondition(owner: ToolOwner) {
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
    baselineHash: connectorCatalog.baselineHash,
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
    eq(routes.catalogHash, connectorCatalog.hash),
  );
}
export function routeEntryJoin(slugs: readonly string[]) {
  return and(
    eq(entries.hash, connectorCatalog.hash),
    inArray(entries.slug, [...slugs]),
  );
}

export function toolRouteSelection(
  owner: Pick<ToolOwner, "orgId" | "userId">,
  slugs: readonly string[],
) {
  return {
    columns: {
      ...toolRouteColumns(),
      actual:
        sql`coalesce(${currentBinding({ ...owner, slug: entries.slug })},'')`.mapWith(
          pgTextDecoder,
        ),
    },
    entry: routeEntryJoin(slugs),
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
  if (row.schemaVersion === 4) {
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
export function rawAccessAllowed(owner: ToolOwner): SQL {
  return sql`not exists (select 1 from ${connectorCatalog} c where c.schema_version=5 and c.rollout in ('serving','active','paused')
    and not exists (select 1 from ${routes} where ${groupCondition(owner)}
      and exists (select 1 from ${entries} e where e.hash=c.hash and e.slug=${owner.slug} and e.permission_definition->>'kind'='mcp-tools')
      and ${routes.catalogHash}=c.hash and ${routes.mode}='http' and ${routes.binding}=${currentBinding(owner)}))`;
}

const previous = alias(entries, "previous_http_entry");

export function runGroupQuery(
  owner: { orgId: string; userId: string },
  slugs: readonly string[],
  hash: string,
) {
  return {
    columns: {
      ...toolRouteColumns(),
      actual:
        sql`coalesce(${currentBinding({ ...owner, slug: entries.slug })},'')`.mapWith(
          pgTextDecoder,
        ),
      source: previous.skillContentBundleSourceVersionId,
      bundle: previous.skillContentBundle,
    },
    entries: routeEntryJoin(slugs),
    route: routeJoin(owner),
    previous,
    legacy: and(
      eq(previous.hash, connectorCatalog.baselineHash),
      eq(previous.slug, entries.slug),
    ),
    condition: and(servingCatalogCondition(), eq(connectorCatalog.hash, hash)),
  };
}
