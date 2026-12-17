import { performance } from "node:perf_hooks";
import {
  connectorRuntimeTargetsSchema,
  type SecretConnectorMetadata,
} from "@okouai/api-contracts/contracts/runners";
import type { FirewallPolicies } from "@okouai/connectors/firewall-types";
import { computed } from "ccstate";
import { badRequestMessage } from "../../lib/error";
import { now } from "../../lib/time";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import type { PermissionManifest } from "./agent-run-contracts";
import type { ApiDispatchTimingCollector } from "./api-dispatch-timing.service";
import {
  compactRecord,
  type CustomConnectorRuntimeContext,
} from "./connector-runtime-preparation.service";
import { DEFAULT_FIREWALL_SECRET_PLACEHOLDER } from "./connector-server-firewall-catalog.service";
import { buildConnectorPermissionManifest } from "./permission-manifest.service";
import type { Environment } from "./run-environment";
import type {
  ConnectorEnvBindingSet,
  ConnectedAccountsError,
  StoredConnectorMaterializationSnapshot,
} from "./thread-connected-accounts.signals";
import type { ThreadContext } from "./thread-context.signals";
import type { ThreadModelError } from "./thread-model.signals";

type ConnectorRuntimeError =
  | ReturnType<typeof badRequestMessage>
  | ThreadModelError
  | ConnectedAccountsError;

function isConnectorRuntimeError(
  value: unknown,
): value is ConnectorRuntimeError {
  return typeof value === "object" && value !== null && "status" in value;
}

interface ConnectorEnvironmentSources {
  readonly permissionPolicies$: AgentRunContextSignals["permissionPolicies$"];
  readonly catalog$: AgentRunContextSignals["catalog$"];
  readonly permissionGrants$: AgentRunContextSignals["permissionGrants$"];
}

/** Authorize and derive the first accepted Connector contribution once. */
export function createConnectorAdmissionSignals(
  bootstrap: Parameters<typeof createConnectorRuntimeInputSignals>[0],
  threadContext: Parameters<typeof createConnectorRuntimeInputSignals>[1],
) {
  const inputs = createConnectorRuntimeInputSignals(bootstrap, threadContext);
  return computed(async (get) => {
    const input = await get(inputs.inputs$);
    if (isConnectorRuntimeError(input)) {
      return input;
    }
    const permissions = input.timing.measureSync(
      "api_dispatch_prepare_context_build_permission_manifest",
      "nested",
      () => {
        return buildConnectorPermissionManifest({
          storedConnectorSnapshot: input.storedConnectorSnapshot,
          permissionPolicies: input.permissionPolicies,
          customConnectorFirewalls: input.customConnectorContext.firewalls,
          customConnectorPermissionPolicies:
            input.customConnectorContext.permissionPolicies,
          customConnectorIdByFirewallName:
            input.customConnectorContext.customConnectorIdByFirewallName,
          customConnectorSourceIdByFirewallName:
            input.customConnectorContext.customConnectorSourceIdByFirewallName,
          timing: input.timing,
        });
      },
    );
    const finalizeStartedAt = performance.now();
    const captured = connectorEnvironmentFromSnapshot(input, permissions);
    const projectionMs = performance.now() - finalizeStartedAt;
    const parseStartedAt = performance.now();
    const runtimeTargets = connectorRuntimeTargetsSchema.parse(
      captured.runtimeTargets,
    );
    const parseMs = performance.now() - parseStartedAt;
    const environment = {
      ...captured,
      runtimeTargets,
    };
    const builtinTargets = environment.runtimeTargets.some((target) => {
      return target.kind === "builtin";
    });
    const networkPolicySourcesStartedAt = performance.now();
    const networkPolicyInputs = builtinTargets
      ? await (async () => {
          const [catalog, grants] = await Promise.all([
            get(bootstrap.catalog$),
            get(bootstrap.permissionGrants$),
          ]);
          if (!catalog) {
            throw new Error(
              "Accepted builtin targets require a scoped catalog",
            );
          }
          return { catalog: catalog.serverFirewalls, grants };
        })()
      : null;
    const finalizedAt = performance.now();
    input.timing.recordDuration(
      "api_dispatch_prepare_context_finalize_connector_environment",
      "nested",
      finalizedAt - finalizeStartedAt,
      now(),
      {
        connector_environment_projection_ms: projectionMs,
        connector_runtime_targets_parse_ms: parseMs,
        connector_network_policy_sources_ms:
          finalizedAt - networkPolicySourcesStartedAt,
      },
    );
    return { environment, networkPolicyInputs };
  });
}

function createConnectorRuntimeInputSignals(
  execution: ConnectorEnvironmentSources,
  threadContext: Pick<ThreadContext, "connectorSnapshot$" | "dispatchTiming$">,
) {
  const { connectorSnapshot$, dispatchTiming$ } = threadContext;
  const inputs$ = computed(
    async (
      get,
    ): Promise<RunPreparedConnectorInputs | ConnectorRuntimeError> => {
      const [snapshot, policies] = await Promise.all([
        get(connectorSnapshot$),
        get(execution.permissionPolicies$),
      ]);
      if (isConnectorRuntimeError(snapshot)) {
        return snapshot;
      }
      return {
        timing: get(dispatchTiming$),
        permissionPolicies: policies ?? undefined,
        ...snapshot,
      };
    },
  );
  return { inputs$ };
}

/** Pure projection of the same inputs used to authorize the manifest. */
function connectorEnvironmentFromSnapshot(
  input: RunPreparedConnectorInputs,
  manifest: PermissionManifest | undefined,
): Environment {
  const builtin = storedConnectorEnvironmentFromSnapshot(
    input.storedConnectorSnapshot,
    manifest?.environmentSecretPlaceholders,
  );
  const custom = input.customConnectorContext;
  return {
    vars: builtin.vars,
    environment: builtin.storedEnvironment,
    platformEnvironment: undefined,
    secretConnectorMap: builtin.secretConnectorMap,
    secretConnectorMetadataMap: builtin.secretConnectorMetadataMap,
    firewalls: manifest?.firewalls ?? [],
    networkPolicies: manifest?.networkPolicies ?? {},
    environmentSecretPlaceholders: builtin.environmentSecretPlaceholders,
    billableFirewalls: manifest?.billableFirewalls ?? [],
    runtimeTargets: [
      ...(manifest?.builtinRuntimeTargets ?? []),
      ...custom.targets,
    ],
    reservedSecretAliases: Object.keys(custom.reservedSecretAliases ?? {}),
  };
}

function storedConnectorPlaceholdersBySource(
  runtimeBindings: ConnectorEnvBindingSet["runtimeBindings"],
  declaredPlaceholders: Readonly<Record<string, string>> | undefined,
): ReadonlyMap<string, string> {
  const placeholders = new Map<string, string>();
  for (const { envName, source } of runtimeBindings) {
    const placeholder = declaredPlaceholders?.[envName];
    if (
      source.kind === "connector-secret" &&
      placeholder !== undefined &&
      !placeholders.has(source.name)
    ) {
      placeholders.set(source.name, placeholder);
    }
  }
  return placeholders;
}

function storedConnectorEnvironmentFromSnapshot(
  snapshot: StoredConnectorMaterializationSnapshot | null,
  declaredPlaceholders: Readonly<Record<string, string>> | undefined,
) {
  const vars: Record<string, string> = {};
  const secretConnectorMap: Record<string, string> = {};
  const secretConnectorMetadataMap: Record<string, SecretConnectorMetadata> =
    {};
  const environment: Record<string, string> = {};
  const environmentSecretPlaceholders = { ...declaredPlaceholders };

  for (const {
    account,
    vars: accountVars,
    secretNames,
    connectorSlug,
    runtimeBindings,
    mcpOnly,
  } of snapshot?.bindingSets ?? []) {
    if (mcpOnly) {
      // Resolve MCP bindings from the matched account at the firewall boundary.
      // Global aliases could otherwise collide with another connector or a
      // caller-owned sandbox secret.
      continue;
    }
    const placeholdersBySource = storedConnectorPlaceholdersBySource(
      runtimeBindings,
      declaredPlaceholders,
    );
    for (const { envName, source, optional } of runtimeBindings) {
      if (
        source.kind === "connector-secret" &&
        (!optional || secretNames.includes(source.name))
      ) {
        const placeholder =
          declaredPlaceholders?.[envName] ??
          placeholdersBySource.get(source.name) ??
          DEFAULT_FIREWALL_SECRET_PLACEHOLDER;
        environmentSecretPlaceholders[envName] = placeholder;
        environment[envName] ??= placeholder;
      } else if (source.kind === "connector-variable") {
        const value = accountVars[envName];
        if (value !== undefined) {
          vars[envName] = value;
          environment[envName] ??= value;
        }
      }
    }

    // Firewall auth templates can only reference env aliases from envBindings;
    // store the alias that points at the connector runtime secret, not the
    // backing secret name. Refreshability is resolved later from access metadata.
    for (const { envName, source } of runtimeBindings) {
      if (source.kind === "connector-secret") {
        secretConnectorMap[envName] = connectorSlug;
        secretConnectorMetadataMap[envName] = {
          sourceType: "connector",
          sourceId: account.connectorId,
        };
      } else if (source.kind === "platform-secret") {
        secretConnectorMap[envName] = connectorSlug;
        secretConnectorMetadataMap[envName] = { sourceType: "platform-secret" };
      }
    }
  }

  return {
    vars: compactRecord(vars),
    secretConnectorMap: compactRecord(secretConnectorMap),
    secretConnectorMetadataMap: compactRecord(secretConnectorMetadataMap),
    storedEnvironment: compactRecord(environment),
    environmentSecretPlaceholders: compactRecord(environmentSecretPlaceholders),
  };
}

interface RunPreparedConnectorInputs {
  readonly permissionPolicies: FirewallPolicies | undefined;
  readonly storedConnectorSnapshot: StoredConnectorMaterializationSnapshot | null;
  readonly customConnectorContext: CustomConnectorRuntimeContext;
  readonly timing: ApiDispatchTimingCollector;
}
