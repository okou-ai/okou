import type { PreparedExecutionContext } from "@okouai/api-contracts/contracts/runners";
import {
  runContextStorageMountSchema,
  type RunContextResponse,
  type RunContextStorageMount,
} from "@okouai/api-contracts/contracts/run-routes";
import {
  executionFirewallBuiltinEntrySchema,
  executionFirewallInlineEntrySchema,
  firewallAwsSigv4AuthSchema,
  firewallBaseHostPolicySchema,
  firewallPermissionSchema,
  type ExecutionFirewallInlineEntry,
  type ExecutionFirewalls,
  type NetworkPolicies,
} from "@okouai/connectors/firewall-types";
import {
  array,
  literal,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";

import { env } from "../../lib/env";
import { previewAutomationBypassSecret } from "../../lib/preview-automation-bypass";
import {
  piModelConfigObservation,
  type PiModelConfigObservation,
} from "../../lib/pi-model-config-observation";
import { getDatasetName, ingestToAxiom } from "../external/axiom";
import { safeSync } from "../utils";

type UnknownRecord = Record<string, unknown>;
type NetworkPolicy = NetworkPolicies[string];
type NetworkPolicyValue = "allow" | "deny" | "ask";
type RunContextFirewall = RunContextResponse["firewalls"][number];
type RunContextBuiltinFirewall = Extract<
  RunContextFirewall,
  { kind: "builtin" }
>;
type RunContextSanitizedFirewall = Extract<
  RunContextFirewall,
  { apis: unknown }
>;
type RunContextExecutionInlineFirewall = Extract<
  RunContextFirewall,
  { kind: "inline" }
>;
type RunContextFirewallApi = RunContextSanitizedFirewall["apis"][number];
type RunContextFirewallPermission = NonNullable<
  RunContextFirewallApi["permissions"]
>[number];

const RUNNER_STORAGE_MOUNTS_RECORD_TYPE = "runner-storage-mounts";

export interface RunContextValueEntry {
  readonly name: string;
  readonly value: string;
}

export interface RunContextNetworkPolicyEntry {
  readonly name: string;
  readonly policy: NetworkPolicy;
}

export interface RunContextFeatureFlagEntry {
  readonly name: string;
  readonly enabled: boolean;
}

const runContextAxiomAuthEntrySchema = object({
  name: string(),
  value: string(),
});

const runContextAxiomFirewallAuthSchema = object({
  headerEntries: array(runContextAxiomAuthEntrySchema).optional(),
  base: string().min(1).optional(),
  queryEntries: array(runContextAxiomAuthEntrySchema).optional(),
  awsSigv4: firewallAwsSigv4AuthSchema.optional(),
});

const runContextAxiomInlineFirewallSchema = object({
  kind: literal("inline"),
  name: string().min(1),
  customConnectorId: uuid().optional(),
  sourceId: uuid().optional(),
  apis: array(
    object({
      id: string().min(1).optional(),
      base: string(),
      hostPolicy: firewallBaseHostPolicySchema.optional(),
      auth: runContextAxiomFirewallAuthSchema,
      permissions: array(firewallPermissionSchema).optional(),
    }),
  ),
});

type RunContextAxiomInlineFirewall = zInfer<
  typeof runContextAxiomInlineFirewallSchema
>;
type RunContextAxiomFirewall =
  RunContextBuiltinFirewall | RunContextAxiomInlineFirewall;

// Historical snapshots may carry retired field classifications; those and
// Pi generation observations do not enter RunContextResponse.
// Actual storageMounts and cleanupPaths are emitted by the Runner directly
// as separate `recordType: "runner-storage-mounts"` records in the same dataset.
export type RunContextAxiomSnapshot = Omit<
  RunContextResponse,
  | "vars"
  | "environment"
  | "firewalls"
  | "networkPolicies"
  | "featureFlags"
  | "storageMounts"
  | "cleanupPaths"
> &
  Partial<PiModelConfigObservation> & {
    readonly _time: string;
    readonly userId: string;
    readonly cliAgentType?: string;
    readonly environmentEntries: readonly RunContextValueEntry[];
    readonly varEntries: readonly RunContextValueEntry[];
    readonly firewalls: readonly RunContextAxiomFirewall[];
    readonly networkPolicyEntries: readonly RunContextNetworkPolicyEntry[];
    readonly featureFlagEntries: readonly RunContextFeatureFlagEntry[];
  };

/** Record resolved execution input with its original owner-assignment time. */
export function recordRunContextSnapshot(args: {
  readonly runId: string;
  readonly userId: string;
  readonly prompt: string;
  readonly appendSystemPrompt: string | null;
  /** Original admitted variables, before prepared-context overrides. */
  readonly vars: Readonly<Record<string, string>>;
  readonly recordedAt: Date;
  readonly context: PreparedExecutionContext;
  readonly secretNames: readonly string[];
  readonly secretValues: readonly string[] | null;
}): void {
  // Capture, including serialization, cannot change published Run ownership.
  safeSync(() => {
    const context = args.context;
    const secrets = new Set(args.secretValues);
    const secretNames = new Set(args.secretNames);
    // API-only credentials still mask diagnostic collisions without entering
    // the Runner's startup secret-value index.
    const dataRouterToken = env("OKOU_DATA_ROUTER_URL")
      ? env("OKOU_DATA_TOKEN")
      : undefined;
    if (dataRouterToken) {
      secrets.add(dataRouterToken);
      secretNames.add("OKOU_DATA_TOKEN");
    }
    const previewBypass = previewAutomationBypassSecret();
    if (previewBypass) {
      secrets.add(previewBypass);
      secretNames.add("VERCEL_AUTOMATION_BYPASS_SECRET");
    }
    const snapshot: RunContextAxiomSnapshot = {
      _time: args.recordedAt.toISOString(),
      runId: args.runId,
      userId: args.userId,
      prompt: args.prompt,
      appendSystemPrompt: args.appendSystemPrompt,
      sessionId: context.piSessionId ?? context.nativeContinuation.sessionId,
      cliAgentType: context.cliAgentType,
      ...piModelConfigObservation(context.cliAgentType, context.piModelConfig),
      secretNames: [...secretNames],
      environmentEntries: redactedValueEntries(
        { ...context.environment, ...context.platformEnvironment },
        secrets,
      ),
      varEntries: redactedValueEntries(args.vars, secrets),
      firewalls: executionFirewallsToAxiomEntries(context.firewalls),
      networkPolicyEntries: networkPoliciesRecordToEntries(
        context.networkPolicies,
      ),
      featureFlagEntries: featureFlagsRecordToEntries(context.featureFlags),
    };
    return ingestToAxiom(getDatasetName("run-context"), [snapshot]);
  });
}

export interface NormalizedRunContextSnapshot {
  readonly runId?: string;
  readonly userId?: string;
  readonly prompt?: string;
  readonly appendSystemPrompt?: string | null;
  readonly vars: Record<string, string> | null;
  readonly sessionId: string | null;
  readonly cliAgentType: string | null;
  readonly secretNames: readonly string[];
  readonly environment: Record<string, string>;
  readonly firewalls: RunContextResponse["firewalls"];
  readonly networkPolicies: RunContextResponse["networkPolicies"];
  readonly storageMounts: RunContextStorageMount[];
  readonly cleanupPaths?: readonly string[];
  readonly featureFlags: Record<string, boolean> | null;
}

function isRecord(value: unknown): value is UnknownRecord {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function stringValue(value: unknown): string | undefined {
  return typeof value === "string" ? value : undefined;
}

function stringArrayValue(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) {
    return undefined;
  }
  const strings = value.filter((item): item is string => {
    return typeof item === "string";
  });
  return strings.length === value.length ? strings : undefined;
}

function stringRecordValue(value: unknown): Record<string, string> | undefined {
  if (!isRecord(value)) {
    return undefined;
  }
  const entries = Object.entries(value).filter(
    (entry): entry is [string, string] => {
      return typeof entry[1] === "string";
    },
  );
  if (entries.length === 0) {
    return undefined;
  }
  return Object.fromEntries(entries);
}

function networkPolicyValue(value: unknown): NetworkPolicyValue | undefined {
  return value === "allow" || value === "deny" || value === "ask"
    ? value
    : undefined;
}

function networkPolicyFromUnknown(value: unknown): NetworkPolicy | undefined {
  if (!isRecord(value)) {
    return undefined;
  }
  const unknownPolicy = networkPolicyValue(value.unknownPolicy);
  if (!unknownPolicy) {
    return undefined;
  }
  return {
    allow: stringArrayValue(value.allow) ?? [],
    deny: stringArrayValue(value.deny) ?? [],
    ask: stringArrayValue(value.ask) ?? [],
    unknownPolicy,
  };
}

function environmentFromEntries(value: unknown): Record<string, string> {
  if (!Array.isArray(value)) {
    return {};
  }
  const entries: [string, string][] = [];
  for (const item of value) {
    if (!isRecord(item)) {
      continue;
    }
    const name = stringValue(item.name);
    const entryValue = stringValue(item.value);
    if (name && entryValue !== undefined) {
      entries.push([name, entryValue]);
    }
  }
  return Object.fromEntries(entries);
}

function networkPoliciesFromEntries(
  value: unknown,
): RunContextResponse["networkPolicies"] {
  if (!Array.isArray(value)) {
    return null;
  }
  const policies: NetworkPolicies = {};
  for (const item of value) {
    if (!isRecord(item)) {
      continue;
    }
    const name = stringValue(item.name);
    const policy = networkPolicyFromUnknown(item.policy);
    if (name && policy) {
      policies[name] = policy;
    }
  }
  return Object.keys(policies).length > 0 ? policies : null;
}

function firewallPermissionFromUnknown(
  value: unknown,
): RunContextFirewallPermission | undefined {
  if (!isRecord(value)) {
    return undefined;
  }
  const name = stringValue(value.name);
  const rules = stringArrayValue(value.rules);
  if (!name || !rules) {
    return undefined;
  }
  const description = stringValue(value.description);
  return description === undefined
    ? { name, rules }
    : { name, description, rules };
}

function firewallApiFromUnknown(
  value: unknown,
): RunContextFirewallApi | undefined {
  if (!isRecord(value)) {
    return undefined;
  }
  const base = stringValue(value.base);
  if (!base) {
    return undefined;
  }
  if (!Array.isArray(value.permissions)) {
    return { base };
  }
  return {
    base,
    permissions: value.permissions.flatMap((permission) => {
      const normalized = firewallPermissionFromUnknown(permission);
      return normalized ? [normalized] : [];
    }),
  };
}

function builtinFirewallFromUnknown(
  value: UnknownRecord,
): RunContextBuiltinFirewall | undefined {
  if (value.kind !== "builtin") {
    return undefined;
  }
  const name = stringValue(value.name);
  if (!name) {
    return undefined;
  }
  const baseUrlVars = stringRecordValue(value.baseUrlVars);
  const parsedSourceId =
    executionFirewallBuiltinEntrySchema.shape.sourceId.safeParse(
      value.sourceId,
    );
  const sourceId = parsedSourceId.success ? parsedSourceId.data : undefined;
  return {
    kind: "builtin",
    name,
    ...(baseUrlVars === undefined ? {} : { baseUrlVars }),
    ...(sourceId === undefined ? {} : { sourceId }),
  };
}

function sanitizedFirewallFromUnknown(
  value: UnknownRecord,
): RunContextSanitizedFirewall | undefined {
  const name = stringValue(value.name);
  if (!name || !Array.isArray(value.apis)) {
    return undefined;
  }
  return {
    name,
    apis: value.apis.flatMap((api) => {
      const normalized = firewallApiFromUnknown(api);
      return normalized ? [normalized] : [];
    }),
  };
}

function authEntriesToRecord(
  entries: readonly zInfer<typeof runContextAxiomAuthEntrySchema>[] | undefined,
): Record<string, string> | undefined {
  return entries === undefined
    ? undefined
    : Object.fromEntries(
        entries.map((entry) => {
          return [entry.name, entry.value];
        }),
      );
}

function executionInlineFirewallFromUnknown(
  value: UnknownRecord,
): RunContextExecutionInlineFirewall | undefined {
  const parsed = runContextAxiomInlineFirewallSchema.safeParse(value);
  if (!parsed.success) {
    return undefined;
  }
  const executionEntry = {
    kind: "inline",
    ...(parsed.data.customConnectorId === undefined
      ? {}
      : { customConnectorId: parsed.data.customConnectorId }),
    ...(parsed.data.sourceId === undefined
      ? {}
      : { sourceId: parsed.data.sourceId }),
    firewall: {
      name: parsed.data.name,
      apis: parsed.data.apis.map((api) => {
        const headers = authEntriesToRecord(api.auth.headerEntries);
        const query = authEntriesToRecord(api.auth.queryEntries);
        return {
          ...(api.id === undefined ? {} : { id: api.id }),
          base: api.base,
          ...(api.hostPolicy === undefined
            ? {}
            : { hostPolicy: api.hostPolicy }),
          auth: {
            ...(headers === undefined ? {} : { headers }),
            ...(api.auth.base === undefined ? {} : { base: api.auth.base }),
            ...(query === undefined ? {} : { query }),
            ...(api.auth.awsSigv4 === undefined
              ? {}
              : { awsSigv4: api.auth.awsSigv4 }),
          },
          ...(api.permissions === undefined
            ? {}
            : { permissions: api.permissions }),
        };
      }),
    },
  };
  const normalized =
    executionFirewallInlineEntrySchema.safeParse(executionEntry);
  if (!normalized.success) {
    return undefined;
  }
  return {
    kind: "inline",
    ...normalized.data.firewall,
    ...(normalized.data.customConnectorId === undefined
      ? {}
      : { customConnectorId: normalized.data.customConnectorId }),
    ...(normalized.data.sourceId === undefined
      ? {}
      : { sourceId: normalized.data.sourceId }),
  };
}

function firewallsFromUnknown(value: unknown): RunContextResponse["firewalls"] {
  if (!Array.isArray(value)) {
    return [];
  }
  const firewalls: RunContextResponse["firewalls"] = [];
  for (const item of value) {
    if (!isRecord(item)) {
      continue;
    }
    if (item.kind === "builtin") {
      const normalized = builtinFirewallFromUnknown(item);
      if (normalized) {
        firewalls.push(normalized);
      }
      continue;
    }
    if (item.kind === "inline") {
      const normalized = executionInlineFirewallFromUnknown(item);
      if (normalized) {
        firewalls.push(normalized);
        continue;
      }
    }
    const normalized = sanitizedFirewallFromUnknown(item);
    if (normalized) {
      firewalls.push(normalized);
    }
  }
  return firewalls;
}

function storageMountsFromUnknown(value: unknown): RunContextStorageMount[] {
  if (!Array.isArray(value)) {
    return [];
  }
  return value.flatMap((item) => {
    // Axiom can pad omitted optional properties inside object arrays as null.
    const candidate =
      isRecord(item) && item.archiveBytes === null
        ? Object.fromEntries(
            Object.entries(item).filter(([key]) => {
              return key !== "archiveBytes";
            }),
          )
        : item;
    const parsed = runContextStorageMountSchema.safeParse(candidate);
    return parsed.success ? [parsed.data] : [];
  });
}

function cleanupPathsFromUnknown(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) {
    return undefined;
  }
  const paths = value.filter((item): item is string => {
    return typeof item === "string" && item.length > 0;
  });
  return paths.length > 0 ? paths : undefined;
}

function featureFlagsFromEntries(
  value: unknown,
): Record<string, boolean> | null {
  if (!Array.isArray(value)) {
    return null;
  }
  const entries: [string, boolean][] = [];
  for (const item of value) {
    if (!isRecord(item)) {
      continue;
    }
    const name = stringValue(item.name);
    if (name && typeof item.enabled === "boolean") {
      entries.push([name, item.enabled]);
    }
  }
  return entries.length > 0 ? Object.fromEntries(entries) : null;
}

function stringArrayFromUnknown(value: unknown): string[] {
  return stringArrayValue(value) ?? [];
}

function redactedValueEntries(
  values: Readonly<Record<string, string>>,
  secrets: ReadonlySet<string>,
): RunContextValueEntry[] {
  return Object.entries(values).map(([name, value]) => {
    return { name, value: secrets.has(value) ? "***" : value };
  });
}

const variableEntriesSchema = array(
  object({ name: string(), value: string() }),
);

function variablesFromEntries(value: unknown): Record<string, string> | null {
  // Missing historical capture is not the same as captured empty variables.
  const parsed = variableEntriesSchema.safeParse(value);
  return parsed.success
    ? Object.fromEntries(
        parsed.data.map(({ name, value }): [string, string] => {
          return [name, value];
        }),
      )
    : null;
}

function networkPoliciesRecordToEntries(
  networkPolicies: NetworkPolicies,
): RunContextNetworkPolicyEntry[] {
  return Object.entries(networkPolicies).map(([name, policy]) => {
    return { name, policy };
  });
}

function featureFlagsRecordToEntries(
  featureFlags: Record<string, boolean>,
): RunContextFeatureFlagEntry[] {
  return Object.entries(featureFlags).map(([name, enabled]) => {
    return { name, enabled };
  });
}

function authRecordToEntries(
  values: Record<string, string> | undefined,
): zInfer<typeof runContextAxiomAuthEntrySchema>[] | undefined {
  return values === undefined
    ? undefined
    : Object.entries(values).map(([name, value]) => {
        return { name, value };
      });
}

function inlineFirewallToAxiomEntry(
  entry: ExecutionFirewallInlineEntry,
): RunContextAxiomInlineFirewall {
  return {
    kind: "inline",
    name: entry.firewall.name,
    ...(entry.customConnectorId === undefined
      ? {}
      : { customConnectorId: entry.customConnectorId }),
    ...(entry.sourceId === undefined ? {} : { sourceId: entry.sourceId }),
    apis: entry.firewall.apis.map((api) => {
      const headerEntries = authRecordToEntries(api.auth.headers);
      const queryEntries = authRecordToEntries(api.auth.query);
      return {
        ...(api.id === undefined ? {} : { id: api.id }),
        base: api.base,
        ...(api.hostPolicy === undefined ? {} : { hostPolicy: api.hostPolicy }),
        auth: {
          ...(headerEntries === undefined ? {} : { headerEntries }),
          ...(api.auth.base === undefined ? {} : { base: api.auth.base }),
          ...(queryEntries === undefined ? {} : { queryEntries }),
          ...(api.auth.awsSigv4 === undefined
            ? {}
            : { awsSigv4: api.auth.awsSigv4 }),
        },
        ...(api.permissions === undefined
          ? {}
          : { permissions: api.permissions }),
      };
    }),
  };
}

function executionFirewallsToAxiomEntries(
  firewalls: ExecutionFirewalls,
): RunContextAxiomFirewall[] {
  return firewalls.map((entry) => {
    return entry.kind === "inline" ? inlineFirewallToAxiomEntry(entry) : entry;
  });
}

/**
 * Merge descending `_time`-ordered `run-context` Axiom rows for one Run.
 *
 * API writes the Run execution context row (`prompt`, `environment`,
 * `firewalls`, etc.); Runner writes actual resolved guest mounts in a separate
 * `recordType: "runner-storage-mounts"` row. Missing or legacy mount rows
 * degrade safely to an empty `storageMounts` list without throwing.
 */
export function normalizeRunContextSnapshots(
  rows: readonly Record<string, unknown>[],
): NormalizedRunContextSnapshot | null {
  const apiRow = rows.find((row) => {
    return typeof row.prompt === "string";
  });
  if (!apiRow) {
    return null;
  }
  const mountsRow = rows.find((row) => {
    return row.recordType === RUNNER_STORAGE_MOUNTS_RECORD_TYPE;
  });
  const storageMounts = mountsRow
    ? storageMountsFromUnknown(mountsRow.storageMounts)
    : [];
  const cleanupPaths = mountsRow
    ? cleanupPathsFromUnknown(mountsRow.cleanupPaths)
    : undefined;
  return {
    runId: stringValue(apiRow.runId),
    userId: stringValue(apiRow.userId),
    prompt: stringValue(apiRow.prompt),
    appendSystemPrompt:
      typeof apiRow.appendSystemPrompt === "string" ||
      apiRow.appendSystemPrompt === null
        ? apiRow.appendSystemPrompt
        : undefined,
    sessionId: stringValue(apiRow.sessionId) ?? null,
    cliAgentType: stringValue(apiRow.cliAgentType) ?? null,
    secretNames: stringArrayFromUnknown(apiRow.secretNames),
    vars: variablesFromEntries(apiRow.varEntries),
    environment: environmentFromEntries(apiRow.environmentEntries),
    firewalls: firewallsFromUnknown(apiRow.firewalls),
    networkPolicies: networkPoliciesFromEntries(apiRow.networkPolicyEntries),
    storageMounts,
    ...(cleanupPaths === undefined ? {} : { cleanupPaths }),
    featureFlags: featureFlagsFromEntries(apiRow.featureFlagEntries),
  };
}
