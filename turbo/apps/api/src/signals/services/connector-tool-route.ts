import type { ToolPolicy } from "@okouai/connectors/connector-catalog/artifacts/v5";
import {
  connectorCatalog,
  connectorCatalogEntries as entries,
} from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { and, eq, sql, type SQL } from "drizzle-orm";
import { v5 as uuidv5 } from "uuid";
import {
  nullableDriverValueDecoder,
  pgBooleanDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { servingCatalogCondition } from "./catalog-generation";

export interface ToolOwner {
  readonly orgId: string;
  readonly userId: string;
  readonly slug: string;
}

// Include account identity and effective scopes in pending approvals, but not rotating tokens.
function accountBindingSql() {
  return sql`encode(sha256(convert_to(jsonb_agg(jsonb_build_array(
    ${connectors.id},${connectors.authMethod},${connectors.storageVersion},
    ${connectors.externalId},${connectors.externalIssuer},
    case when ${connectors.oauthGrantedScopes} is json array then
       array(select distinct scope from jsonb_array_elements_text(${connectors.oauthGrantedScopes}::jsonb) as scopes(scope) order by scope)
    end)
    order by ${connectors.id})::text,'UTF8')),'hex')`;
}

export function currentBinding(owner: ToolOwner) {
  return sql`(select ${accountBindingSql()} from ${connectors} where
    ${connectors.orgId}=${owner.orgId} and ${connectors.userId}=${owner.userId}
    and ${connectors.connectorSlug}=${owner.slug})`;
}

// Permissions are shared across accounts. Use one stable row even when the
// default account changes, and its unique ID until the first tool edit.
export function permissionAccount(owner: ToolOwner, value: SQL) {
  return sql`(select ${value} from ${connectors} where
    ${connectors.orgId}=${owner.orgId} and ${connectors.userId}=${owner.userId}
    and ${connectors.connectorSlug}=${owner.slug}
    order by ${connectors.createdAt}, ${connectors.id} limit 1)`;
}

export const storedToolRevision = sql`coalesce(${connectors.toolPermissionRevision},${connectors.id})`;
export function currentToolRevision(owner: ToolOwner) {
  return permissionAccount(owner, storedToolRevision);
}

export const toolPolicyCondition =
  sql`${entries.firewall}->>'kind' is not distinct from 'mcp-tools'`.mapWith(
    pgBooleanDecoder,
  );
export const httpPolicyCondition = sql`${entries.firewall}->>'kind' in ('none','generated')`;

export function toolRouteSelection(owner: ToolOwner) {
  return {
    columns: {
      // Do not transfer HTTP rules when checking an account's tool route.
      firewall:
        sql`case when ${httpPolicyCondition} then null else ${entries.firewall} end`.mapWith(
          nullableDriverValueDecoder(entries.firewall),
        ),
      mcp: entries.mcp,
      catalogHash: connectorCatalog.hash,
      revision:
        sql`case when ${toolPolicyCondition} then ${currentToolRevision(owner)} end`.mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
      binding:
        sql`case when ${toolPolicyCondition} then ${currentBinding(owner)} end`.mapWith(
          nullableDriverValueDecoder(pgTextDecoder),
        ),
    },
    entry: and(
      eq(entries.hash, connectorCatalog.hash),
      eq(entries.slug, owner.slug),
    ),
    where: servingCatalogCondition(),
  };
}

export type ToolView = {
  kind: "tools";
  policy: ToolPolicy;
  revision: string;
  binding: string | null;
  catalogHash: string;
};
export type MemberRoute = ToolView | { kind: "http" } | { kind: "unavailable" };

export function memberRoute(
  row:
    | {
        readonly firewall: typeof entries.$inferSelect.firewall | null;
        readonly mcp: typeof entries.$inferSelect.mcp;
        readonly catalogHash: string;
        readonly revision: string | null;
        readonly binding: string | null;
      }
    | undefined,
): MemberRoute {
  if (!row) {
    return { kind: "unavailable" };
  }
  if (row.firewall === null) {
    return { kind: "http" };
  }
  if (
    row.firewall.kind !== "mcp-tools" ||
    !row.mcp ||
    !("servers" in row.mcp)
  ) {
    return { kind: "unavailable" };
  }
  return {
    kind: "tools",
    policy: { ...row.firewall, servers: row.mcp.servers },
    // A disconnected catalog preview has no member revision to read or edit.
    revision: row.revision ?? uuidv5(row.catalogHash, uuidv5.URL),
    binding: row.binding,
    catalogHash: row.catalogHash,
  };
}

/** The final credential boundary also sees previously issued Runner manifests. */
export function rawAccessAllowed(slug: string): SQL {
  return sql`not exists (
    select 1 from ${connectorCatalog}
    join ${entries} on ${entries.hash} = ${connectorCatalog.hash}
    where ${entries.slug} = ${slug} and ${toolPolicyCondition}
      and ${connectorCatalog.schemaVersion} = 5
  )`;
}
