import type {
  StoredConnectorMaterializationSnapshot,
  ConnectorEnvBindingSet,
} from "./thread-connected-accounts.signals";
import type {
  PermissionManifest,
  ResolvedModelProviderEnvironment,
} from "./agent-run-contracts";
import type { ApiDispatchTimingCollector } from "./api-dispatch-timing.service";
import { now } from "../../lib/time";
import {
  allAllowPolicyForPermissions,
  collectPermissionNames,
  compactRecord,
  mergeRecords,
  customConnectorRuntimeFirewall,
  resolveConnectorNetworkPolicy,
  runtimeFirewall,
  type CustomConnectorFirewallConfig,
} from "./connector-runtime-preparation.service";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import {
  CLAUDE_CODE_USAGE_FIREWALL,
  getModelProviderFirewall,
} from "../../lib/model-provider-firewalls";
import {
  canonicalizeFirewallBaseUrlVarsForExecution,
  type ExecutionFirewallEntry,
  type ExecutionFirewalls,
  type ExpandedFirewallConfig,
  extractSecretNamesFromApis,
  type FirewallPolicies,
  type FirewallPolicy,
  type NetworkPolicies,
} from "@okouai/connectors/firewall-types";
import { safeSync } from "../utils";

const DEFAULT_FIREWALL_SECRET_PLACEHOLDER =
  "c0ffee5afe10ca1c0ffee5afe10ca1c0ffee5afe";

function firewallSecretPlaceholdersFromFirewalls(
  firewalls: readonly ExpandedFirewallConfig[] | undefined,
): Record<string, string> | undefined {
  if (!firewalls || firewalls.length === 0) {
    return undefined;
  }

  const placeholders: Record<string, string> = {};
  for (const firewall of firewalls) {
    const secretNames = extractSecretNamesFromApis(firewall.apis);
    for (const name of secretNames) {
      placeholders[name] = DEFAULT_FIREWALL_SECRET_PLACEHOLDER;
    }
    for (const [name, value] of Object.entries(firewall.placeholders ?? {})) {
      placeholders[name] = value;
    }
  }

  return Object.keys(placeholders).length > 0 ? placeholders : undefined;
}

const BASE_URL_VAR_PATTERN = /\$\{\{\s*vars\.([a-zA-Z_][a-zA-Z0-9_]*)\s*\}\}/g;

function builtinFirewallEntry(
  firewall: ExpandedFirewallConfig,
  vars: Record<string, string> | undefined,
): ExecutionFirewallEntry {
  const names = new Set<string>();
  for (const api of firewall.apis) {
    for (const match of api.base.matchAll(BASE_URL_VAR_PATTERN)) {
      names.add(match[1]!);
    }
  }
  if (names.size === 0) {
    return { kind: "builtin", name: firewall.name };
  }

  const baseUrlVars = canonicalizeFirewallBaseUrlVarsForExecution(
    [runtimeFirewall(firewall)],
    vars,
  );
  return { kind: "builtin", name: firewall.name, baseUrlVars };
}

function customConnectorInlineFirewallEntry(
  firewall: CustomConnectorFirewallConfig,
  customConnectorIdByFirewallName: Readonly<Record<string, string>>,
  customConnectorSourceIdByFirewallName: Readonly<Record<string, string>>,
): ExecutionFirewallEntry {
  const customConnectorId = customConnectorIdByFirewallName[firewall.name];
  if (!customConnectorId) {
    throw new Error("Missing Custom connector identity for inline firewall");
  }
  return {
    kind: "inline",
    customConnectorId,
    ...(customConnectorSourceIdByFirewallName[firewall.name] === undefined
      ? {}
      : { sourceId: customConnectorSourceIdByFirewallName[firewall.name] }),
    firewall: customConnectorRuntimeFirewall(firewall),
  };
}

function applyConnectorPolicies<T extends ExpandedFirewallConfig>(
  connectorFirewalls: readonly T[],
  policies: FirewallPolicies | undefined,
  entryForFirewall: (firewall: T) => ExecutionFirewallEntry,
  defaultPolicyForFirewall: (
    firewall: T,
    permissionNames: readonly string[],
  ) => FirewallPolicy,
): Pick<PermissionManifest, "firewalls" | "networkPolicies"> {
  const firewalls: ExecutionFirewalls = [];
  const networkPolicies: NetworkPolicies = {};

  for (const firewall of connectorFirewalls) {
    const policy = policies?.[firewall.name];
    const permissionNames = collectPermissionNames(firewall.apis);
    const defaultPolicy = defaultPolicyForFirewall(firewall, permissionNames);
    firewalls.push(entryForFirewall(firewall));

    networkPolicies[firewall.name] = resolveConnectorNetworkPolicy({
      permissionNames,
      defaultPolicy,
      policy,
    });
  }

  return { firewalls, networkPolicies };
}

export function modelProviderPermissionManifest(
  modelProvider: ResolvedModelProviderEnvironment | null,
  vars: Record<string, string> | undefined,
): PermissionManifest | undefined {
  if (!modelProvider) {
    return undefined;
  }

  const providerType = modelProvider.concreteType ?? modelProvider.type;
  const firewall = getModelProviderFirewall(providerType);
  if (!firewall) {
    return undefined;
  }

  const firewalls = [firewall];
  if (
    providerType === "claude-code-oauth-token" &&
    modelProvider.credentialOwner === "member" &&
    modelProvider.subscriptionAccountId
  ) {
    firewalls.push(CLAUDE_CODE_USAGE_FIREWALL);
  }
  const networkPolicies: NetworkPolicies = {};
  for (const entry of firewalls) {
    const permissionNames = collectPermissionNames(entry.apis);
    const denySet = new Set(entry.defaultPolicies?.deny ?? []);
    const askSet = new Set(entry.defaultPolicies?.ask ?? []);
    networkPolicies[entry.name] = {
      allow: permissionNames.filter((name) => {
        return !denySet.has(name) && !askSet.has(name);
      }),
      deny: [...denySet],
      ask: [...askSet],
      unknownPolicy: entry.defaultPolicies?.unknownPolicy ?? "allow",
    };
  }
  return {
    firewalls: firewalls.map((entry) => {
      return builtinFirewallEntry(entry, vars);
    }),
    environmentSecretPlaceholders:
      firewallSecretPlaceholdersFromFirewalls(firewalls),
    billableFirewalls: [],
    networkPolicies,
  };
}

function prepareBuiltinConnectorManifest(
  bindingSets: readonly ConnectorEnvBindingSet[],
): Omit<PermissionManifest, "networkPolicies"> {
  const firewalls: ExecutionFirewalls = [];
  const environmentSecretPlaceholders: Record<string, string> = {};
  const billableFirewalls: string[] = [];

  for (const { metadata, account, baseUrlVars, mcpOnly } of bindingSets) {
    // Identity and environment-only connectors have no firewall target.
    if (!metadata) {
      continue;
    }
    firewalls.push({
      kind: "builtin",
      name: metadata.connectorSlug,
      sourceId: account.connectorId,
      ...(baseUrlVars === undefined ? {} : { baseUrlVars }),
    });
    if (!mcpOnly) {
      Object.assign(environmentSecretPlaceholders, metadata.placeholderValues);
    }
    if (metadata.billable) {
      billableFirewalls.push(metadata.connectorSlug);
    }
  }

  return {
    firewalls,
    environmentSecretPlaceholders: compactRecord(environmentSecretPlaceholders),
    billableFirewalls,
  };
}

function builtinRuntimeTargetRegistration(
  firewall: ExecutionFirewallEntry,
): NonNullable<PermissionManifest["builtinRuntimeTargets"]>[number] {
  if (firewall.kind !== "builtin") {
    throw new Error("Builtin connector manifest contains an inline firewall");
  }
  return {
    kind: "builtin",
    connectorSlug: connectorSlugSchema.parse(firewall.name),
    ...(firewall.baseUrlVars === undefined
      ? {}
      : { baseUrlVars: { ...firewall.baseUrlVars } }),
    ...(firewall.sourceId === undefined ? {} : { sourceId: firewall.sourceId }),
  };
}

function mergePermissionManifests(args: {
  readonly connectorManifest: Omit<PermissionManifest, "networkPolicies">;
  readonly customConnectorManifest: Pick<
    PermissionManifest,
    "firewalls" | "networkPolicies"
  >;
  readonly customConnectorFirewalls: readonly ExpandedFirewallConfig[];
}): PermissionManifest | undefined {
  const builtinRuntimeTargets = args.connectorManifest.firewalls.map(
    builtinRuntimeTargetRegistration,
  );
  const firewalls = [
    ...args.connectorManifest.firewalls,
    ...args.customConnectorManifest.firewalls,
  ];

  if (firewalls.length === 0) {
    return undefined;
  }

  return {
    firewalls,
    builtinRuntimeTargets,
    environmentSecretPlaceholders: mergeRecords(
      args.connectorManifest.environmentSecretPlaceholders,
      firewallSecretPlaceholdersFromFirewalls(args.customConnectorFirewalls),
    ),
    billableFirewalls: args.connectorManifest.billableFirewalls,
    // Builtin policies are built from captured grants at Runner publication.
    networkPolicies: args.customConnectorManifest.networkPolicies,
  };
}

interface BuildPermissionManifestArgs {
  readonly storedConnectorSnapshot: StoredConnectorMaterializationSnapshot | null;
  readonly permissionPolicies: FirewallPolicies | undefined;
  readonly customConnectorFirewalls?: readonly CustomConnectorFirewallConfig[];
  readonly customConnectorPermissionPolicies?: FirewallPolicies;
  readonly customConnectorIdByFirewallName?: Readonly<Record<string, string>>;
  readonly customConnectorSourceIdByFirewallName?: Readonly<
    Record<string, string>
  >;
  readonly timing: ApiDispatchTimingCollector;
}

export function buildConnectorPermissionManifest(
  args: BuildPermissionManifestArgs,
): PermissionManifest | undefined {
  const customConnectorFirewalls = args.customConnectorFirewalls ?? [];
  const builtinTiming = args.storedConnectorSnapshot?.timing ?? {
    metadataLookupMs: 0,
    baseUrlValidationMs: 0,
  };
  const startedAt = performance.now();
  const builtinResult = safeSync(() => {
    return prepareBuiltinConnectorManifest(
      args.storedConnectorSnapshot?.bindingSets ?? [],
    );
  });
  const assemblyMs = performance.now() - startedAt;
  const totalMs =
    assemblyMs +
    builtinTiming.metadataLookupMs +
    builtinTiming.baseUrlValidationMs;
  const finishedAt = now();
  args.timing.recordDuration(
    "api_dispatch_prepare_context_select_builtin_targets",
    "nested",
    totalMs,
    finishedAt,
  );
  if ("error" in builtinResult) {
    throw builtinResult.error;
  }
  const connectorManifest = builtinResult.ok;
  args.timing.recordDuration(
    "api_dispatch_prepare_context_builtin_metadata_lookup",
    "nested",
    builtinTiming.metadataLookupMs,
    finishedAt,
  );
  args.timing.recordDuration(
    "api_dispatch_prepare_context_builtin_base_url_validation",
    "nested",
    builtinTiming.baseUrlValidationMs,
    finishedAt,
  );
  args.timing.recordDuration(
    "api_dispatch_prepare_context_builtin_target_assembly",
    "nested",
    assemblyMs,
    finishedAt,
  );

  const customConnectorManifest = args.timing.measureSync(
    "api_dispatch_prepare_context_apply_custom_permission_policies",
    "nested",
    () => {
      return applyConnectorPolicies(
        customConnectorFirewalls,
        mergeRecords(
          args.permissionPolicies,
          args.customConnectorPermissionPolicies,
        ),
        (firewall) => {
          return customConnectorInlineFirewallEntry(
            firewall,
            args.customConnectorIdByFirewallName ?? {},
            args.customConnectorSourceIdByFirewallName ?? {},
          );
        },
        (_firewall, permissionNames) => {
          return allAllowPolicyForPermissions(permissionNames);
        },
      );
    },
  );
  return args.timing.measureSync(
    "api_dispatch_prepare_context_merge_permission_manifest",
    "nested",
    () => {
      return mergePermissionManifests({
        connectorManifest,
        customConnectorManifest,
        customConnectorFirewalls,
      });
    },
  );
}
