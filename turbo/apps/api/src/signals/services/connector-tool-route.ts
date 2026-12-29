import { mcpEndpointFirewallBase } from "@okouai/connectors/connector-catalog/artifacts/mcp-endpoint";
import {
  FirewallBaseUrlResolutionError,
  firewallAuthInjectsCredentials,
  resolveFirewallBaseUrlTemplate,
} from "@okouai/connectors/firewall-types";
import type { ConnectorRuntimeAuthSelection } from "./connector-catalog-slug-source.service";
import { safeSync } from "../utils";
import {
  type connectorCatalog,
  connectorCatalogEntries as entries,
} from "@okouai/db/runtime/connector-catalog";
import { connectors } from "@okouai/db/runtime/connector";
import { and, eq, sql } from "drizzle-orm";
import { alias, QueryBuilder } from "drizzle-orm/pg-core";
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

// Immutable releases outlive the one-hour approval. Compare only the
// connector's access configuration, and fail closed if either entry is gone.
export function matchingToolPolicy(
  slug: string,
  approvedHash: string,
  currentHash: string | typeof connectorCatalog.hash,
) {
  const approved = alias(entries, "approved_entry");
  return new QueryBuilder()
    .select({ slug: entries.slug })
    .from(entries)
    .innerJoin(approved, eq(approved.slug, entries.slug))
    .where(
      and(
        eq(entries.slug, slug),
        eq(entries.hash, currentHash),
        eq(approved.hash, approvedHash),
        eq(entries.authMethods, approved.authMethods),
        eq(entries.mcp, approved.mcp),
        eq(entries.firewall, approved.firewall),
      ),
    );
}

// Ordinary credential lookups cannot stand in for protected MCP admission.
export function runnerCredentialsAllowed(
  snapshot: ConnectorRuntimeAuthSelection,
  slug: string,
  match?: {
    readonly base?: string;
    readonly routingVariables: Record<string, string>;
  },
): boolean {
  const connector = snapshot.connectors.get(slug);
  if (
    !connector ||
    !connector.services.some((service) => {
      return service.toolPermissions !== undefined;
    })
  ) {
    return true;
  }
  if (!match?.base) {
    // Unbound requests still need an independent HTTP or unrestricted MCP route.
    return (
      !connector.mcpOnly ||
      connector.services.some((service) => {
        return service.toolPermissions === undefined;
      })
    );
  }
  const service = connector.services.find(({ endpoint }) => {
    return mcpEndpointFirewallBase(endpoint) === match.base;
  });
  if (service) {
    return !service.toolPermissions;
  }

  // Match the host's expanded base using its pinned routing values.
  const firewall = snapshot.serverFirewalls.getRuntimeFirewall(slug);
  if (!firewall) {
    return false;
  }
  return firewall.apis.some((api) => {
    const resolved = safeSync(() => {
      return resolveFirewallBaseUrlTemplate({
        serviceName: slug,
        base: api.base,
        vars: match.routingVariables,
        credentialed: firewallAuthInjectsCredentials(api.auth),
        hostPolicy: api.hostPolicy,
      });
    });
    if ("error" in resolved) {
      if (resolved.error instanceof FirewallBaseUrlResolutionError) {
        return false;
      }
      throw resolved.error;
    }
    return resolved.ok === match.base;
  });
}
