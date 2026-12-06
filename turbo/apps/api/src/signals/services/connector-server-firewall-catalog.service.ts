import { isDeepStrictEqual } from "node:util";

import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import {
  connectorAuthMethodRuntimeMetadata,
  type ConnectorRuntimeBindingEntry,
} from "@okouai/connectors/connector-auth-method";
import type { ConnectorAuthMethodRuntimeConfig } from "@okouai/connectors/connector-config";
import type { FirewallPermissionPolicyDefaultMetadata } from "@okouai/connectors/firewall-metadata/policy";
import { projectRuntimeFirewall } from "@okouai/connectors/firewall-metadata/runner-runtime-catalog";
import {
  extractSecretNamesFromApis,
  normalizeFirewallFixedHost,
  UNKNOWN_PERMISSION_GRANT,
  type FirewallBaseHostPolicy,
  type Firewall,
  type FirewallPolicyValue,
} from "@okouai/connectors/firewall-types";

import type {
  ConnectorCatalogArtifact,
  ConnectorCatalogArtifactConnector,
} from "@okouai/connectors/connector-catalog/artifacts/artifacts";
import {
  connectorCatalogFirewallConfig,
  deriveConnectorCatalogFirewallBaseUrls,
  deriveConnectorCatalogFirewallPermissions,
  deriveConnectorCatalogFirewallRouting,
  type ConnectorCatalogFirewallRouting,
} from "@okouai/connectors/connector-catalog/artifacts/relationships";

import { singleton } from "../../lib/singleton";
import type { ExternalCatalogIdentity } from "./connector-catalog-view";

const POLICY_VALUES = ["allow", "deny", "ask"] as const;
export const DEFAULT_FIREWALL_SECRET_PLACEHOLDER =
  "c0ffee5afe10ca1c0ffee5afe10ca1c0ffee5afe";

type AcceptedFirewallConfig = NonNullable<
  ReturnType<typeof connectorCatalogFirewallConfig>
>;
type AcceptedGeneratedFirewall = Extract<
  ConnectorCatalogArtifactConnector["firewall"],
  { readonly kind: "generated" }
>;

interface AcceptedServerFirewall {
  readonly connectorSlug: ConnectorSlug;
  readonly label: string;
  readonly billable: boolean;
  readonly firewall: AcceptedFirewallConfig;
  readonly defaultAllowed: AcceptedGeneratedFirewall["defaultAllowed"];
  readonly defaultUnknownPolicy: AcceptedGeneratedFirewall["defaultUnknownPolicy"];
}

export interface ConnectorServerFirewallPermissionIndex {
  readonly connectorSlug: ConnectorSlug;
  readonly label: string;
  readonly permissionNames: ReadonlySet<string>;
  readonly permissionDescriptions: ReadonlyMap<string, string>;
  readonly defaultPermissionPolicies: Readonly<
    Record<string, FirewallPolicyValue>
  >;
  readonly defaultUnknownPolicy: FirewallPolicyValue;
  readonly defaultPolicy: FirewallPermissionPolicyDefaultMetadata;
  hasPermission(name: string): boolean;
  permissionDescription(name: string): string | null;
}

export interface ConnectorServerFirewallExecutionBaseUrlTemplate {
  readonly base: string;
  readonly credentialed: boolean;
  readonly hostPolicy?: FirewallBaseHostPolicy;
}

export interface ConnectorServerFirewallExecutionMetadata {
  readonly connectorSlug: ConnectorSlug;
  readonly billable: boolean;
  readonly baseUrlVarNames: readonly string[];
  readonly baseUrlTemplates: readonly ConnectorServerFirewallExecutionBaseUrlTemplate[];
  readonly secretPlaceholderNames: readonly string[];
  readonly placeholderValues: Readonly<Record<string, string>>;
}

export interface ConnectorServerFirewallRoutingIndexMetadata {
  readonly connectorSlug: ConnectorSlug;
  readonly label: string;
  readonly apis: readonly FirewallRoutingIndexApiMetadata[];
}

export interface ConnectorServerFirewallRoutingMetadata {
  readonly connectorSlug: ConnectorSlug;
  readonly label: string;
  readonly apis: readonly FirewallRoutingApiMetadata[];
}

export interface ConnectorServerFirewallHostOwner {
  readonly connectorSlug: ConnectorSlug;
  readonly label: string;
}

export interface ConnectorServerFirewallMetadataCatalog {
  has(connectorSlug: string): boolean;
  isMcp(connectorSlug: string): boolean;
  loadPermissionIndex(
    connectorSlug: string,
  ): Promise<ConnectorServerFirewallPermissionIndex | null>;
  getRoutingIndexMetadata(
    connectorSlug: string,
  ): ConnectorServerFirewallRoutingIndexMetadata | null;
  loadRoutingMetadata(
    connectorSlug: string,
  ): Promise<ConnectorServerFirewallRoutingMetadata | null>;
}

export interface ConnectorServerFirewallSelection extends ConnectorServerFirewallMetadataCatalog {
  getRuntimeFirewall(connectorSlug: string): Firewall | null;
  getExecutionMetadata(
    connectorSlug: string,
  ): ConnectorServerFirewallExecutionMetadata | null;
}

export interface ConnectorServerFirewallCatalog extends ConnectorServerFirewallSelection {
  readonly connectorSlugs: readonly ConnectorSlug[];
  getFixedHostOwner(host: string): ConnectorServerFirewallHostOwner | null;
}

/** Server firewall facts never need skills, auth methods, or display copy. */
type ConnectorServerFirewallSource = Pick<
  ConnectorCatalogArtifactConnector,
  "slug" | "label" | "mcp" | "firewall"
>;

interface AcceptedConnectorServerFirewallEntry {
  readonly connector: ConnectorServerFirewallSource;
  readonly runtimeMethods: () => readonly ConnectorAuthMethodRuntimeConfig[];
  readonly catalogDerivations:
    Map<ConnectorSlug, ConnectorFirewallDerivations> | undefined;
  readonly shareExecutionMetadata: boolean;
  firewall: AcceptedServerFirewall | undefined;
  routing: ConnectorCatalogFirewallRouting | undefined;
  permissionIndex: ConnectorServerFirewallPermissionIndex | undefined;
  executionMetadata: ConnectorServerFirewallExecutionMetadata | undefined;
  routingIndexMetadata: ConnectorServerFirewallRoutingIndexMetadata | undefined;
  routingMetadata: ConnectorServerFirewallRoutingMetadata | undefined;
}

interface ConnectorFirewallDerivations {
  permissionIndex?: ConnectorServerFirewallPermissionIndex;
  executionMetadata?: ConnectorServerFirewallExecutionMetadata;
}

const catalogFirewallDerivationCache = singleton(
  (): {
    key: string | undefined;
    derivations: Map<ConnectorSlug, ConnectorFirewallDerivations>;
  } => {
    return { key: undefined, derivations: new Map() };
  },
);

function firewallDerivationsForCatalog(
  identity: ExternalCatalogIdentity,
): Map<ConnectorSlug, ConnectorFirewallDerivations> {
  const key = JSON.stringify([
    identity.sourceId,
    identity.schemaVersion,
    identity.catalogDigest,
    identity.capabilityDigest,
  ]);
  const cache = catalogFirewallDerivationCache();
  if (cache.key !== key) {
    cache.key = key;
    // In-flight selections retain their captured generation.
    cache.derivations = new Map();
  }
  return cache.derivations;
}

export interface FirewallRoutingRouteMetadata {
  readonly permissionName: string;
  readonly rule: string;
}

interface FirewallRoutingIndexApiMetadata {
  readonly base: string;
}

interface FirewallRoutingApiMetadata {
  readonly base: string;
  readonly usesAwsSigv4: boolean;
  readonly environmentNames: readonly string[];
  readonly routes: readonly FirewallRoutingRouteMetadata[];
}

function compareStrings(left: string, right: string): number {
  return left < right ? -1 : left > right ? 1 : 0;
}

function sortedStringRecord(
  entries: Iterable<readonly [string, string]>,
): Readonly<Record<string, string>> {
  return Object.fromEntries(
    [...entries].sort(([left], [right]) => {
      return compareStrings(left, right);
    }),
  );
}

function choosePermissionDefault(
  policies: Readonly<Record<string, FirewallPolicyValue>>,
): FirewallPolicyValue {
  const counts = new Map<FirewallPolicyValue, number>(
    POLICY_VALUES.map((value) => {
      return [value, 0];
    }),
  );
  for (const value of Object.values(policies)) {
    counts.set(value, (counts.get(value) ?? 0) + 1);
  }
  return POLICY_VALUES.reduce<FirewallPolicyValue>((best, candidate) => {
    return (counts.get(candidate) ?? 0) > (counts.get(best) ?? 0)
      ? candidate
      : best;
  }, "allow");
}

function compactDefaultPolicy(args: {
  readonly policies: Readonly<Record<string, FirewallPolicyValue>>;
  readonly defaultUnknownPolicy: FirewallPolicyValue;
}): FirewallPermissionPolicyDefaultMetadata {
  const permissionDefault = choosePermissionDefault(args.policies);
  const permissionOverrides: Partial<
    Record<FirewallPolicyValue, readonly string[]>
  > = {};
  for (const value of POLICY_VALUES) {
    if (value === permissionDefault) {
      continue;
    }
    const permissions = Object.entries(args.policies)
      .filter(([, policy]) => {
        return policy === value;
      })
      .map(([permission]) => {
        return permission;
      })
      .sort(compareStrings);
    if (permissions.length > 0) {
      permissionOverrides[value] = permissions;
    }
  }
  return {
    permissionDefault,
    ...(Object.keys(permissionOverrides).length > 0
      ? { permissionOverrides }
      : {}),
    unknownPolicy: args.defaultUnknownPolicy,
  };
}

function acceptedPermissionIndex(
  firewall: AcceptedServerFirewall,
): ConnectorServerFirewallPermissionIndex {
  const derivedPermissions = deriveConnectorCatalogFirewallPermissions(
    firewall.firewall.apis,
  );
  const allowed = firewall.defaultAllowed
    ? new Set<string>(firewall.defaultAllowed)
    : null;
  const permissionNames: string[] = [];
  const defaultPermissionPolicies: Record<string, FirewallPolicyValue> = {};
  const permissionDescriptions = new Map<string, string>();
  for (const permission of derivedPermissions) {
    if (permission.name === UNKNOWN_PERMISSION_GRANT) {
      continue;
    }
    permissionNames.push(permission.name);
    defaultPermissionPolicies[permission.name] =
      allowed === null || allowed.has(permission.name) ? "allow" : "deny";
    if (permission.description !== undefined) {
      permissionDescriptions.set(permission.name, permission.description);
    }
  }
  const permissionNameSet = new Set(permissionNames);
  const defaultUnknownPolicy = firewall.defaultUnknownPolicy;
  let cachedDefaultPolicy: FirewallPermissionPolicyDefaultMetadata | undefined;
  return {
    connectorSlug: firewall.connectorSlug,
    label: firewall.label,
    permissionNames: permissionNameSet,
    permissionDescriptions,
    defaultPermissionPolicies,
    defaultUnknownPolicy,
    get defaultPolicy(): FirewallPermissionPolicyDefaultMetadata {
      cachedDefaultPolicy ??= compactDefaultPolicy({
        policies: defaultPermissionPolicies,
        defaultUnknownPolicy,
      });
      return cachedDefaultPolicy;
    },
    hasPermission: (name) => {
      return permissionNameSet.has(name);
    },
    permissionDescription: (name) => {
      return permissionDescriptions.get(name) ?? null;
    },
  };
}

function runtimeBindingEntries(
  methods: readonly ConnectorAuthMethodRuntimeConfig[],
): readonly ConnectorRuntimeBindingEntry[] {
  return methods.flatMap((method) => {
    return connectorAuthMethodRuntimeMetadata(method).runtimeBindings;
  });
}

function expandedAcceptedPlaceholders(args: {
  readonly firewall: AcceptedServerFirewall["firewall"];
  readonly methods: readonly ConnectorAuthMethodRuntimeConfig[];
}): Readonly<Record<string, string>> {
  const expanded: Record<string, string> = {
    ...args.firewall.placeholders,
  };
  const bindings = runtimeBindingEntries(args.methods);
  for (const [name, value] of Object.entries(
    args.firewall.placeholders ?? {},
  )) {
    const bindingValueRefs = bindings
      .filter((binding) => {
        return binding.envName === name;
      })
      .map((binding) => {
        return binding.valueRef;
      });
    for (const valueRef of bindingValueRefs) {
      if (!valueRef.startsWith("$secrets.")) {
        continue;
      }
      const rawName = valueRef.slice("$secrets.".length);
      if (!expanded[rawName]) {
        expanded[rawName] = value;
      }
      for (const binding of bindings) {
        if (binding.valueRef === valueRef && !expanded[binding.envName]) {
          expanded[binding.envName] = value;
        }
      }
    }
    const rawValueRef = `$secrets.${name}`;
    for (const binding of bindings) {
      if (binding.valueRef === rawValueRef && !expanded[binding.envName]) {
        expanded[binding.envName] = value;
      }
    }
  }
  return expanded;
}

function acceptedPlaceholderValues(args: {
  readonly firewall: AcceptedServerFirewall["firewall"];
  readonly methods: readonly ConnectorAuthMethodRuntimeConfig[];
}): Readonly<Record<string, string>> {
  const expanded = expandedAcceptedPlaceholders(args);
  const placeholderValues: Record<string, string> = {};
  for (const name of extractSecretNamesFromApis(args.firewall.apis)) {
    placeholderValues[name] =
      expanded[name] ?? DEFAULT_FIREWALL_SECRET_PLACEHOLDER;
  }
  for (const [name, value] of Object.entries(expanded)) {
    placeholderValues[name] = value;
  }
  return sortedStringRecord(Object.entries(placeholderValues));
}

function acceptedBaseUrlTemplates(args: {
  readonly firewall: AcceptedServerFirewall;
  readonly baseUrlTemplates: readonly ConnectorServerFirewallExecutionBaseUrlTemplate[];
}): readonly ConnectorServerFirewallExecutionBaseUrlTemplate[] {
  const templates = new Map<
    string,
    ConnectorServerFirewallExecutionBaseUrlTemplate
  >();
  for (const template of args.baseUrlTemplates) {
    const existing = templates.get(template.base);
    if (
      existing &&
      !isDeepStrictEqual(existing.hostPolicy, template.hostPolicy)
    ) {
      throw new Error(
        `Accepted connector server firewall base URL host policies conflict: ${args.firewall.connectorSlug} (${template.base})`,
      );
    }
    templates.set(template.base, {
      base: template.base,
      credentialed: (existing?.credentialed ?? false) || template.credentialed,
      ...(template.hostPolicy === undefined
        ? {}
        : { hostPolicy: template.hostPolicy }),
    });
  }
  return [...templates.values()].sort((left, right) => {
    return compareStrings(left.base, right.base);
  });
}

function acceptedExecutionMetadata(
  entry: AcceptedConnectorServerFirewallEntry,
): ConnectorServerFirewallExecutionMetadata {
  const firewall = acceptedEntryFirewall(entry);
  const baseUrls =
    entry.routing ??
    deriveConnectorCatalogFirewallBaseUrls(firewall.firewall.apis);
  const placeholderValues = acceptedPlaceholderValues({
    firewall: firewall.firewall,
    methods: entry.runtimeMethods(),
  });
  return {
    connectorSlug: firewall.connectorSlug,
    billable: firewall.billable,
    baseUrlVarNames: baseUrls.baseUrlVarNames,
    baseUrlTemplates: acceptedBaseUrlTemplates({
      firewall,
      baseUrlTemplates: baseUrls.baseUrlTemplates,
    }),
    secretPlaceholderNames: Object.keys(placeholderValues),
    placeholderValues,
  };
}

function acceptedRoutingIndexMetadata(args: {
  readonly firewall: AcceptedServerFirewall;
  readonly routing: ConnectorCatalogFirewallRouting;
}): ConnectorServerFirewallRoutingIndexMetadata {
  return {
    connectorSlug: args.firewall.connectorSlug,
    label: args.firewall.label,
    apis: args.routing.apis.map((api) => {
      return { base: api.base };
    }),
  };
}

function acceptedRoutingMetadata(args: {
  readonly firewall: AcceptedServerFirewall;
  readonly routing: ConnectorCatalogFirewallRouting;
}): ConnectorServerFirewallRoutingMetadata {
  return {
    connectorSlug: args.firewall.connectorSlug,
    label: args.firewall.label,
    apis: args.routing.apis.map((api) => {
      return {
        base: api.base,
        usesAwsSigv4: api.usesAwsSigv4,
        environmentNames: api.environmentNames,
        routes: api.routes,
      };
    }),
  };
}

function acceptedEntries(args: {
  readonly connectors: readonly ConnectorServerFirewallSource[];
  readonly catalogIdentity: ExternalCatalogIdentity | undefined;
  readonly shareExecutionMetadata: boolean | undefined;
  readonly runtimeMethodsForSlug: (
    connectorSlug: ConnectorSlug,
  ) => readonly ConnectorAuthMethodRuntimeConfig[];
}): ReadonlyMap<ConnectorSlug, AcceptedConnectorServerFirewallEntry> {
  const entries = new Map<
    ConnectorSlug,
    AcceptedConnectorServerFirewallEntry
  >();
  const derivations = args.catalogIdentity
    ? firewallDerivationsForCatalog(args.catalogIdentity)
    : undefined;
  for (const connector of args.connectors) {
    if (connector.firewall.kind === "none") {
      continue;
    }
    if (entries.has(connector.slug)) {
      throw new Error(
        `Duplicate accepted connector server firewall: ${connector.slug}`,
      );
    }
    entries.set(connector.slug, {
      connector,
      catalogDerivations: derivations,
      shareExecutionMetadata: args.shareExecutionMetadata ?? false,
      runtimeMethods: () => {
        return args.runtimeMethodsForSlug(connector.slug);
      },
      firewall: undefined,
      routing: undefined,
      permissionIndex: undefined,
      executionMetadata: undefined,
      routingIndexMetadata: undefined,
      routingMetadata: undefined,
    });
  }
  return entries;
}

function acceptedEntryFirewall(
  entry: AcceptedConnectorServerFirewallEntry,
): AcceptedServerFirewall {
  if (entry.firewall !== undefined) {
    return entry.firewall;
  }
  const connector = entry.connector;
  const firewall = connectorCatalogFirewallConfig(connector);
  if (firewall === null || connector.firewall.kind === "none") {
    throw new Error(
      `Accepted connector server firewall is missing: ${connector.slug}`,
    );
  }
  const accepted = {
    connectorSlug: connector.slug,
    label: connector.label,
    billable: connector.firewall.billable,
    firewall,
    defaultAllowed: connector.firewall.defaultAllowed,
    defaultUnknownPolicy: connector.firewall.defaultUnknownPolicy,
  };
  entry.firewall = accepted;
  return accepted;
}

function acceptedEntryRouting(
  entry: AcceptedConnectorServerFirewallEntry,
): ConnectorCatalogFirewallRouting {
  if (entry.routing !== undefined) {
    return entry.routing;
  }
  const routing = deriveConnectorCatalogFirewallRouting(
    acceptedEntryFirewall(entry).firewall,
  );
  entry.routing = routing;
  return routing;
}

function sharedFirewallDerivations(
  entry: AcceptedConnectorServerFirewallEntry,
): ConnectorFirewallDerivations | undefined {
  const catalog = entry.catalogDerivations;
  if (catalog === undefined) {
    return undefined;
  }
  const slug = entry.connector.slug;
  const cached = catalog.get(slug);
  if (cached !== undefined) {
    return cached;
  }
  const derivations: ConnectorFirewallDerivations = {};
  catalog.set(slug, derivations);
  return derivations;
}

function acceptedEntryPermissionIndex(
  entry: AcceptedConnectorServerFirewallEntry,
): ConnectorServerFirewallPermissionIndex {
  if (entry.permissionIndex !== undefined) {
    return entry.permissionIndex;
  }
  const shared = sharedFirewallDerivations(entry);
  const permissionIndex =
    shared?.permissionIndex ??
    acceptedPermissionIndex(acceptedEntryFirewall(entry));
  entry.permissionIndex = permissionIndex;
  if (shared) {
    shared.permissionIndex = permissionIndex;
  }
  return permissionIndex;
}

function acceptedEntryExecutionMetadata(
  entry: AcceptedConnectorServerFirewallEntry,
): ConnectorServerFirewallExecutionMetadata {
  if (entry.executionMetadata !== undefined) {
    return entry.executionMetadata;
  }
  const shared = entry.shareExecutionMetadata
    ? sharedFirewallDerivations(entry)
    : undefined;
  const executionMetadata =
    shared?.executionMetadata ?? acceptedExecutionMetadata(entry);
  entry.executionMetadata = executionMetadata;
  if (shared) {
    shared.executionMetadata = executionMetadata;
  }
  return executionMetadata;
}

function acceptedEntryRoutingIndexMetadata(
  entry: AcceptedConnectorServerFirewallEntry,
): ConnectorServerFirewallRoutingIndexMetadata {
  if (entry.routingIndexMetadata !== undefined) {
    return entry.routingIndexMetadata;
  }
  const routingIndexMetadata = acceptedRoutingIndexMetadata({
    firewall: acceptedEntryFirewall(entry),
    routing: acceptedEntryRouting(entry),
  });
  entry.routingIndexMetadata = routingIndexMetadata;
  return routingIndexMetadata;
}

function acceptedEntryRoutingMetadata(
  entry: AcceptedConnectorServerFirewallEntry,
): ConnectorServerFirewallRoutingMetadata {
  if (entry.routingMetadata !== undefined) {
    return entry.routingMetadata;
  }
  const routingMetadata = acceptedRoutingMetadata({
    firewall: acceptedEntryFirewall(entry),
    routing: acceptedEntryRouting(entry),
  });
  entry.routingMetadata = routingMetadata;
  return routingMetadata;
}

function acceptedFixedHostOwners(
  entries: Iterable<AcceptedConnectorServerFirewallEntry>,
): ReadonlyMap<string, ConnectorServerFirewallHostOwner> {
  const owners = new Map<string, ConnectorServerFirewallHostOwner>();
  for (const entry of entries) {
    const firewall = acceptedEntryFirewall(entry);
    const routing = acceptedEntryRouting(entry);
    for (const rawHost of routing.fixedHosts) {
      const host = normalizeFirewallFixedHost(rawHost);
      if (!host) {
        throw new Error(
          `Accepted connector server firewall fixed host is invalid: ${firewall.connectorSlug}`,
        );
      }
      const existing = owners.get(host);
      if (
        existing &&
        compareStrings(existing.connectorSlug, firewall.connectorSlug) <= 0
      ) {
        continue;
      }
      owners.set(host, {
        connectorSlug: firewall.connectorSlug,
        label: firewall.label,
      });
    }
  }
  return owners;
}

export function createAcceptedConnectorServerFirewallCatalog(args: {
  readonly artifact: Pick<ConnectorCatalogArtifact, "connectors">;
  readonly runtimeMethodsForSlug: (
    connectorSlug: ConnectorSlug,
  ) => readonly ConnectorAuthMethodRuntimeConfig[];
}): ConnectorServerFirewallCatalog {
  return createAcceptedConnectorServerFirewallCatalogFromConnectors({
    connectors: args.artifact.connectors,
    runtimeMethodsForSlug: args.runtimeMethodsForSlug,
  });
}

export function createAcceptedConnectorServerFirewallCatalogFromConnectors(args: {
  readonly connectors: readonly ConnectorServerFirewallSource[];
  readonly catalogIdentity?: ExternalCatalogIdentity;
  /** Requires every capability-compatible executable method for each entry. */
  readonly shareExecutionMetadata?: boolean;
  readonly runtimeMethodsForSlug: (
    connectorSlug: ConnectorSlug,
  ) => readonly ConnectorAuthMethodRuntimeConfig[];
}): ConnectorServerFirewallCatalog {
  const entries = acceptedEntries({
    connectors: args.connectors,
    catalogIdentity: args.catalogIdentity,
    shareExecutionMetadata: args.shareExecutionMetadata,
    runtimeMethodsForSlug: args.runtimeMethodsForSlug,
  });
  const connectorSlugs = [...entries.keys()].sort(compareStrings);
  let fixedHostOwners:
    ReadonlyMap<string, ConnectorServerFirewallHostOwner> | undefined;
  return {
    connectorSlugs,
    has: (connectorSlug) => {
      return entries.has(connectorSlug);
    },
    isMcp: (connectorSlug) => {
      return entries.get(connectorSlug)?.connector.mcp !== undefined;
    },
    getRuntimeFirewall: (connectorSlug) => {
      const entry = entries.get(connectorSlug);
      return entry
        ? projectRuntimeFirewall(acceptedEntryFirewall(entry).firewall)
        : null;
    },
    getExecutionMetadata: (connectorSlug) => {
      const entry = entries.get(connectorSlug);
      return entry ? acceptedEntryExecutionMetadata(entry) : null;
    },
    loadPermissionIndex: (connectorSlug) => {
      const entry = entries.get(connectorSlug);
      return Promise.resolve(
        entry ? acceptedEntryPermissionIndex(entry) : null,
      );
    },
    getRoutingIndexMetadata: (connectorSlug) => {
      const entry = entries.get(connectorSlug);
      return entry ? acceptedEntryRoutingIndexMetadata(entry) : null;
    },
    loadRoutingMetadata: (connectorSlug) => {
      const entry = entries.get(connectorSlug);
      return Promise.resolve(
        entry ? acceptedEntryRoutingMetadata(entry) : null,
      );
    },
    getFixedHostOwner: (host) => {
      const normalized = normalizeFirewallFixedHost(host);
      if (!normalized) {
        return null;
      }
      fixedHostOwners ??= acceptedFixedHostOwners(entries.values());
      return fixedHostOwners.get(normalized) ?? null;
    },
  };
}

export function selectConnectorServerFirewalls(args: {
  readonly catalog: ConnectorServerFirewallCatalog;
  readonly connectorSlugs: readonly ConnectorSlug[];
}): ConnectorServerFirewallSelection {
  const selectedConnectorSlugs = new Set<string>(args.connectorSlugs);
  const selectedEntryExists = (connectorSlug: string): boolean => {
    return (
      selectedConnectorSlugs.has(connectorSlug) &&
      args.catalog.has(connectorSlug)
    );
  };
  return {
    has: selectedEntryExists,
    getRuntimeFirewall: (connectorSlug) => {
      return selectedEntryExists(connectorSlug)
        ? args.catalog.getRuntimeFirewall(connectorSlug)
        : null;
    },
    isMcp: (connectorSlug) => {
      return (
        selectedEntryExists(connectorSlug) && args.catalog.isMcp(connectorSlug)
      );
    },
    getExecutionMetadata: (connectorSlug) => {
      return selectedEntryExists(connectorSlug)
        ? args.catalog.getExecutionMetadata(connectorSlug)
        : null;
    },
    loadPermissionIndex: (connectorSlug) => {
      return selectedEntryExists(connectorSlug)
        ? args.catalog.loadPermissionIndex(connectorSlug)
        : Promise.resolve(null);
    },
    getRoutingIndexMetadata: (connectorSlug) => {
      return selectedEntryExists(connectorSlug)
        ? args.catalog.getRoutingIndexMetadata(connectorSlug)
        : null;
    },
    loadRoutingMetadata: (connectorSlug) => {
      return selectedEntryExists(connectorSlug)
        ? args.catalog.loadRoutingMetadata(connectorSlug)
        : Promise.resolve(null);
    },
  };
}
