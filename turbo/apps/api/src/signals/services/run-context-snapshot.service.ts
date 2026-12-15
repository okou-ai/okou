import { setImmediate } from "node:timers/promises";
import type { PreparedExecutionContext } from "@okouai/api-contracts/contracts/runners";
import type { RunContextResponse } from "@okouai/api-contracts/contracts/run-routes";
import type {
  ExecutionFirewallInlineEntry,
  ExecutionFirewalls,
  FirewallBaseHostPolicy,
  NetworkPolicies,
} from "@okouai/connectors/firewall-types";

import { env } from "../../lib/env";
import { previewAutomationBypassSecret } from "../../lib/preview-automation-bypass";
import {
  piModelConfigObservation,
  type PiModelConfigObservation,
} from "../../lib/pi-model-config-observation";
import { waitUntil } from "../context/wait-until";
import { getDatasetName, ingestToAxiom } from "../external/axiom";
import { safeSync } from "../utils";

type NetworkPolicy = NetworkPolicies[string];
type RunContextFirewall = RunContextResponse["firewalls"][number];
type RunContextBuiltinFirewall = Extract<
  RunContextFirewall,
  { kind: "builtin" }
>;

interface RunContextValueEntry {
  readonly name: string;
  readonly value: string;
}

interface RunContextNetworkPolicyEntry {
  readonly name: string;
  readonly policy: NetworkPolicy;
}

interface RunContextFeatureFlagEntry {
  readonly name: string;
  readonly enabled: boolean;
}

interface RunContextAxiomFirewallAuth {
  readonly headerEntries?: readonly RunContextValueEntry[];
  readonly base?: string;
  readonly queryEntries?: readonly RunContextValueEntry[];
  readonly awsSigv4?: ExecutionFirewallInlineEntry["firewall"]["apis"][number]["auth"]["awsSigv4"];
}

interface RunContextAxiomInlineFirewall {
  readonly kind: "inline";
  readonly name: string;
  readonly customConnectorId?: string;
  readonly sourceId?: string;
  readonly apis: readonly {
    readonly id?: string;
    readonly base: string;
    readonly hostPolicy?: FirewallBaseHostPolicy;
    readonly auth: RunContextAxiomFirewallAuth;
    readonly permissions?: ExecutionFirewallInlineEntry["firewall"]["apis"][number]["permissions"];
  }[];
}

type RunContextAxiomFirewall =
  RunContextBuiltinFirewall | RunContextAxiomInlineFirewall;

// Actual storageMounts and cleanupPaths are emitted by the Runner directly
// as separate `recordType: "runner-storage-mounts"` records in the same dataset.
const PROMPT_PREVIEW_MAX_CHARS = 240;

type RunContextAxiomSnapshot = Omit<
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
    readonly recordType: "run-dispatch";
    readonly userId: string;
    readonly orgId: string;
    readonly chatThreadId: string | null;
    readonly triggerSource: string | null;
    readonly framework: string;
    readonly modelProvider: string;
    readonly selectedModel: string;
    readonly promptPreview: string;
    readonly debugRun: boolean;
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
  readonly orgId: string;
  readonly chatThreadId: string | null;
  readonly triggerSource: string | null;
  readonly framework: string;
  readonly modelProvider: string;
  readonly selectedModel: string;
  readonly prompt: string;
  readonly appendSystemPrompt: string | null;
  /** Original admitted variables, before prepared-context overrides. */
  readonly vars: Readonly<Record<string, string>>;
  readonly recordedAt: Date;
  readonly context: PreparedExecutionContext;
}): void {
  // Capture, including serialization, cannot change published Run ownership.
  safeSync(() => {
    const context = args.context;
    const secrets = new Set<string>();
    const secretNames = new Set(["OKOU_TOKEN"]);
    const okouToken = context.platformEnvironment.OKOU_TOKEN;
    if (okouToken) {
      secrets.add(okouToken);
    }
    // API-only credentials also mask diagnostic collisions.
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
      recordType: "run-dispatch",
      runId: args.runId,
      userId: args.userId,
      orgId: args.orgId,
      chatThreadId: args.chatThreadId,
      triggerSource: args.triggerSource,
      framework: args.framework,
      modelProvider: args.modelProvider,
      selectedModel: args.selectedModel,
      prompt: args.prompt,
      promptPreview: promptPreview(args.prompt),
      debugRun: context.debugRun,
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

export interface RunCompletionSnapshot {
  readonly runId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly chatThreadId: string | null;
  readonly status: "completed" | "failed" | "cancelled" | "timeout";
  readonly failureReason: string | null;
  readonly sessionId: string | null;
  readonly framework: string | null;
  readonly triggerSource: string | null;
  readonly modelProvider: string | null;
  readonly modelRuntimeProvider: string | null;
  readonly modelRuntimeModel: string | null;
  readonly selectedModel: string | null;
  readonly runnerHostname: string | null;
  readonly runnerId: string | null;
  readonly runnerHeartbeatGeneration: number | null;
  readonly sandboxStartupPath: string | null;
  readonly startedAt: Date | null;
}

export function recordRunCompletionSnapshot(
  snapshot: RunCompletionSnapshot,
  recordedAt: Date,
): void {
  recordRunCompletionSnapshots([snapshot], recordedAt);
}

/** Publish committed terminal metadata through the request's background flush. */
export function recordRunCompletionSnapshots(
  snapshots: readonly RunCompletionSnapshot[],
  recordedAt: Date,
): void {
  if (snapshots.length === 0) {
    return;
  }
  waitUntil(
    (async () => {
      await setImmediate();
      safeSync(() => {
        return ingestToAxiom(
          getDatasetName("run-context"),
          snapshots.map((snapshot) => {
            return {
              _time: recordedAt.toISOString(),
              recordType: "run-completion",
              runId: snapshot.runId,
              userId: snapshot.userId,
              orgId: snapshot.orgId,
              chatThreadId: snapshot.chatThreadId,
              status: snapshot.status,
              failureReason: snapshot.failureReason,
              sessionId: snapshot.sessionId,
              framework: snapshot.framework,
              triggerSource: snapshot.triggerSource,
              modelProvider: snapshot.modelProvider,
              modelRuntimeProvider: snapshot.modelRuntimeProvider,
              modelRuntimeModel: snapshot.modelRuntimeModel,
              selectedModel: snapshot.selectedModel,
              runnerHostname: snapshot.runnerHostname,
              runnerId: snapshot.runnerId,
              runnerHeartbeatGeneration: snapshot.runnerHeartbeatGeneration,
              sandboxStartupPath: snapshot.sandboxStartupPath,
              startedAt: snapshot.startedAt?.toISOString() ?? null,
            };
          }),
        );
      });
    })(),
  );
}

function promptPreview(prompt: string): string {
  if (prompt.length <= PROMPT_PREVIEW_MAX_CHARS) {
    return prompt;
  }
  let count = 0;
  let endIndex = 0;
  for (const char of prompt) {
    if (count >= PROMPT_PREVIEW_MAX_CHARS) {
      break;
    }
    endIndex += char.length;
    count += 1;
  }
  return prompt.slice(0, endIndex);
}

function redactedValueEntries(
  values: Readonly<Record<string, string>>,
  secrets: ReadonlySet<string>,
): RunContextValueEntry[] {
  return Object.entries(values).map(([name, value]) => {
    return {
      name,
      value: name === "OKOU_RUN_CONTEXT" || secrets.has(value) ? "***" : value,
    };
  });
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
): RunContextValueEntry[] | undefined {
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
