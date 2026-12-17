import {
  onlyServiceRoutes,
  readCatalogMcp,
  type CatalogMcp,
  type StoredMcp,
} from "./artifacts/mcp-endpoint";
import type {
  ConnectorCatalogArtifact,
  ConnectorCatalogArtifactConnector,
  HttpFirewall,
  StoredHttpFirewall,
} from "./artifacts/artifacts";
import { deriveConnectorCatalogFirewallPermissions } from "./artifacts/relationships";
import { eligiblePresets, type ToolPolicy } from "./artifacts/tool-policy";

export type NetworkFirewall = HttpFirewall | { kind: "none" };
export type CatalogFirewall = NetworkFirewall | ToolPolicy;
export type CatalogEntry = Omit<
  ConnectorCatalogArtifactConnector,
  "mcp" | "firewall"
> & {
  mcp?: CatalogMcp;
  firewall: CatalogFirewall;
};
export type CatalogValidationView = Pick<
  ConnectorCatalogArtifact,
  "catalogVersion" | "categoryMetadata"
> & {
  artifactSchemaVersion: number;
  connectors: CatalogEntry[];
};

// Existing immutable rows and snapshots must remain readable by rollback APIs.
// Keep the source representation at the storage boundary until #56599.
export type StoredCatalogEntry =
  ConnectorCatalogArtifactConnector | CatalogEntry;

type StoredRoutes = {
  mcp?: StoredMcp | null;
  firewall: StoredHttpFirewall | ToolPolicy;
};

export function readCatalogEntry<
  T extends StoredRoutes & { firewall: StoredHttpFirewall },
>(
  row: T,
): Omit<T, "mcp" | "firewall"> & {
  mcp?: CatalogMcp;
  firewall: NetworkFirewall;
};
export function readCatalogEntry<T extends StoredRoutes>(
  row: T,
): Omit<T, "mcp" | "firewall"> & Pick<CatalogEntry, "mcp" | "firewall">;
export function readCatalogEntry<T extends StoredRoutes>({
  mcp,
  firewall,
  ...entry
}: T) {
  return {
    ...entry,
    ...(mcp ? { mcp: readCatalogMcp(mcp) } : {}),
    firewall:
      firewall.kind === "generated"
        ? { ...firewall, kind: "http" as const }
        : firewall,
  };
}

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
export function connectorCatalogEntryColumns(connector: StoredCatalogEntry) {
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
    firewall: connector.firewall,
    permissionSummary: connectorCatalogPermissionSummary(
      readCatalogEntry(connector),
    ),
  };
}
