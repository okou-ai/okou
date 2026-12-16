import { servingCatalogCondition } from "./catalog-generation";
import type { ToolPolicy } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  connectorCatalog,
  connectorCatalogEntries as entries,
} from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { sql, type SQL } from "drizzle-orm";
import { pgBooleanDecoder } from "../../lib/db-structured-result";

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

export const toolPolicyCondition =
  sql`${entries.firewall}->>'kind' is not distinct from 'mcp'`.mapWith(
    pgBooleanDecoder,
  );
export interface ToolView {
  policy: ToolPolicy;
  binding: string;
  catalogHash: string;
}

/** A stale Runner cannot obtain a credential for a protected endpoint without
 * identifying the operation. Other routes on the account remain independent. */
export function runnerCredentialsAllowed(
  slug: string,
  base: string | undefined,
): SQL {
  return sql`not exists (
    select 1 from ${connectorCatalog}
    join ${entries} on ${entries.hash} = ${connectorCatalog.hash}
    where ${entries.slug} = ${slug} and ${toolPolicyCondition}
      and ${servingCatalogCondition()}
      and not exists (
        select 1 from jsonb_array_elements(${entries.firewall}->'http'->'config'->'apis') as route
        where (${base ?? null}::text is null or route->>'base' = ${base ?? null})
          and not exists (
            select 1 from jsonb_each(${entries.firewall}->'servers') as server
            where split_part(server.value->>'endpoint','?',1) = route->>'base'
          )
      )
  )`;
}
