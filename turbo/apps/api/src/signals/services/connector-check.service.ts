import type {
  ConnectorCheckPolicy,
  ConnectorCheckRequest,
  ConnectorCheckRequestBody,
  ConnectorCheckDiagnosticResult,
  ConnectorCheckTargetAwareUrlRequest,
} from "@okouai/api-contracts/contracts/connector-check";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import {
  agentRunConnectorDiagnosticRegistrationPayloadSchema,
  connectorRuntimeTargetKey,
  type ConnectorRuntimeTarget,
  type ConnectorRuntimeTargetRegistration,
} from "@okouai/api-contracts/contracts/runners";
import {
  connectorAuthMethodRuntimeMetadata,
  type ConnectorRuntimeBindingEntry,
} from "@okouai/connectors/connector-auth-method";
import {
  matchFirewallBaseAuthority,
  matchFirewallRequestDecision,
  type FirewallRequestDecisionOptions,
  type FirewallRequestDecision,
} from "@okouai/connectors/firewall-rule-matcher";
import type {
  NetworkPolicies,
  NetworkPolicy,
} from "@okouai/connectors/firewall-types";
import { getAllFeatureStates } from "@okouai/core/feature-switch";
import { agentRunConnectorDiagnosticRegistrations } from "@okouai/db/schema/agent-run-connector-diagnostic-registration";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { connectors } from "@okouai/db/runtime/connector";
import {
  connectorCatalog,
  connectorCatalogEntries,
} from "@okouai/db/runtime/connector-catalog";
import { variables } from "@okouai/db/schema/variable";
import { command } from "ccstate";
import { and, eq, inArray, isNotNull, isNull, or, sql } from "drizzle-orm";

import { db$, writeDb$ } from "../external/db";
import { pgTextDecoder } from "../../lib/db-structured-result";
import {
  buildConnectorDiagnosticBaseCandidates,
  loadConnectorDiagnosticCatalogView,
  parseConnectorDiagnosticRequest,
  publicConnectorDiagnosticBase,
  resolveConnectorDiagnosticBase,
  type ConnectorDiagnosticBaseCandidate,
  type ConnectorDiagnosticCatalogView,
  type ParsedConnectorDiagnosticRequest,
} from "./connector-diagnostic-runtime.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { workspaceMcpOnly } from "./google-workspace-access";
import {
  connectorRuntimeCatalogDetail,
  getConnectorRuntimeConnector,
  isConnectorRuntimeVisible,
  materializeConnectorRuntimeLookup,
  materializeConnectorRuntimeSnapshot,
  uniqueSortedConnectorSlugs,
  type ConnectorExecutionRuntimeSelection,
  type ConnectorRuntimeSnapshot,
  type ConnectorRuntimeMethod,
} from "./connector-catalog-runtime.service";
import { loadConnectorCatalogDiagnosticSnapshot$ } from "./connector-catalog-external-reader.service";
import {
  resolveConnectorRuntimeDiagnosticTargets$,
  type ConnectorRuntimeDiagnosticResult,
} from "./connector-runtime-sync.service";
import type {
  ConnectorServerFirewallSelection,
  FirewallRoutingRouteMetadata,
} from "./connector-server-firewall-catalog.service";
import {
  connectorCatalogSlugJoin,
  connectorCatalogSlugSourceFromRows,
  readConnectorRuntimeAuthSelection$,
  readEnvironmentRuntimeSelection$,
} from "./connector-catalog-slug-source.service";
import {
  catalogIdentityColumns,
  connectorCatalogExecutionColumns,
  currentCatalogSchema,
} from "./connector-catalog-columns";
import {
  resolveBuiltinConnectorCredentialAccess,
  type BuiltinConnectorCredentialAccess,
} from "./builtin-connector-credential-access.service";

type FeatureStates = ReturnType<typeof getAllFeatureStates>;

interface ConnectorCheckTargetIdentity {
  readonly target: ConnectorRuntimeTarget;
  readonly label: string;
  readonly visibility: "available" | "unavailable";
  readonly credentialResolution: "network-boundary" | "none";
}

interface ConnectorCheckRoutingConfig {
  readonly target: ConnectorRuntimeTarget;
  readonly label: string;
  readonly credentialResolution: "network-boundary" | "none";
  readonly candidates: readonly ConnectorDiagnosticBaseCandidate[];
  readonly hasUnresolvedDynamicBase: boolean;
  readonly networkPolicy: NetworkPolicy | null | undefined;
}

interface StoredRuntimeState {
  readonly credentialResolutionBySlug: ReadonlyMap<
    ConnectorSlug,
    "network-boundary" | "none"
  >;
  readonly baseUrlVarsBySlug: ReadonlyMap<
    ConnectorSlug,
    Readonly<Record<string, string>> | null
  >;
}

interface StoredConnectorRuntimeCandidate {
  readonly automaticAuthType: "none" | "oauth" | null;
  readonly connectorId: string;
  readonly connectorSlug: string;
  readonly authMethod: string;
  readonly storageVersion: number;
}

interface PendingStoredConnectorRuntime {
  readonly access: BuiltinConnectorCredentialAccess;
  readonly storageNameByRuntimeName: ReadonlyMap<string, string>;
}

interface StoredConnectorReadPlan {
  readonly pending: ReadonlyMap<
    ConnectorSlug,
    PendingStoredConnectorRuntime | null
  >;
  readonly credentialResolutionBySlug: StoredRuntimeState["credentialResolutionBySlug"];
}

type ConnectorCheckTargetUnavailableReason = Extract<
  ConnectorCheckDiagnosticResult,
  { readonly outcome: "target-unavailable" }
>["reason"];

interface RunDiagnosticState {
  readonly configs: readonly ConnectorCheckRoutingConfig[];
  readonly admittedTargetKeys: ReadonlySet<string>;
  readonly unavailableReasonByTargetKey: ReadonlyMap<
    string,
    ConnectorCheckTargetUnavailableReason
  >;
}

type ConnectorCheckTimeline =
  | {
      readonly kind: "stored";
      readonly state: StoredRuntimeState;
      readonly snapshot: ConnectorRuntimeSnapshot;
    }
  | Awaited<ReturnType<typeof runDiagnosticTimeline$.write>>;

interface ResolveConnectorCheckArgs {
  readonly includeRunAccount: boolean;
  readonly request: ConnectorCheckRequestBody;
  readonly orgId: string;
  readonly userId: string;
  readonly stateSource:
    | { readonly kind: "stored" }
    | { readonly kind: "run"; readonly runId: string };
}

type ResolveConnectorCheckResult =
  | {
      readonly kind: "ok";
      readonly diagnostic: ConnectorCheckDiagnosticResult;
      readonly awsContextIncomplete?: true;
    }
  | { readonly kind: "not-found" };

interface DecisionPermission {
  readonly name: string;
  readonly rules: readonly string[];
}

type DiagnosticConnectors = Pick<ConnectorRuntimeSnapshot, "connectors">;

interface ConnectorCheckCatalogContext extends DiagnosticConnectors {
  readonly featureStates: FeatureStates;
}

function isConnectorSlug(
  snapshot: ConnectorRuntimeSnapshot,
  value: string,
): value is ConnectorSlug {
  return snapshot.connectors.has(value);
}

function baseKey(value: string): string {
  return value.endsWith("/") ? value.slice(0, -1) : value;
}

function connectorCredentialResolution(
  snapshot: { readonly serverFirewalls: ConnectorServerFirewallSelection },
  connectorSlug: ConnectorSlug,
): "network-boundary" | "none" {
  return (snapshot.serverFirewalls.getExecutionMetadata(connectorSlug)
    ?.secretPlaceholderNames.length ?? 0) > 0
    ? "network-boundary"
    : "none";
}

function builtinTargetIdentity(
  connectorSlug: ConnectorSlug,
  catalogContext: ConnectorCheckCatalogContext,
  credentialResolution: ConnectorCheckTargetIdentity["credentialResolution"],
): ConnectorCheckTargetIdentity {
  const connector = getConnectorRuntimeConnector(catalogContext, connectorSlug);
  if (!connector) {
    throw new Error(`Missing connector runtime metadata: ${connectorSlug}`);
  }
  return {
    target: { kind: "builtin", connectorSlug },
    label: connector.catalogConnector.label,
    visibility: isConnectorRuntimeVisible(
      connector,
      catalogContext.featureStates,
    )
      ? "available"
      : "unavailable",
    credentialResolution,
  };
}

function targetIdentity(
  config: ConnectorCheckRoutingConfig,
  catalogContext: ConnectorCheckCatalogContext,
): ConnectorCheckTargetIdentity {
  if (config.target.kind === "builtin") {
    return builtinTargetIdentity(
      config.target.connectorSlug,
      catalogContext,
      config.credentialResolution,
    );
  }
  return {
    target: config.target,
    label: config.label,
    visibility: "available",
    credentialResolution: config.credentialResolution,
  };
}

function pendingStoredConnectorRuntimes(
  rows: readonly StoredConnectorRuntimeCandidate[],
  args: {
    readonly orgId: string;
    readonly userId: string;
    readonly snapshot: ConnectorRuntimeSnapshot;
  },
): ReadonlyMap<ConnectorSlug, PendingStoredConnectorRuntime | null> {
  const pending = new Map<
    ConnectorSlug,
    PendingStoredConnectorRuntime | null
  >();

  for (const row of rows) {
    if (pending.has(row.connectorSlug)) {
      throw new Error(
        `Duplicate stored connector state for ${row.connectorSlug}`,
      );
    }
    const accessResult = resolveBuiltinConnectorCredentialAccess({
      snapshot: args.snapshot,
      stored: {
        authMethodId: row.authMethod,
        automaticAuthType: row.automaticAuthType,
        connectorId: row.connectorId,
        connectorSlug: row.connectorSlug,
        orgId: args.orgId,
        storageVersion: row.storageVersion,
        userId: args.userId,
      },
    });
    if (!isConnectorSlug(args.snapshot, row.connectorSlug)) {
      continue;
    }
    if (accessResult.kind !== "ok") {
      pending.set(row.connectorSlug, null);
      continue;
    }
    const { access } = accessResult;
    const storageNameByRuntimeName = storedBaseUrlVariableBindings(
      args.snapshot,
      access.runtimeMethod,
    );
    if (storageNameByRuntimeName !== null) {
      const declaredNames = new Set(
        access.runtimeMethod.method.storage.variables,
      );
      for (const name of storageNameByRuntimeName.values()) {
        if (!declaredNames.has(name)) {
          throw new Error(
            "Connector variable is not declared by the selected auth method",
          );
        }
      }
    }
    pending.set(
      row.connectorSlug,
      storageNameByRuntimeName === null
        ? null
        : { access, storageNameByRuntimeName },
    );
  }

  return pending;
}

function storedBaseUrlVariableBindings(
  snapshot: ConnectorRuntimeSnapshot,
  runtimeMethod: ConnectorRuntimeMethod,
): ReadonlyMap<string, string> | null {
  const requiredNameSet = new Set(
    snapshot.serverFirewalls.getExecutionMetadata(runtimeMethod.connectorSlug)
      ?.baseUrlVarNames ?? [],
  );
  const storageNameByRuntimeName = new Map<string, string>();
  if (requiredNameSet.size === 0) {
    return storageNameByRuntimeName;
  }
  for (const binding of connectorAuthMethodRuntimeMetadata(runtimeMethod.method)
    .runtimeBindings) {
    if (
      requiredNameSet.has(binding.envName) &&
      binding.source.kind === "connector-variable"
    ) {
      storageNameByRuntimeName.set(binding.envName, binding.source.name);
    }
  }
  return storageNameByRuntimeName.size === requiredNameSet.size
    ? storageNameByRuntimeName
    : null;
}

function storedConnectorReadQuery(args: {
  readonly orgId: string;
  readonly userId: string;
  readonly snapshot: ConnectorRuntimeSnapshot;
}) {
  const variableConditions = [...args.snapshot.connectors.values()].flatMap(
    (connector) => {
      return connector.catalogConnector.authMethods.flatMap((catalogMethod) => {
        const runtimeMethod = connector.methods.get(catalogMethod.id);
        if (runtimeMethod?.executable !== true) {
          return [];
        }
        const bindings = storedBaseUrlVariableBindings(
          args.snapshot,
          runtimeMethod,
        );
        if (bindings === null || bindings.size === 0) {
          return [];
        }
        const names = [...new Set(bindings.values())].filter((name) => {
          return runtimeMethod.method.storage.variables.includes(name);
        });
        if (names.length === 0) {
          return [];
        }
        return [
          and(
            eq(connectors.connectorSlug, connector.connectorSlug),
            eq(connectors.authMethod, catalogMethod.id),
            // Credential reads require the runtime storage version even when
            // a no-auth grant can resolve an older stored connection.
            eq(connectors.storageVersion, runtimeMethod.method.storage.version),
            inArray(variables.name, names),
          ),
        ];
      });
    },
  );
  return {
    projection: {
      connector: {
        connectorId: connectors.id,
        connectorSlug: sql`${connectors.connectorSlug}`
          .mapWith(pgTextDecoder)
          .as("connector_slug"),
        authMethod: connectors.authMethod,
        automaticAuthType: connectors.automaticAuthType,
        storageVersion: connectors.storageVersion,
      },
      variable: {
        id: variables.id,
        name: variables.name,
        value: variables.value,
      },
    },
    condition: and(
      eq(connectors.orgId, args.orgId),
      eq(connectors.userId, args.userId),
      isNotNull(connectors.connectorSlug),
      eq(connectors.isDefault, true),
    ),
    variableCondition: and(
      eq(variables.orgId, args.orgId),
      eq(variables.userId, args.userId),
      eq(variables.type, "connector"),
      eq(variables.connectorId, connectors.id),
      variableConditions.length === 0
        ? isNull(variables.id)
        : or(...variableConditions),
    ),
  };
}

function storedConnectorReadPlan(
  rows: readonly StoredConnectorRuntimeCandidate[],
  pending: StoredConnectorReadPlan["pending"],
): StoredConnectorReadPlan {
  const credentialResolutionBySlug = new Map<
    ConnectorSlug,
    "network-boundary" | "none"
  >();
  for (const row of rows) {
    const runtime = pending.get(row.connectorSlug);
    if (
      runtime?.access.runtimeMethod.method.grant.kind === "automatic" &&
      row.automaticAuthType !== null
    ) {
      credentialResolutionBySlug.set(
        row.connectorSlug,
        row.automaticAuthType === "oauth" ? "network-boundary" : "none",
      );
    }
  }
  return { pending, credentialResolutionBySlug };
}

function storedRuntimeStateFromRows(
  plan: StoredConnectorReadPlan,
  rows: readonly { readonly name: string; readonly value: string }[],
): StoredRuntimeState {
  const valueByStorageName = new Map(
    rows.map((row) => {
      return [row.name, row.value] as const;
    }),
  );
  const baseUrlVarsBySlug = new Map<
    ConnectorSlug,
    Readonly<Record<string, string>> | null
  >();
  for (const [connectorSlug, pendingState] of plan.pending) {
    if (pendingState === null) {
      baseUrlVarsBySlug.set(connectorSlug, null);
      continue;
    }
    const values: Record<string, string> = {};
    let complete = true;
    for (const [
      runtimeName,
      storageName,
    ] of pendingState.storageNameByRuntimeName) {
      const value = valueByStorageName.get(storageName);
      if (!value) {
        complete = false;
        break;
      }
      values[runtimeName] = value;
    }
    baseUrlVarsBySlug.set(connectorSlug, complete ? values : null);
  }
  return {
    baseUrlVarsBySlug,
    credentialResolutionBySlug: plan.credentialResolutionBySlug,
  };
}

function routesToDecisionPermissions(
  routes: readonly FirewallRoutingRouteMetadata[],
): DecisionPermission[] {
  const rulesByPermission = new Map<string, string[]>();
  for (const route of routes) {
    const rules = rulesByPermission.get(route.permissionName);
    if (rules) {
      rules.push(route.rule);
    } else {
      rulesByPermission.set(route.permissionName, [route.rule]);
    }
  }
  return [...rulesByPermission].map(([name, rules]) => {
    return { name, rules };
  });
}

function configsToDecisionFirewalls(
  configs: readonly ConnectorCheckRoutingConfig[],
) {
  return configs.map((config) => {
    return {
      name: connectorRuntimeTargetKey(config.target),
      apis: config.candidates.map((candidate) => {
        return {
          base: candidate.decisionBase,
          auth: {},
          awsSigv4Capability: candidate.usesAwsSigv4,
          permissions: routesToDecisionPermissions(candidate.routes),
        };
      }),
    };
  });
}

function configFromCatalogView(
  view: ConnectorDiagnosticCatalogView,
  baseUrlVars: Readonly<Record<string, string>> | null,
  allowStructuralDynamic: boolean,
  networkPolicy?: NetworkPolicy | null,
  credentialResolution?: "network-boundary" | "none",
): ConnectorCheckRoutingConfig {
  const result = buildConnectorDiagnosticBaseCandidates(view, baseUrlVars, {
    allowStructuralDynamic,
  });
  return {
    target: { kind: "builtin", connectorSlug: view.connectorSlug },
    label: view.label,
    credentialResolution:
      credentialResolution ??
      (view.executionMetadata.secretPlaceholderNames.length > 0
        ? "network-boundary"
        : "none"),
    candidates: result.candidates,
    hasUnresolvedDynamicBase: result.hasUnresolvedDynamicBase,
    networkPolicy,
  };
}

function configFromCustomRuntime(
  runtime: Extract<
    ConnectorRuntimeDiagnosticResult,
    {
      readonly target: { readonly kind: "custom" };
      readonly state: "available";
    }
  >,
): ConnectorCheckRoutingConfig {
  return {
    target: runtime.target,
    label: runtime.label,
    credentialResolution: runtime.credentialResolution,
    candidates: runtime.apis.map((api) => {
      return {
        decisionBase: api.base,
        displayBase: baseKey(api.base),
        usesAwsSigv4: api.usesAwsSigv4,
        routes: api.permissions.flatMap((permission) => {
          return permission.rules.map((rule) => {
            return { permissionName: permission.name, rule };
          });
        }),
        environmentNames: null,
      };
    }),
    hasUnresolvedDynamicBase: false,
    networkPolicy: runtime.networkPolicy,
  };
}

interface RunDiagnosticRegistration {
  readonly runId: string;
  readonly targets: readonly ConnectorRuntimeTargetRegistration[];
}

type LoadRunDiagnosticRegistrationResult =
  | {
      readonly kind: "available";
      readonly registration: RunDiagnosticRegistration;
    }
  | { readonly kind: "missing" }
  | { readonly kind: "not-found" };

const readRunDiagnosticRegistration$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly userId: string;
      readonly orgId: string;
    },
  ): Promise<LoadRunDiagnosticRegistrationResult> => {
    const db = get(db$);
    const [row] = await db
      .select({
        registrationRunId: agentRunConnectorDiagnosticRegistrations.runId,
        payload: agentRunConnectorDiagnosticRegistrations.payload,
      })
      .from(activeAgentRuns)
      .leftJoin(
        agentRunConnectorDiagnosticRegistrations,
        eq(
          agentRunConnectorDiagnosticRegistrations.runId,
          activeAgentRuns.runId,
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.userId, args.userId),
          eq(activeAgentRuns.orgId, args.orgId),
          inArray(activeAgentRuns.status, ["pending", "running"]),
        ),
      )
      .limit(1);
    if (!row) {
      return { kind: "not-found" };
    }
    if (row.registrationRunId === null) {
      return { kind: "missing" };
    }
    const payload = agentRunConnectorDiagnosticRegistrationPayloadSchema.parse(
      row.payload,
    );
    return {
      kind: "available",
      registration: {
        runId: args.runId,
        targets: payload.targets,
      },
    };
  },
);

function targetAwareUrlRequest(
  request: ConnectorCheckRequestBody,
): request is ConnectorCheckTargetAwareUrlRequest {
  return (
    request.mode === "url" &&
    ("includeCustomConnectors" in request || "target" in request)
  );
}

const runUrlCandidates$ = command(
  async (
    { get },
    registration: RunDiagnosticRegistration,
    request: Extract<ConnectorCheckRequestBody, { readonly mode: "url" }>,
    url: string,
    signal: AbortSignal,
  ) => {
    const requested = requestedUrlTarget(request);
    const requestedSlug =
      requested?.kind === "builtin" ? requested.connectorSlug : undefined;
    const includeCustom =
      targetAwareUrlRequest(request) &&
      (request.includeCustomConnectors === true ||
        requested?.kind === "custom");
    const slugs = registration.targets.flatMap((target) => {
      return target.kind === "builtin" ? [target.connectorSlug] : [];
    });
    if (slugs.length === 0) {
      return {
        targets: includeCustom ? registration.targets : [],
        snapshot: undefined,
      };
    }

    const rows = await get(db$)
      .select({
        current: catalogIdentityColumns,
        entry: connectorCatalogExecutionColumns,
      })
      .from(connectorCatalog)
      .leftJoin(connectorCatalogEntries, connectorCatalogSlugJoin(slugs))
      .where(currentCatalogSchema);
    signal.throwIfAborted();
    // Live account values can move a template to another host. Keep every
    // possible owner and the explicit target for mismatch and availability.
    const candidates = rows.flatMap(({ entry }) => {
      if (!entry) {
        return [];
      }
      const matches =
        entry.firewall.kind === "http" &&
        entry.firewall.config.apis.some(({ base }) => {
          return base.includes("${{") || matchFirewallBaseAuthority(url, base);
        });
      return entry.slug === requestedSlug || matches ? [entry.slug] : [];
    });
    const source = connectorCatalogSlugSourceFromRows(rows, candidates);
    const snapshot = {
      ...materializeConnectorRuntimeLookup({
        catalogIdentity: source.identity,
        connectors: source.connectors,
        catalogDetailForConnector: connectorRuntimeCatalogDetail,
        filteredMethodKeys: source.filteredMethodKeys,
        runtimeConnectorSlugs: uniqueSortedConnectorSlugs(candidates),
        metadataConnectorSlugs: [],
      }),
      catalogIdentity: source.identity,
    };
    const targets = registration.targets.filter((target) => {
      return target.kind === "custom"
        ? includeCustom
        : target.connectorSlug === requestedSlug ||
            snapshot.connectors.has(target.connectorSlug);
    });
    return { targets, snapshot };
  },
);

function unavailableRuntimeReason(
  runtime: Exclude<
    ConnectorRuntimeDiagnosticResult,
    { readonly state: "available" }
  >,
): ConnectorCheckTargetUnavailableReason {
  return runtime.reason;
}

function isBuiltinDiagnosticRuntime(
  runtime: ConnectorRuntimeDiagnosticResult,
): runtime is Extract<
  ConnectorRuntimeDiagnosticResult,
  { readonly target: { readonly kind: "builtin" } }
> {
  return runtime.target.kind === "builtin";
}

function isCustomAvailableDiagnosticRuntime(
  runtime: ConnectorRuntimeDiagnosticResult,
): runtime is Extract<
  ConnectorRuntimeDiagnosticResult,
  { readonly label: string }
> {
  return "label" in runtime;
}

async function loadRunDiagnosticState(args: {
  readonly mode: ConnectorCheckRequestBody["mode"];
  readonly scope: RunDiagnosticRegistration;
  readonly targets: readonly ConnectorRuntimeTargetRegistration[];
  readonly runtimes: readonly ConnectorRuntimeDiagnosticResult[];
  readonly serverFirewalls: ConnectorServerFirewallSelection | undefined;
}): Promise<RunDiagnosticState> {
  const { targets, runtimes } = args;
  const runtimeByTargetKey = new Map(
    runtimes.map((runtime) => {
      return [connectorRuntimeTargetKey(runtime.target), runtime] as const;
    }),
  );

  const configs: ConnectorCheckRoutingConfig[] = [];
  const unavailableReasonByTargetKey = new Map<
    string,
    ConnectorCheckTargetUnavailableReason
  >();
  for (const registration of targets) {
    const key = connectorRuntimeTargetKey(registration);
    const runtime = runtimeByTargetKey.get(key);
    if (!runtime) {
      throw new Error(`Missing connector runtime diagnostic result: ${key}`);
    }
    if (isCustomAvailableDiagnosticRuntime(runtime)) {
      configs.push(configFromCustomRuntime(runtime));
      continue;
    }
    if (
      !isBuiltinDiagnosticRuntime(runtime) ||
      (args.mode === "url" && runtime.state === "absent")
    ) {
      unavailableReasonByTargetKey.set(key, unavailableRuntimeReason(runtime));
      continue;
    }
    const connectorSlug = runtime.target.connectorSlug;
    const view = args.serverFirewalls
      ? await loadConnectorDiagnosticCatalogView(
          args.serverFirewalls,
          connectorSlug,
        )
      : null;
    if (!view) {
      unavailableReasonByTargetKey.set(key, "connector-unavailable");
      continue;
    }
    const networkPolicy =
      runtime.state === "available" ? runtime.networkPolicy : null;
    if (runtime.state !== "available") {
      unavailableReasonByTargetKey.set(key, unavailableRuntimeReason(runtime));
    }
    configs.push(
      configFromCatalogView(
        view,
        registration.kind === "builtin"
          ? runtime.state === "available" && runtime.baseUrlVars !== undefined
            ? runtime.baseUrlVars
            : (registration.baseUrlVars ?? null)
          : null,
        false,
        networkPolicy,
        runtime.state === "available"
          ? runtime.credentialResolution
          : undefined,
      ),
    );
  }
  return {
    configs,
    admittedTargetKeys: new Set(
      args.scope.targets.map((target) => {
        return connectorRuntimeTargetKey(target);
      }),
    ),
    unavailableReasonByTargetKey,
  };
}

async function catalogConfig(
  connectorSlug: ConnectorSlug,
  state: StoredRuntimeState,
  snapshot: ConnectorRuntimeSnapshot,
): Promise<ConnectorCheckRoutingConfig | null> {
  const view = await loadConnectorDiagnosticCatalogView(
    snapshot.serverFirewalls,
    connectorSlug,
  );
  if (!view) {
    return null;
  }
  return configFromCatalogView(
    view,
    state.baseUrlVarsBySlug.get(connectorSlug) ?? null,
    true,
    undefined,
    state.credentialResolutionBySlug.get(connectorSlug),
  );
}

async function loadGlobalCatalogConfigs(
  request: ParsedConnectorDiagnosticRequest,
  requestedConnectorSlug: ConnectorSlug | undefined,
  state: StoredRuntimeState,
  snapshot: ConnectorRuntimeSnapshot,
): Promise<ConnectorCheckRoutingConfig[]> {
  const candidateSlugs = new Set<ConnectorSlug>();
  const authorityUrl = new URL(request.url).origin;

  for (const connectorSlug of snapshot.serverFirewalls.connectorSlugs) {
    const metadata =
      snapshot.serverFirewalls.getRoutingIndexMetadata(connectorSlug);
    const execution =
      snapshot.serverFirewalls.getExecutionMetadata(connectorSlug);
    if (!metadata || !execution) {
      throw new Error(
        `Missing indexed connector server firewall metadata for ${connectorSlug}`,
      );
    }
    const baseUrlVars = state.baseUrlVarsBySlug.get(connectorSlug) ?? null;
    for (const api of metadata.apis) {
      const resolution = resolveConnectorDiagnosticBase(
        execution,
        api.base,
        baseUrlVars,
        { allowStructuralDynamic: true },
      );
      if (!resolution.candidate) {
        continue;
      }
      if (
        matchFirewallBaseAuthority(
          authorityUrl,
          resolution.candidate.decisionBase,
        )
      ) {
        candidateSlugs.add(connectorSlug);
      }
    }
  }

  if (candidateSlugs.size === 0 && requestedConnectorSlug) {
    const selected = await catalogConfig(
      requestedConnectorSlug,
      state,
      snapshot,
    );
    return selected ? [selected] : [];
  }

  const configs = await Promise.all(
    [...candidateSlugs].sort().map(async (connectorSlug) => {
      const config = await catalogConfig(connectorSlug, state, snapshot);
      if (!config) {
        throw new Error(
          `Missing indexed firewall metadata for ${connectorSlug}`,
        );
      }
      return config;
    }),
  );
  return configs;
}

function decisionOwnerNames(
  decision: FirewallRequestDecision,
): readonly string[] {
  if (decision.kind === "ambiguous") {
    return decision.candidates;
  }
  if (decision.kind === "allow" || decision.kind === "block") {
    return [decision.firewallName];
  }
  return [];
}

function awsDiagnosticDecisionOptions(
  aws: Extract<ConnectorCheckRequestBody, { readonly mode: "url" }>["aws"],
): FirewallRequestDecisionOptions {
  return {
    awsDiagnostic:
      aws === undefined
        ? {}
        : {
            context: {
              sigv4Service: aws.sigv4Service,
              ...(aws.action === undefined ? {} : { action: aws.action }),
              ...(aws.target === undefined ? {} : { target: aws.target }),
              query: aws.query ?? [],
              headerNames: aws.headerNames ?? [],
            },
          },
  };
}

function environmentNamesForWinningCandidates(
  config: ConnectorCheckRoutingConfig,
  request: ParsedConnectorDiagnosticRequest,
  aws: Extract<ConnectorCheckRequestBody, { readonly mode: "url" }>["aws"],
): readonly string[] | null {
  const candidateByOwner = new Map<string, ConnectorDiagnosticBaseCandidate>();
  const firewalls = config.candidates.map((candidate, index) => {
    const name = `diagnostic-api-${index}`;
    candidateByOwner.set(name, candidate);
    return {
      name,
      apis: [
        {
          base: candidate.decisionBase,
          auth: {},
          awsSigv4Capability: candidate.usesAwsSigv4,
          permissions: routesToDecisionPermissions(candidate.routes),
        },
      ],
    };
  });
  const decision = matchFirewallRequestDecision(
    firewalls,
    request.method,
    request.url,
    undefined,
    { status: "absent" },
    awsDiagnosticDecisionOptions(aws),
  );
  const names = new Set<string>();
  let found = false;
  for (const owner of decisionOwnerNames(decision)) {
    const candidate = candidateByOwner.get(owner);
    if (!candidate) {
      continue;
    }
    found = true;
    if (candidate.environmentNames === null) {
      return null;
    }
    for (const name of candidate.environmentNames) {
      names.add(name);
    }
  }
  return found ? [...names].sort() : null;
}

function connectorEnvironmentBindings(
  snapshot: DiagnosticConnectors,
  connectorSlug: ConnectorSlug,
): readonly ConnectorRuntimeBindingEntry[] {
  const connector = getConnectorRuntimeConnector(snapshot, connectorSlug);
  if (!connector) {
    return [];
  }
  return [...connector.methods.values()]
    .filter((runtimeMethod) => {
      return runtimeMethod.executable;
    })
    .flatMap((runtimeMethod) => {
      return connectorAuthMethodRuntimeMetadata(runtimeMethod.method)
        .runtimeBindings;
    });
}

function environmentValueRefs(
  snapshot: DiagnosticConnectors,
  connectorSlug: ConnectorSlug,
  environmentName: string,
): ReadonlySet<string> {
  return new Set(
    connectorEnvironmentBindings(snapshot, connectorSlug)
      .filter((entry) => {
        return entry.envName === environmentName;
      })
      .map((entry) => {
        return entry.valueRef;
      }),
  );
}

function environmentNameSupportsRoute(
  snapshot: DiagnosticConnectors,
  connectorSlug: ConnectorSlug,
  environmentName: string,
  routeEnvironmentNames: readonly string[],
): boolean {
  const requestedRefs = environmentValueRefs(
    snapshot,
    connectorSlug,
    environmentName,
  );
  return routeEnvironmentNames.some((routeEnvironmentName) => {
    if (routeEnvironmentName === environmentName) {
      return true;
    }
    const routeRefs = environmentValueRefs(
      snapshot,
      connectorSlug,
      routeEnvironmentName,
    );
    return [...requestedRefs].some((valueRef) => {
      return routeRefs.has(valueRef);
    });
  });
}

function configuredBases(config: ConnectorCheckRoutingConfig): string[] {
  return [
    ...new Set(
      config.candidates.map((candidate) => {
        return publicConnectorDiagnosticBase(candidate.displayBase);
      }),
    ),
  ].sort();
}

function runStatus(
  timeline: Pick<ConnectorCheckTimeline, "kind">,
  config: ConnectorCheckRoutingConfig | undefined,
) {
  if (timeline.kind === "stored") {
    return { status: "not-scoped" as const };
  }
  if (!config) {
    return { status: "not-configured" as const };
  }
  return { status: "configured" as const, bases: configuredBases(config) };
}

function unavailablePolicy(
  timeline: Pick<ConnectorCheckTimeline, "kind">,
  config: ConnectorCheckRoutingConfig | undefined,
): ConnectorCheckPolicy | null {
  if (timeline.kind === "stored") {
    return { outcome: "unavailable", basis: "not-run-scoped" };
  }
  if (!config) {
    return { outcome: "unavailable", basis: "connector-not-configured" };
  }
  if (config.networkPolicy === null) {
    return { outcome: "unavailable", basis: "policies-unavailable" };
  }
  if (config.networkPolicy === undefined) {
    throw new Error("Missing run-scoped connector policy state");
  }
  return null;
}

function permissionPolicy(
  config: ConnectorCheckRoutingConfig | undefined,
  permission: string,
  timeline: Pick<ConnectorCheckTimeline, "kind">,
): ConnectorCheckPolicy {
  const unavailable = unavailablePolicy(timeline, config);
  if (unavailable) {
    return unavailable;
  }
  if (
    timeline.kind !== "run" ||
    !config ||
    config.networkPolicy === undefined
  ) {
    throw new Error("Missing resolved run policy timeline");
  }
  const policy = config.networkPolicy;
  if (policy === null) {
    throw new Error("Missing available connector policy");
  }
  if (policy.deny.includes(permission)) {
    return { outcome: "deny", basis: "deny-list" };
  }
  if (policy.ask.includes(permission)) {
    return { outcome: "ask", basis: "ask-list" };
  }
  if (policy.allow.includes(permission)) {
    return { outcome: "allow", basis: "allow-list" };
  }
  return { outcome: "allow", basis: "not-blocked" };
}

function unknownPolicy(
  config: ConnectorCheckRoutingConfig,
  timeline: ConnectorCheckTimeline,
): ConnectorCheckPolicy {
  const unavailable = unavailablePolicy(timeline, config);
  if (unavailable) {
    return unavailable;
  }
  if (timeline.kind !== "run" || config.networkPolicy === undefined) {
    throw new Error("Missing resolved run policy timeline");
  }
  const policy = config.networkPolicy;
  if (policy === null) {
    throw new Error("Missing available connector policy");
  }
  switch (policy.unknownPolicy) {
    case "allow": {
      return { outcome: "allow", basis: "unknown-policy" };
    }
    case "deny": {
      return { outcome: "deny", basis: "unknown-policy" };
    }
    case "ask": {
      return { outcome: "ask", basis: "unknown-policy" };
    }
  }
}

function decisionPermissionResult(
  config: ConnectorCheckRoutingConfig,
  decision: Exclude<
    FirewallRequestDecision,
    { readonly kind: "no_match" | "ambiguous" | "invalid_input" }
  >,
  timeline: ConnectorCheckTimeline,
) {
  if (decision.kind === "allow") {
    if (decision.permission === undefined) {
      return {
        kind: "unknown-endpoint" as const,
        policy: unknownPolicy(config, timeline),
      };
    }
    return {
      kind: "matched" as const,
      permissions: [
        {
          name: decision.permission,
          policy: permissionPolicy(config, decision.permission, timeline),
        },
      ],
    };
  }

  if (decision.reason === "unknown_endpoint") {
    return {
      kind: "unknown-endpoint" as const,
      policy: unknownPolicy(config, timeline),
    };
  }
  if (decision.reason !== "permission_denied") {
    throw new Error(
      `Invalid connector diagnostic decision: ${decision.reason}`,
    );
  }
  const permissions = [...new Set(decision.permissions)].sort().map((name) => {
    const policy = permissionPolicy(config, name, timeline);
    if (policy.outcome !== "deny" && policy.outcome !== "ask") {
      throw new Error(
        `Inconsistent blocked permission policy for ${connectorRuntimeTargetKey(config.target)}`,
      );
    }
    return { name, policy };
  });
  if (permissions.length === 0) {
    throw new Error(
      `Missing blocked permissions for ${connectorRuntimeTargetKey(config.target)}`,
    );
  }
  return { kind: "matched" as const, permissions };
}

function displayBaseForDecision(
  config: ConnectorCheckRoutingConfig,
  decisionBase: string,
): string {
  const candidate = config.candidates.find((entry) => {
    return baseKey(entry.decisionBase) === baseKey(decisionBase);
  });
  if (!candidate) {
    throw new Error(
      `Missing diagnostic display base for ${connectorRuntimeTargetKey(config.target)}`,
    );
  }
  return publicConnectorDiagnosticBase(candidate.displayBase);
}

function connectorSlugForEnvironmentName(
  snapshot: DiagnosticConnectors,
  environmentName: string,
): ConnectorSlug | null {
  const owners = [...snapshot.connectors.keys()].filter((connectorSlug) => {
    return connectorEnvironmentBindings(snapshot, connectorSlug).some(
      (entry) => {
        return entry.envName === environmentName;
      },
    );
  });
  const [owner, ...others] = owners;
  if (!owner) {
    return null;
  }
  if (others.length > 0) {
    throw new Error(`Ambiguous connector environment name: ${environmentName}`);
  }
  return owner;
}

function policyMap(timeline: ConnectorCheckTimeline): NetworkPolicies | null {
  if (timeline.kind === "stored") {
    return null;
  }
  return Object.fromEntries(
    timeline.state.configs.flatMap((config) => {
      return config.networkPolicy
        ? [[connectorRuntimeTargetKey(config.target), config.networkPolicy]]
        : [];
    }),
  );
}

function noMatchDiagnostic(
  requestedTarget: ConnectorRuntimeTarget | undefined,
  configs: readonly ConnectorCheckRoutingConfig[],
  timeline: ConnectorCheckTimeline,
  catalogContext: ConnectorCheckCatalogContext,
  targetAware: boolean,
): ConnectorCheckDiagnosticResult {
  const selectedConfig = requestedTarget
    ? configs.find((config) => {
        return (
          connectorRuntimeTargetKey(config.target) ===
          connectorRuntimeTargetKey(requestedTarget)
        );
      })
    : undefined;
  if (requestedTarget && selectedConfig?.hasUnresolvedDynamicBase) {
    return {
      outcome: "unresolved-dynamic-base",
      connector: targetIdentity(selectedConfig, catalogContext),
    };
  }
  if (
    targetAware &&
    requestedTarget &&
    !selectedConfig &&
    timeline.kind === "run"
  ) {
    const key = connectorRuntimeTargetKey(requestedTarget);
    return {
      outcome: "target-unavailable",
      target: requestedTarget,
      reason: timeline.state.admittedTargetKeys.has(key)
        ? (timeline.state.unavailableReasonByTargetKey.get(key) ??
          "connector-unavailable")
        : "not-admitted",
    };
  }
  return {
    outcome: "no-match",
    scope: timeline.kind === "run" ? "run" : "catalog",
  };
}

function unresolvedOwnerDiagnostic(
  decision: Extract<FirewallRequestDecision, { readonly kind: "ambiguous" }>,
  configs: readonly ConnectorCheckRoutingConfig[],
  catalogContext: ConnectorCheckCatalogContext,
): ConnectorCheckDiagnosticResult {
  const candidates = decision.candidates.map((candidate) => {
    const config = configs.find((entry) => {
      return connectorRuntimeTargetKey(entry.target) === candidate;
    });
    if (!config) {
      throw new Error(`Matched an unknown connector target: ${candidate}`);
    }
    return config;
  });
  const [soleCandidate] = candidates;
  if (
    decision.reason === "connector_intent_not_candidate" &&
    candidates.length === 1 &&
    soleCandidate
  ) {
    return {
      outcome: "connector-mismatch",
      connector: targetIdentity(soleCandidate, catalogContext),
    };
  }
  return {
    outcome: "ambiguous",
    candidates: candidates.map((config) => {
      return {
        target: config.target,
        label: config.label,
      };
    }),
  };
}

type UrlEnvironmentSelection =
  | {
      readonly kind: "selected";
      readonly environmentNames: string[] | null;
    }
  | {
      readonly kind: "diagnostic";
      readonly diagnostic: ConnectorCheckDiagnosticResult;
    };

function selectUrlEnvironmentNames(args: {
  readonly catalogContext: ConnectorCheckCatalogContext;
  readonly config: ConnectorCheckRoutingConfig;
  readonly parsed: ParsedConnectorDiagnosticRequest;
  readonly requestedEnvironmentName: string | undefined;
  readonly identity: ConnectorCheckTargetIdentity;
  readonly aws: Extract<
    ConnectorCheckRequestBody,
    { readonly mode: "url" }
  >["aws"];
}): UrlEnvironmentSelection {
  const environmentNames = environmentNamesForWinningCandidates(
    args.config,
    args.parsed,
    args.aws,
  );
  if (args.requestedEnvironmentName === undefined) {
    return {
      kind: "selected",
      environmentNames:
        environmentNames === null ? null : [...environmentNames],
    };
  }
  if (args.config.target.kind === "custom") {
    return {
      kind: "diagnostic",
      diagnostic: {
        outcome: "environment-not-owned",
        connector: args.identity,
      },
    };
  }
  const connectorSlug = args.config.target.connectorSlug;
  const owned = connectorEnvironmentBindings(
    args.catalogContext,
    connectorSlug,
  ).some((entry) => {
    return entry.envName === args.requestedEnvironmentName;
  });
  if (!owned) {
    return {
      kind: "diagnostic",
      diagnostic: {
        outcome: "environment-not-owned",
        connector: args.identity,
      },
    };
  }
  if (
    environmentNames !== null &&
    !environmentNameSupportsRoute(
      args.catalogContext,
      connectorSlug,
      args.requestedEnvironmentName,
      environmentNames,
    )
  ) {
    return {
      kind: "diagnostic",
      diagnostic: {
        outcome: "environment-not-used",
        connector: args.identity,
        environmentNames: [...environmentNames],
      },
    };
  }
  return {
    kind: "selected",
    environmentNames: [args.requestedEnvironmentName],
  };
}

interface ResolvedUrlDiagnosticArgs {
  readonly request: Extract<
    ConnectorCheckRequestBody,
    { readonly mode: "url" }
  >;
  readonly parsed: ParsedConnectorDiagnosticRequest;
  readonly decision: Exclude<
    FirewallRequestDecision,
    { readonly kind: "no_match" | "ambiguous" | "invalid_input" }
  >;
  readonly configs: readonly ConnectorCheckRoutingConfig[];
  readonly timeline: ConnectorCheckTimeline;
  readonly catalogContext: ConnectorCheckCatalogContext;
}

function resolvedUrlDiagnostic(
  args: ResolvedUrlDiagnosticArgs,
): ConnectorCheckDiagnosticResult {
  const { request, parsed, decision, configs, timeline, catalogContext } = args;
  if (decision.kind === "block" && decision.reason === "unsafe_path") {
    return { outcome: "unsafe-input", reason: "unsafe-path" };
  }
  if (
    decision.kind === "block" &&
    (decision.reason === "malformed_firewall_config" ||
      decision.reason === "malformed_network_policy")
  ) {
    throw new Error(
      `Invalid connector diagnostic decision: ${decision.reason}`,
    );
  }
  const config = configs.find((entry) => {
    return connectorRuntimeTargetKey(entry.target) === decision.firewallName;
  });
  if (!config) {
    throw new Error(
      `Missing selected connector routing config for ${decision.firewallName}`,
    );
  }
  const requestedTarget = requestedUrlTarget(request);
  if (
    requestedTarget &&
    connectorRuntimeTargetKey(config.target) !==
      connectorRuntimeTargetKey(requestedTarget)
  ) {
    return {
      outcome: "connector-mismatch",
      connector: targetIdentity(config, catalogContext),
    };
  }

  const identity = targetIdentity(config, catalogContext);
  const environmentSelection = selectUrlEnvironmentNames({
    catalogContext,
    config,
    parsed,
    requestedEnvironmentName: request.environmentName,
    identity,
    aws: request.aws,
  });
  if (environmentSelection.kind === "diagnostic") {
    return environmentSelection.diagnostic;
  }
  return {
    outcome: "resolved",
    mode: "url",
    connector: identity,
    allowedChatAccount:
      timeline.kind === "run" && identity.target.kind === "builtin"
        ? timeline.allowedChatAccount?.(identity.target.connectorSlug)
        : undefined,
    environmentNames: environmentSelection.environmentNames,
    run: runStatus(timeline, config),
    method: parsed.method,
    base: displayBaseForDecision(config, decision.base),
    relativePath: decision.relativePath,
    permission: decisionPermissionResult(config, decision, timeline),
  };
}

function requestedUrlTarget(
  request: Extract<ConnectorCheckRequestBody, { readonly mode: "url" }>,
): ConnectorRuntimeTarget | undefined {
  if (targetAwareUrlRequest(request)) {
    return request.target;
  }
  return request.connectorSlug
    ? { kind: "builtin", connectorSlug: request.connectorSlug }
    : undefined;
}

interface UrlModeResolution {
  readonly diagnostic: ConnectorCheckDiagnosticResult;
  readonly awsContextIncomplete?: true;
}

const isKnownLegacySelector$ = command(
  async (
    { get, set },
    request: Extract<ConnectorCheckRequestBody, { readonly mode: "url" }>,
    timeline: ConnectorCheckTimeline,
    signal: AbortSignal,
  ): Promise<boolean> => {
    if (targetAwareUrlRequest(request) || !request.connectorSlug) {
      return true;
    }
    const { connectorSlug } = request;
    if (timeline.snapshot?.connectors.has(connectorSlug)) {
      return true;
    }
    if (
      timeline.kind === "stored" ||
      timeline.state.admittedTargetKeys.has(
        connectorRuntimeTargetKey({ kind: "builtin", connectorSlug }),
      )
    ) {
      return false;
    }
    // A legacy selector may be outside the Run. Check only its existence
    // against the same immutable release used for routing.
    if (timeline.snapshot) {
      const [entry] = await get(db$)
        .select({ slug: connectorCatalogEntries.slug })
        .from(connectorCatalogEntries)
        .where(
          and(
            eq(
              connectorCatalogEntries.hash,
              timeline.snapshot.catalogIdentity.catalogDigest,
            ),
            eq(connectorCatalogEntries.slug, connectorSlug),
          ),
        );
      signal.throwIfAborted();
      return entry !== undefined;
    }
    // With no built-ins there is no captured release or built-in route.
    const selection = await set(
      readConnectorRuntimeAuthSelection$,
      { connectorSlugs: [connectorSlug] },
      signal,
    );
    signal.throwIfAborted();
    return selection.connectors.has(connectorSlug);
  },
);

async function resolveUrlMode(
  request: Extract<ConnectorCheckRequestBody, { readonly mode: "url" }>,
  parsed: ParsedConnectorDiagnosticRequest,
  timeline: ConnectorCheckTimeline,
  featureStates: FeatureStates,
): Promise<UrlModeResolution> {
  const catalogContext: ConnectorCheckCatalogContext = {
    connectors: timeline.snapshot?.connectors ?? new Map(),
    featureStates,
  };
  const targetAware = targetAwareUrlRequest(request);
  const requestedTarget = requestedUrlTarget(request);
  const requestedConnectorSlug =
    requestedTarget?.kind === "builtin"
      ? requestedTarget.connectorSlug
      : undefined;
  const configs =
    timeline.kind === "run"
      ? timeline.state.configs
      : await loadGlobalCatalogConfigs(
          parsed,
          requestedConnectorSlug,
          timeline.state,
          timeline.snapshot,
        );
  if (
    targetAware &&
    requestedTarget &&
    timeline.kind === "run" &&
    !configs.some((config) => {
      return (
        connectorRuntimeTargetKey(config.target) ===
        connectorRuntimeTargetKey(requestedTarget)
      );
    })
  ) {
    return {
      diagnostic: noMatchDiagnostic(
        requestedTarget,
        configs,
        timeline,
        catalogContext,
        targetAware,
      ),
    };
  }
  const decision = matchFirewallRequestDecision(
    configsToDecisionFirewalls(configs),
    parsed.method,
    parsed.url,
    policyMap(timeline),
    requestedTarget
      ? {
          status: "present",
          value: connectorRuntimeTargetKey(requestedTarget),
        }
      : { status: "absent" },
    {
      ...awsDiagnosticDecisionOptions(request.aws),
      ...(timeline.kind === "run"
        ? { ownerSelection: "intent-before-specificity" as const }
        : {}),
    },
  );

  if (decision.kind === "invalid_input") {
    return { diagnostic: { outcome: "unsafe-input", reason: "unsafe-path" } };
  }
  if (decision.kind === "no_match") {
    return {
      diagnostic: noMatchDiagnostic(
        requestedTarget,
        configs,
        timeline,
        catalogContext,
        targetAware,
      ),
    };
  }
  if (decision.kind === "ambiguous") {
    return {
      diagnostic: unresolvedOwnerDiagnostic(decision, configs, catalogContext),
    };
  }
  const diagnostic = resolvedUrlDiagnostic({
    request,
    parsed,
    decision,
    configs,
    timeline,
    catalogContext,
  });
  return {
    diagnostic,
    ...(decision.awsContextIncomplete === true &&
    diagnostic.outcome === "resolved" &&
    diagnostic.mode === "url" &&
    diagnostic.permission.kind === "unknown-endpoint"
      ? { awsContextIncomplete: true as const }
      : {}),
  };
}

/** Selectors that must resolve even when their authority does not match. */
function requestedConnectorSlugs(
  request: Extract<ConnectorCheckRequestBody, { readonly mode: "url" }>,
): readonly ConnectorSlug[] {
  const target = requestedUrlTarget(request);
  const slug =
    target?.kind === "builtin"
      ? target.connectorSlug
      : targetAwareUrlRequest(request)
        ? undefined
        : request.connectorSlug;
  return slug === undefined ? [] : [slug];
}

function parseCheckRequest(
  request: ConnectorCheckRequestBody,
): ReturnType<typeof parseConnectorDiagnosticRequest> | null {
  return request.mode === "url"
    ? parseConnectorDiagnosticRequest(request.method, request.url)
    : null;
}

function storedConnectorReadScope(
  args: Pick<ResolveConnectorCheckArgs, "orgId" | "userId">,
  snapshot: ConnectorRuntimeSnapshot,
) {
  return { orgId: args.orgId, userId: args.userId, snapshot };
}

const runDiagnosticTimeline$ = command(
  async (
    { set },
    registration: RunDiagnosticRegistration,
    args: Pick<
      ResolveConnectorCheckArgs,
      "request" | "orgId" | "userId" | "includeRunAccount"
    >,
    options: {
      readonly workspaceMcpOnly: boolean;
      readonly targets: readonly ConnectorRuntimeTargetRegistration[];
      readonly snapshot: ConnectorExecutionRuntimeSelection | undefined;
    },
    signal: AbortSignal,
  ) => {
    const { targets, snapshot } = options;
    const { runtimes, allowedChatAccount } = await set(
      resolveConnectorRuntimeDiagnosticTargets$,
      {
        scope: {
          orgId: args.orgId,
          userId: args.userId,
          runId: registration.runId,
        },
        targets,
      },
      {
        workspaceMcpOnly: options.workspaceMcpOnly,
        includeRunAccount: args.includeRunAccount,
        builtinCatalogSelection: snapshot,
      },
    );
    signal.throwIfAborted();
    const state = await loadRunDiagnosticState({
      mode: args.request.mode,
      scope: registration,
      targets,
      runtimes,
      serverFirewalls: snapshot?.serverFirewalls,
    });
    signal.throwIfAborted();
    return { kind: "run" as const, state, snapshot, allowedChatAccount };
  },
);

const resolveEnvironmentMode$ = command(
  async (
    { set },
    args: ResolveConnectorCheckArgs,
    request: Extract<ConnectorCheckRequest, { readonly mode: "environment" }>,
    registration: RunDiagnosticRegistration | undefined,
    signal: AbortSignal,
  ): Promise<ConnectorCheckDiagnosticResult> => {
    const snapshot = await set(
      readEnvironmentRuntimeSelection$,
      request.environmentName,
      signal,
    );
    const connectorSlug = connectorSlugForEnvironmentName(
      snapshot,
      request.environmentName,
    );
    if (!connectorSlug) {
      return { outcome: "unknown-environment" };
    }
    const features = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    const timeline = registration
      ? await set(
          runDiagnosticTimeline$,
          registration,
          args,
          {
            workspaceMcpOnly: workspaceMcpOnly(features),
            targets: registration.targets.filter((target) => {
              return (
                target.kind === "builtin" &&
                target.connectorSlug === connectorSlug
              );
            }),
            snapshot,
          },
          signal,
        )
      : undefined;
    const config = timeline?.state.configs[0];
    return {
      outcome: "resolved",
      mode: "environment",
      allowedChatAccount: timeline?.allowedChatAccount?.(connectorSlug),
      connector: builtinTargetIdentity(
        connectorSlug,
        {
          connectors: snapshot.connectors,
          featureStates: getAllFeatureStates(features),
        },
        connectorCredentialResolution(snapshot, connectorSlug),
      ),
      environmentName: request.environmentName,
      run: runStatus(args.stateSource, config),
      permission:
        request.permission === undefined
          ? null
          : permissionPolicy(config, request.permission, args.stateSource),
    };
  },
);

export const resolveConnectorCheck$ = command(
  async (
    { get, set },
    args: ResolveConnectorCheckArgs,
    signal: AbortSignal,
  ): Promise<ResolveConnectorCheckResult> => {
    const parsed = parseCheckRequest(args.request);
    if (parsed && "outcome" in parsed) {
      return { kind: "ok", diagnostic: parsed };
    }

    set(writeDb$);
    let runRegistration: RunDiagnosticRegistration | undefined;
    if (args.stateSource.kind === "run") {
      const registration = await set(readRunDiagnosticRegistration$, {
        runId: args.stateSource.runId,
        userId: args.userId,
        orgId: args.orgId,
      });
      signal.throwIfAborted();
      if (registration.kind === "not-found") {
        return { kind: "not-found" };
      }
      if (registration.kind === "missing") {
        return {
          kind: "ok",
          diagnostic: { outcome: "run-context-unavailable" },
        };
      }
      runRegistration = registration.registration;
    }

    if (args.request.mode === "environment") {
      const diagnostic = await set(
        resolveEnvironmentMode$,
        args,
        args.request,
        runRegistration,
        signal,
      );
      return { kind: "ok", diagnostic };
    }
    if (!parsed) {
      throw new Error("Missing parsed connector diagnostic request");
    }
    const features = await set(
      loadUserFeatureSwitchContext$,
      args.orgId,
      args.userId,
      signal,
    );
    let timeline: ConnectorCheckTimeline;
    if (runRegistration) {
      const candidates = await set(
        runUrlCandidates$,
        runRegistration,
        args.request,
        parsed.url,
        signal,
      );
      timeline = await set(
        runDiagnosticTimeline$,
        runRegistration,
        args,
        { workspaceMcpOnly: workspaceMcpOnly(features), ...candidates },
        signal,
      );
    } else {
      const snapshot = materializeConnectorRuntimeSnapshot(
        await set(
          loadConnectorCatalogDiagnosticSnapshot$,
          {
            origin: new URL(parsed.url).origin,
            connectorSlugs: requestedConnectorSlugs(args.request),
            orgId: args.orgId,
            userId: args.userId,
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      const storedScope = storedConnectorReadScope(args, snapshot);
      const query = storedConnectorReadQuery(storedScope);
      // Only stored connectors and their required variables share this
      // statement snapshot; catalog and diagnostic work remain outside it.
      const rows = await get(db$)
        .select(query.projection)
        .from(connectors)
        .leftJoin(variables, query.variableCondition)
        .where(query.condition);
      signal.throwIfAborted();
      const connectorRows = [
        ...new Map(
          rows.map((row) => {
            return [row.connector.connectorId, row.connector] as const;
          }),
        ).values(),
      ];
      const plan = storedConnectorReadPlan(
        connectorRows,
        pendingStoredConnectorRuntimes(connectorRows, storedScope),
      );
      const state = storedRuntimeStateFromRows(
        plan,
        rows.flatMap((row) => {
          return row.variable === null ? [] : [row.variable];
        }),
      );
      timeline = { kind: "stored", state, snapshot };
    }
    signal.throwIfAborted();
    const knownSelector = await set(
      isKnownLegacySelector$,
      args.request,
      timeline,
      signal,
    );
    signal.throwIfAborted();
    if (!knownSelector) {
      return { kind: "ok", diagnostic: { outcome: "unknown-connector" } };
    }
    const resolution = await resolveUrlMode(
      args.request,
      parsed,
      timeline,
      getAllFeatureStates(features),
    );
    signal.throwIfAborted();
    return { kind: "ok", ...resolution };
  },
);
