import { isDeepStrictEqual } from "node:util";

import {
  extractFirewallTemplateReferences,
  normalizeFirewallFixedHost,
  type FirewallBaseHostPolicy,
  type FirewallConfig,
} from "../../firewall-types";

import type {
  CatalogEntry,
  CatalogFirewall,
  NetworkFirewall,
} from "../entry-columns";
import type {
  ConnectorCatalogArtifact,
  ConnectorCatalogArtifactConnector,
} from "./artifacts";
import type { PreparedConnectorCatalog } from "./prepare";
import {
  firewallAuthInjectsCredentials,
  firewallBaseVariableNames,
  firewallTemplateReferences,
  parseFirewallBaseUrl,
  validateHttpFirewall,
} from "./firewall";
import {
  validateAuthMethodSemantics,
  validateCategoryMetadata,
} from "./source";
import { ConnectorCatalogRelationshipError } from "./relationship-error";
import {
  AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME,
  automaticMcpRuntimeFirewallAuthKind,
} from "./mcp-auth";
import { mcpEndpointFirewallBase } from "./mcp-endpoint";

const MODEL_PROVIDER_FIREWALL_PREFIX = "model-provider:";

function compareStrings(left: string, right: string): number {
  return left < right ? -1 : left > right ? 1 : 0;
}

function sortedUniqueStrings(values: Iterable<string>): string[] {
  return [...new Set(values)].sort(compareStrings);
}

interface ConnectorCatalogFirewallPermission {
  readonly name: string;
  readonly description?: string;
}

export function deriveConnectorCatalogFirewallPermissions(
  apis: FirewallConfig["apis"],
): readonly ConnectorCatalogFirewallPermission[] {
  const permissions = new Map<string, ConnectorCatalogFirewallPermission>();
  for (const api of apis) {
    for (const permission of api.permissions ?? []) {
      if (!permissions.has(permission.name)) {
        permissions.set(permission.name, {
          name: permission.name,
          ...(permission.description === undefined
            ? {}
            : { description: permission.description }),
        });
      }
    }
  }
  return [...permissions.values()].sort((left, right) => {
    return compareStrings(left.name, right.name);
  });
}

function validateConnectorSemantics(artifact: ConnectorCatalogArtifact): void {
  validateCategoryMetadata(artifact.categoryMetadata);
  const categoryIds = new Set(
    artifact.categoryMetadata.categories.map((category) => {
      return category.id;
    }),
  );
  const secretOwners = new Map<string, string>();
  const variableOwners = new Map<string, string>();
  const skillVersionOwners = new Map<string, string>();

  for (const connector of artifact.connectors) {
    if (connector.slug.startsWith(MODEL_PROVIDER_FIREWALL_PREFIX)) {
      throw new ConnectorCatalogRelationshipError(
        "reserved-connector-ownership",
        `Connector catalog uses reserved ownership: ${connector.slug}`,
      );
    }
    if (!categoryIds.has(connector.category)) {
      throw new ConnectorCatalogRelationshipError(
        "unknown-category",
        `Unknown category for connector ${connector.slug}`,
      );
    }
    validateMcpRoutes(connector);
    if (connector.skill.kind === "bundled") {
      const versionOwner = skillVersionOwners.get(connector.skill.versionId);
      if (versionOwner !== undefined) {
        throw new ConnectorCatalogRelationshipError(
          "duplicate-skill-version-owner",
          `Connector skill version ${connector.skill.versionId} is claimed by ${versionOwner} and ${connector.slug}`,
        );
      }
      skillVersionOwners.set(connector.skill.versionId, connector.slug);
    }

    for (const method of connector.authMethods) {
      validateAuthMethodSemantics({
        connectorSlug: connector.slug,
        authMethod: method,
      });
      for (const secretName of method.storage.secrets) {
        const owner = secretOwners.get(secretName);
        if (owner !== undefined && owner !== connector.slug) {
          throw new ConnectorCatalogRelationshipError(
            "duplicate-storage-secret-owner",
            `Connector storage secret ${secretName} is claimed by ${owner} and ${connector.slug}`,
          );
        }
        secretOwners.set(secretName, connector.slug);
      }
      for (const variableName of method.storage.variables) {
        const owner = variableOwners.get(variableName);
        if (owner !== undefined && owner !== connector.slug) {
          throw new ConnectorCatalogRelationshipError(
            "duplicate-storage-variable-owner",
            `Connector storage variable ${variableName} is claimed by ${owner} and ${connector.slug}`,
          );
        }
        variableOwners.set(variableName, connector.slug);
      }
    }
  }
}

/** HTTP requests and MCP transports share the same network matcher. */
export function networkFirewall(firewall: CatalogFirewall): NetworkFirewall {
  return firewall.kind === "mcp" ? firewall.http : firewall;
}

export function connectorCatalogFirewallConfig(
  connector: Pick<CatalogEntry, "slug" | "firewall">,
): FirewallConfig | null {
  const http = networkFirewall(connector.firewall);
  if (http.kind === "none") return null;
  return { name: connector.slug, ...http.config };
}

function validateFirewallBindings(args: {
  readonly connector: CatalogEntry;
  readonly firewall: FirewallConfig;
}): void {
  const knownEnvironmentNames = new Set<string>();
  for (const method of args.connector.authMethods) {
    for (const name of Object.keys(
      "envBindings" in method.access ? method.access.envBindings : {},
    )) {
      knownEnvironmentNames.add(name);
    }
    for (const name of "platformSecrets" in method.access
      ? (method.access.platformSecrets ?? [])
      : []) {
      knownEnvironmentNames.add(name);
    }
  }
  if (
    args.connector.mcp !== null &&
    args.connector.authMethods.some((method) => {
      return method.grant.kind === "automatic";
    })
  ) {
    knownEnvironmentNames.add(AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME);
  }
  const references = firewallTemplateReferences(args.firewall.apis);
  const unknown = [...references.secrets, ...references.vars].filter((name) => {
    return !knownEnvironmentNames.has(name);
  });
  if (unknown.length > 0) {
    throw new ConnectorCatalogRelationshipError(
      "unknown-firewall-binding",
      `Firewall references unknown connector bindings: ${sortedUniqueStrings(unknown).join(", ")}`,
    );
  }
}

function validateBaseUrlTemplates(
  connectorSlug: string,
  firewall: FirewallConfig,
): void {
  const templates = new Map<string, FirewallBaseHostPolicy | undefined>();
  for (const api of firewall.apis) {
    if (!api.base.includes("${{")) {
      continue;
    }
    parseFirewallBaseUrl(api.base);
    if (
      templates.has(api.base) &&
      !isDeepStrictEqual(templates.get(api.base), api.hostPolicy)
    ) {
      throw new ConnectorCatalogRelationshipError(
        "conflicting-firewall-host-policies",
        `Firewall base URL host policies conflict: ${connectorSlug} (${api.base})`,
      );
    }
    templates.set(api.base, api.hostPolicy);
  }
}

export interface ConnectorCatalogFirewallBaseUrlTemplate {
  readonly base: string;
  readonly credentialed: boolean;
  readonly hostPolicy?: FirewallBaseHostPolicy;
}

export interface ConnectorCatalogFirewallRoutingApi {
  readonly base: string;
  readonly usesAwsSigv4: boolean;
  readonly environmentNames: readonly string[];
  readonly routes: readonly {
    readonly permissionName: string;
    readonly rule: string;
  }[];
}

interface ConnectorCatalogFirewallBaseUrls {
  readonly baseUrlVarNames: readonly string[];
  readonly baseUrlTemplates: readonly ConnectorCatalogFirewallBaseUrlTemplate[];
}

export interface ConnectorCatalogFirewallRouting extends ConnectorCatalogFirewallBaseUrls {
  readonly fixedHosts: readonly string[];
  readonly apis: readonly ConnectorCatalogFirewallRoutingApi[];
}

export function deriveConnectorCatalogFirewallBaseUrls(
  apis: FirewallConfig["apis"],
): ConnectorCatalogFirewallBaseUrls {
  return {
    baseUrlVarNames: sortedUniqueStrings(
      apis.flatMap((api) => {
        return firewallBaseVariableNames(api.base);
      }),
    ),
    baseUrlTemplates: apis
      .filter((api) => {
        return api.base.includes("${{");
      })
      .map((api) => {
        return {
          base: api.base,
          credentialed: firewallAuthInjectsCredentials(api.auth),
          ...(api.hostPolicy === undefined
            ? {}
            : { hostPolicy: api.hostPolicy }),
        };
      })
      .sort((left, right) => {
        return compareStrings(left.base, right.base);
      }),
  };
}

export function deriveConnectorCatalogFirewallRouting(
  firewall: FirewallConfig,
): ConnectorCatalogFirewallRouting {
  return {
    fixedHosts: sortedUniqueStrings(
      firewall.apis.flatMap((api) => {
        const parsed = parseFirewallBaseUrl(api.base);
        return api.base.includes("${{") ? [] : [parsed.host];
      }),
    ),
    ...deriveConnectorCatalogFirewallBaseUrls(firewall.apis),
    apis: firewall.apis.map((api) => {
      const references = extractFirewallTemplateReferences([api]);
      return {
        base: api.base,
        usesAwsSigv4: api.auth.awsSigv4 !== undefined,
        environmentNames: sortedUniqueStrings([
          ...references.secrets,
          ...references.vars,
        ]),
        routes: (api.permissions ?? []).flatMap((permission) => {
          return permission.rules.map((rule) => {
            return { permissionName: permission.name, rule };
          });
        }),
      };
    }),
  };
}

function validateMcpRoutes({
  firewall,
  authMethods,
}: ConnectorCatalogArtifactConnector): void {
  const { servers } = firewall;
  if (!servers) return;

  const automatic = authMethods.some(({ grant }) => {
    return grant.kind === "automatic";
  });
  const generic =
    automatic ||
    authMethods.some(({ grant }) => {
      return grant.kind === "none";
    });
  // The network matcher removes queries. Check service ownership against the
  // declared HTTP bases as well as the other services.
  const apis = "apis" in firewall ? firewall.apis : [];
  const bases = new Set(
    apis.map(({ base }) => {
      return base;
    }),
  );
  let oauthServers = 0;
  for (const server of servers) {
    const base = mcpEndpointFirewallBase(server.endpoint);
    if (bases.has(base)) {
      throw new ConnectorCatalogRelationshipError(
        "mcp-firewall-contract",
        "MCP service needs a unique fixed network route",
      );
    }
    bases.add(base);
    if (!generic) continue;
    const kind = automaticMcpRuntimeFirewallAuthKind(server.auth);
    if (kind === "oauth" && automatic) {
      oauthServers++;
    } else if (kind !== "none") {
      throw new ConnectorCatalogRelationshipError(
        "mcp-firewall-contract",
        "Invalid MCP service authentication",
      );
    }
  }
  if (
    automatic &&
    ((servers.length > 1 && oauthServers !== 1) ||
      apis.some((api) => {
        return firewallTemplateReferences(api.auth).secrets.has(
          AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME,
        );
      }))
  ) {
    throw new ConnectorCatalogRelationshipError(
      "mcp-firewall-contract",
      "Automatic OAuth requires one identifiable MCP resource for the account",
    );
  }
}

export function validateConnectorCatalogArtifact({
  artifact,
  entries,
}: PreparedConnectorCatalog): void {
  validateConnectorSemantics(artifact);
  for (const connector of entries) {
    const http = networkFirewall(connector.firewall);
    if (http.kind === "none") continue;
    const firewall = { name: connector.slug, ...http.config };
    validateHttpFirewall(firewall, http);
    validateFirewallBindings({ connector, firewall });
    validateBaseUrlTemplates(connector.slug, firewall);

    const routing = deriveConnectorCatalogFirewallRouting(firewall);
    for (const rawHost of routing.fixedHosts) {
      const host = normalizeFirewallFixedHost(rawHost);
      if (!host) {
        throw new ConnectorCatalogRelationshipError(
          "invalid-firewall-fixed-host",
          `Firewall fixed host is invalid: ${connector.slug}`,
        );
      }
    }
  }
}
