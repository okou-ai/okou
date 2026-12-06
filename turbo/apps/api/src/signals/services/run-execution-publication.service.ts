import type {
  ExecutionContext,
  PreparedExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import { command } from "ccstate";
import { monotonicNow, nowDate } from "../../lib/time";
import { generateFirewallToken, generateSandboxToken } from "../auth/tokens";
import type { ExecutionContextRun } from "./execution-runtime-context";
import type { ExecutionNetworkPolicyInputs } from "./admitted-execution-facts";
import {
  activeNetworkPolicyRefreshesAt,
  mergeNetworkPolicyRefreshes,
  networkPolicyRefreshesRecord,
  prepareNetworkPolicyRefreshInputs,
  type PreparedNetworkPolicyRefreshInputs,
} from "./connector-network-policy-refresh.service";

export interface ExecutionPublicationRun extends ExecutionContextRun {
  readonly prompt: string;
  readonly appendSystemPrompt: string | null;
  readonly isFirstRun: boolean;
}

function secretValuesForRunner(
  preparedContext: PreparedExecutionContext,
): string[] {
  const token = preparedContext.platformEnvironment.OKOU_TOKEN;
  if (!token) {
    throw new Error("API execution requires its Guest OKOU_TOKEN");
  }
  return [token];
}

export interface PreparedExecutionNetworkPolicy {
  readonly inputs: PreparedNetworkPolicyRefreshInputs | null;
  readonly timing: {
    readonly timestamp: string;
    readonly startedAt: number;
    readonly readyAt: number;
    readonly builtinConnectorCount: number;
  };
}

export const prepareExecutionNetworkPolicy$ = command(
  async (
    _context,
    args: {
      readonly connectorRuntimeTargets: readonly PreparedExecutionContext["connectorRuntimeTargets"][number][];
      readonly networkPolicyInputs: ExecutionNetworkPolicyInputs | null;
    },
  ): Promise<PreparedExecutionNetworkPolicy> => {
    const timestamp = nowDate().toISOString();
    const startedAt = monotonicNow();
    const builtinConnectorSlugs = args.connectorRuntimeTargets.flatMap(
      (target) => {
        return target.kind === "builtin" ? [target.connectorSlug] : [];
      },
    );
    if (builtinConnectorSlugs.length === 0) {
      return {
        inputs: null,
        timing: {
          timestamp,
          startedAt,
          readyAt: startedAt,
          builtinConnectorCount: 0,
        },
      };
    }
    if (args.networkPolicyInputs === null) {
      throw new Error(
        "Connector network policy refresh requires execution inputs",
      );
    }
    const inputs = await prepareNetworkPolicyRefreshInputs({
      ...args.networkPolicyInputs,
      connectorSlugs: builtinConnectorSlugs,
    });
    return {
      inputs,
      timing: {
        timestamp,
        startedAt,
        readyAt: monotonicNow(),
        builtinConnectorCount: builtinConnectorSlugs.length,
      },
    };
  },
);

export function buildExecutionContext(args: {
  readonly run: ExecutionPublicationRun;
  readonly reuseKey: string;
  readonly preparedContext: PreparedExecutionContext;
  readonly networkPolicyInputs: PreparedNetworkPolicyRefreshInputs | null;
  readonly contentBundles: ExecutionContext["startupInputs"]["contentBundles"];
}) {
  const refreshes = args.networkPolicyInputs
    ? activeNetworkPolicyRefreshesAt(args.networkPolicyInputs, nowDate())
    : [];
  const {
    memory,
    featureFlags: _featureFlags,
    ...runnerContext
  } = args.preparedContext;
  return {
    ...runnerContext,
    startupInputs: {
      memory,
      contentBundles: args.contentBundles,
    },
    isFirstRun: args.run.isFirstRun,
    runId: args.run.id,
    reuseKey: args.reuseKey,
    prompt: args.run.prompt,
    appendSystemPrompt: args.run.appendSystemPrompt,
    vars: { ...args.run.vars, ...args.preparedContext.vars },
    sandboxToken: generateSandboxToken(
      args.run.userId,
      args.run.id,
      args.run.orgId,
    ),
    firewallToken: generateFirewallToken(
      args.run.userId,
      args.run.id,
      args.run.orgId,
    ),
    secretValues: secretValuesForRunner(args.preparedContext),
    connectorRuntimeTargets: args.preparedContext.connectorRuntimeTargets,
    networkPolicies:
      refreshes.length === 0
        ? args.preparedContext.networkPolicies
        : mergeNetworkPolicyRefreshes(
            args.preparedContext.networkPolicies,
            refreshes,
          ),
    networkPolicyRefreshes: networkPolicyRefreshesRecord(refreshes),
  } satisfies ExecutionContext;
}
