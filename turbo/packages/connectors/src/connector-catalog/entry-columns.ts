import { onlyServiceRoutes, type CatalogMcp } from "./artifacts/mcp-endpoint";
import type {
  ConnectorCatalogArtifact,
  ConnectorCatalogArtifactConnector,
  HttpFirewall,
} from "./artifacts/artifacts";
import { deriveConnectorCatalogFirewallPermissions } from "./artifacts/relationships";
import { eligiblePresets, type ToolPolicy } from "./artifacts/tool-policy";

export type NetworkFirewall = HttpFirewall | { kind: "none" };
export type CatalogFirewall = NetworkFirewall | ToolPolicy;
export type CatalogEntry = Omit<
  ConnectorCatalogArtifactConnector,
  "firewall"
> & {
  mcp: CatalogMcp | null;
  firewall: CatalogFirewall;
};
export type CatalogValidationView = Omit<
  ConnectorCatalogArtifact,
  "connectors"
> & {
  connectors: CatalogEntry[];
};

export interface ConnectorCatalogPermissionSummary {
  readonly hasToolPolicy?: true;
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
  readonly unknownPolicy: HttpFirewall["defaultUnknownPolicy"];
}

/** The catalog's existing compact policy, shared by summary writes and detail reads. */
export function compactConnectorCatalogDefaultPolicy({
  firewall,
}: {
  readonly firewall: HttpFirewall;
}): ConnectorCatalogDefaultPolicy {
  const permissionNames = deriveConnectorCatalogFirewallPermissions(
    firewall.config.apis,
  ).map((permission) => {
    return permission.name;
  });
  const allowed =
    firewall.defaultAllowed === null
      ? new Set(permissionNames)
      : new Set(firewall.defaultAllowed);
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
    unknownPolicy: firewall.defaultUnknownPolicy,
  };
}

/** List readers use the prepared summary without materializing permission rules. */
export function connectorCatalogPermissionSummary({
  slug,
  mcp,
  firewall,
}: Pick<
  CatalogEntry,
  "slug" | "mcp" | "firewall"
>): ConnectorCatalogPermissionSummary {
  if (firewall.kind === "mcp") {
    const presets = eligiblePresets(slug, firewall);
    return {
      hasToolPolicy: true,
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
  if (onlyServiceRoutes(mcp) || firewall.kind === "none") {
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

/** The transport column contains endpoints and no credential material. */
export function connectorCatalogEntryColumns(connector: CatalogEntry) {
  return {
    label: connector.label,
    description: connector.description,
    category: connector.category,
    icon: connector.icon,
    tags: connector.tags,
    generation: connector.generation,
    authMethods: connector.authMethods,
    mcp: connector.mcp,
    skill: connector.skill,
    firewall: connector.firewall,
    permissionSummary: connectorCatalogPermissionSummary(connector),
  };
}
