import type { ConnectorCatalogArtifactConnector } from "./artifacts/artifacts";
import { deriveConnectorCatalogFirewallPermissions } from "./artifacts/relationships";
import type { CatalogV5Connector, ToolFirewall } from "./artifacts/v5";
import { eligiblePresets } from "./artifacts/tool-policy";

// #56599 retires the v4 writer once v5 is the only published format.
export type CatalogEntry =
  ConnectorCatalogArtifactConnector | CatalogV5Connector;
export type CatalogFirewall = CatalogEntry["firewall"] | ToolFirewall;

export interface ConnectorCatalogPermissionSummary {
  readonly hasPermissions: boolean;
  readonly permissionCount: number;
  readonly hasCategories: boolean;
  readonly hasDefaultPolicyOverrides: boolean;
}

interface ConnectorCatalogDefaultPolicy {
  readonly permissionDefault: "allow" | "deny";
  readonly permissionOverrides?: {
    readonly allow?: string[];
    readonly deny?: string[];
  };
  readonly unknownPolicy: Extract<
    ConnectorCatalogArtifactConnector["firewall"],
    { readonly kind: "generated" }
  >["defaultUnknownPolicy"];
}

/** The catalog's existing compact policy, shared by summary writes and detail reads. */
export function compactConnectorCatalogDefaultPolicy(
  connector: Pick<ConnectorCatalogArtifactConnector, "firewall">,
): ConnectorCatalogDefaultPolicy {
  if (connector.firewall.kind === "none") {
    throw new Error("Connector catalog firewall metadata is unavailable");
  }
  const permissionNames = deriveConnectorCatalogFirewallPermissions(
    connector.firewall.config.apis,
  ).map((permission) => {
    return permission.name;
  });
  const allowed =
    connector.firewall.defaultAllowed === null
      ? new Set(permissionNames)
      : new Set(connector.firewall.defaultAllowed);
  const allowCount = permissionNames.filter((permission) => {
    return allowed.has(permission);
  }).length;
  const permissionDefault =
    permissionNames.length - allowCount > allowCount ? "deny" : "allow";
  const overrides = permissionNames.filter((permission) => {
    return allowed.has(permission) !== (permissionDefault === "allow");
  });
  const overrideValue = permissionDefault === "allow" ? "deny" : "allow";
  return {
    permissionDefault,
    ...(overrides.length === 0
      ? {}
      : { permissionOverrides: { [overrideValue]: overrides } }),
    unknownPolicy: connector.firewall.defaultUnknownPolicy,
  };
}

/** List readers use the prepared summary without materializing permission rules. */
export function connectorCatalogPermissionSummary({
  slug,
  mcp,
  firewall,
}: {
  readonly slug: string;
  readonly mcp?: CatalogEntry["mcp"];
  readonly firewall: CatalogFirewall;
}): ConnectorCatalogPermissionSummary {
  if (firewall.kind === "mcp-tools") {
    const presets = eligiblePresets(slug, firewall);
    return {
      hasPermissions: presets.length > 0,
      permissionCount: presets.length,
      hasCategories: presets.some(([, tool]) => {
        return Boolean(tool.category);
      }),
      hasDefaultPolicyOverrides: presets.some(([, tool]) => {
        return tool.defaultPolicy === "allow";
      }),
    };
  }
  if (mcp !== undefined || firewall.kind === "none") {
    return {
      hasPermissions: false,
      permissionCount: 0,
      hasCategories: false,
      hasDefaultPolicyOverrides: false,
    };
  }
  const permissionCount = deriveConnectorCatalogFirewallPermissions(
    firewall.config.apis,
  ).length;
  const defaultPolicy = compactConnectorCatalogDefaultPolicy({ firewall });
  return {
    hasPermissions: permissionCount > 0,
    permissionCount,
    hasCategories: firewall.categories !== null,
    hasDefaultPolicyOverrides:
      defaultPolicy.permissionDefault !== "allow" ||
      defaultPolicy.unknownPolicy !== "allow" ||
      defaultPolicy.permissionOverrides !== undefined,
  };
}

/** Transport stays in mcp. Each entry has exactly one access policy. */
export function connectorCatalogEntryColumns(connector: CatalogEntry) {
  const firewall =
    "permissions" in connector && connector.permissions.kind === "mcp-tools"
      ? connector.permissions
      : connector.firewall;
  return {
    label: connector.label,
    description: connector.description,
    category: connector.category,
    icon: connector.icon,
    tags: connector.tags,
    generation: connector.generation,
    authMethods: connector.authMethods,
    mcp: connector.mcp ?? null,
    skill: connector.skill,
    firewall,
    permissionSummary: connectorCatalogPermissionSummary({
      slug: connector.slug,
      mcp: connector.mcp,
      firewall,
    }),
  };
}
