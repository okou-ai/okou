import { isDeepStrictEqual } from "node:util";

import {
  extractFirewallTemplateReferences,
  normalizeFirewallFixedHost,
  type FirewallBaseHostPolicy,
  type FirewallConfig,
} from "../../firewall-types";

import type { CatalogValidationConnector, CatalogValidationView } from "./v5";
import type { HttpFirewall, ConnectorCatalogAuthMethod } from "./artifacts";
import {
  firewallAuthInjectsCredentials,
  firewallBaseVariableNames,
  firewallTemplateReferences,
  parseFirewallBaseUrl,
  validateFirewallGeneratorResult,
} from "./firewall";
import {
  catalogSourceSchema,
  connectorSourceSchema,
  validateCatalogSourceSemantics,
  validateConnectorSourceSemantics,
  type ConnectorGrantSource,
} from "./source";

import { ConnectorCatalogRelationshipError } from "./relationship-error";
import {
  AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME,
  automaticMcpRuntimeFirewallAuthKind,
} from "./mcp-auth";
import {
  mcpEndpointFirewallBase,
  serviceServers,
  onlyServiceRoutes,
  serviceResource,
} from "./mcp-endpoint";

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

function sourceGrant(method: ConnectorCatalogAuthMethod): ConnectorGrantSource {
  switch (method.grant.kind) {
    case "manual": {
      return {
        kind: method.grant.kind,
        fields: method.grant.fields.map((field) => {
          return {
            privateName: field.privateName,
            publicId: field.publicId,
            label: field.label,
            required: field.required,
            ...(field.placeholder === null
              ? {}
              : { placeholder: field.placeholder }),
            storage: field.storage,
            ...(field.normalize === undefined
              ? {}
              : { normalize: field.normalize }),
          };
        }),
      };
    }
    case "device-auth": {
      return {
        kind: method.grant.kind,
        scopes: method.grant.scopes,
        outputs: method.grant.outputs,
        startOptions: method.grant.startOptions.map((option) => {
          return {
            privateName: option.privateName,
            publicId: option.publicId,
            kind: option.kind,
            label: option.label,
            required: option.required,
            ...(option.defaultValue === null
              ? {}
              : { defaultValue: option.defaultValue }),
            options: option.options,
          };
        }),
      };
    }
    case "auth-code":
    case "external-code":
    case "openid-auth":
    case "none":
    case "automatic": {
      return method.grant;
    }
  }
}

function validateConnectorSemantics(artifact: CatalogValidationView): void {
  const catalogSource = catalogSourceSchema.parse({
    catalogVersion: artifact.catalogVersion,
    categoryMetadata: artifact.categoryMetadata,
  });
  validateCatalogSourceSemantics(catalogSource);

  const categoryIds = new Set(
    artifact.categoryMetadata.categories.map((category) => {
      return category.id;
    }),
  );
  const secretOwners = new Map<string, string>();
  const variableOwners = new Map<string, string>();
  const skillStorageOwners = new Map<string, string>();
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
    const source = connectorSourceSchema.parse({
      label: connector.label,
      description: connector.description,
      category: connector.category,
      generation: connector.generation,
      tags: connector.tags,
      authMethods: connector.authMethods.map((method) => {
        return {
          id: method.id,
          label: method.label,
          description: method.description,
          visible: method.visible,
          ...(method.client === undefined ? {} : { client: method.client }),
          storage: method.storage,
          grant: sourceGrant(method),
          access: method.access,
          revoke: method.revoke,
        };
      }),
    });
    validateConnectorSourceSemantics({
      connectorSlug: connector.slug,
      hasMcp: connector.mcp !== undefined || connector.firewall.kind === "mcp",
      source,
    });

    if (connector.skill.kind === "bundled") {
      if ("storageName" in connector.skill) {
        const storageOwner = skillStorageOwners.get(
          connector.skill.storageName,
        );
        if (storageOwner !== undefined) {
          throw new ConnectorCatalogRelationshipError(
            "duplicate-skill-storage-owner",
            `Connector skill storage ${connector.skill.storageName} is claimed by ${storageOwner} and ${connector.slug}`,
          );
        }
        skillStorageOwners.set(connector.skill.storageName, connector.slug);
      }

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

export function connectorCatalogFirewallConfig(
  connector: Pick<CatalogValidationConnector, "slug" | "firewall">,
): FirewallConfig | null {
  const http =
    connector.firewall.kind === "mcp"
      ? connector.firewall.http
      : connector.firewall;
  if (!http || http.kind === "none") return null;
  return { name: connector.slug, ...http.config };
}

function validateFirewallBindings(args: {
  readonly connector: CatalogValidationConnector;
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
    args.connector.mcp !== undefined &&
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

function validateServiceRoute(
  api: FirewallConfig["apis"][number],
  generic: boolean,
  automatic: boolean,
) {
  const kind = automaticMcpRuntimeFirewallAuthKind(api.auth);
  if (
    api.auth.base !== undefined ||
    api.hostPolicy !== undefined ||
    (generic &&
      ((kind !== "none" && !(automatic && kind === "oauth")) ||
        (api.permissions?.length ?? 0) > 0))
  ) {
    throw new ConnectorCatalogRelationshipError(
      "mcp-firewall-contract",
      "Invalid MCP service authentication or endpoint",
    );
  }
}

function validateServiceDefaults(
  http: HttpFirewall,
  count: number,
  generic: boolean,
) {
  if (
    http.config.apis.length !== count ||
    (generic &&
      (Object.keys(http.config.placeholders ?? {}).length !== 0 ||
        http.categories !== null ||
        http.defaultAllowed !== null ||
        http.defaultUnknownPolicy !== "allow"))
  ) {
    throw new ConnectorCatalogRelationshipError(
      "mcp-firewall-contract",
      "Invalid MCP service defaults",
    );
  }
}

function validateMcpFirewall(
  connector: CatalogValidationConnector,
  http: HttpFirewall | undefined,
): void {
  if (!connector.mcp) return;
  const services = serviceServers(connector.mcp);
  const automatic = connector.authMethods.some((method) => {
    return method.grant.kind === "automatic";
  });
  const generic =
    automatic ||
    connector.authMethods.some((method) => {
      return method.grant.kind === "none";
    });
  if (!http) {
    throw new ConnectorCatalogRelationshipError(
      "mcp-firewall-contract",
      "Missing service network routes",
    );
  }
  if (onlyServiceRoutes(connector.mcp)) {
    validateServiceDefaults(http, services.length, generic);
  }
  // A service endpoint has one query-free network route. Resolve all
  // endpoints in one pass, including in large mixed catalogs.
  const bases = new Set(
    services.map(({ endpoint }) => {
      return mcpEndpointFirewallBase(endpoint);
    }),
  );
  const routes = http.config.apis.filter((api) => {
    return bases.has(api.base);
  });
  if (
    routes.length !== services.length ||
    bases.size !== services.length ||
    new Set(
      routes.map(({ base }) => {
        return base;
      }),
    ).size !== bases.size
  ) {
    throw new ConnectorCatalogRelationshipError(
      "mcp-firewall-contract",
      "MCP service needs a unique fixed network route",
    );
  }
  for (const api of routes) {
    validateServiceRoute(api, generic, automatic);
  }
  if (
    automatic &&
    (!serviceResource(connector.mcp) ||
      http.config.apis.some((api) => {
        return (
          !bases.has(api.base) &&
          firewallTemplateReferences(api.auth).secrets.has(
            AUTOMATIC_MCP_RUNTIME_ACCESS_TOKEN_SECRET_NAME,
          )
        );
      }))
  ) {
    throw new ConnectorCatalogRelationshipError(
      "mcp-firewall-contract",
      "Automatic OAuth requires one identifiable MCP resource for the account",
    );
  }
}

function validateFirewallSemantics(artifact: CatalogValidationView): void {
  for (const connector of artifact.connectors) {
    const http =
      connector.firewall.kind === "mcp"
        ? connector.firewall.http
        : connector.firewall;
    validateMcpFirewall(connector, http?.kind === "none" ? undefined : http);
    if (!http || http.kind === "none") {
      continue;
    }
    const firewall = connectorCatalogFirewallConfig(connector);
    if (firewall === null) {
      throw new ConnectorCatalogRelationshipError(
        "missing-generated-firewall",
        "Generated connector firewall is unavailable",
      );
    }
    validateFirewallGeneratorResult({
      firewall,
      categories: http.categories,
      defaultAllowed: http.defaultAllowed,
      defaultUnknownPolicy: http.defaultUnknownPolicy,
    });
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

export function validateConnectorCatalogArtifact(
  artifact: CatalogValidationView,
): void {
  validateConnectorSemantics(artifact);
  validateFirewallSemantics(artifact);
}
