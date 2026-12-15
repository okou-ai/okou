import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import type {
  ExecutionContext,
  PreparedExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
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
  readonly voice?: ExecutionContext["voice"];
  readonly appendSystemPrompt: string | null;
  readonly isFirstRun: boolean;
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

const REFRESH_SUBSCRIPTION_USAGE_FLAG = "_refreshSubscriptionUsage";

export function buildExecutionContext(args: {
  readonly run: ExecutionPublicationRun;
  readonly reuseKey: string;
  readonly preparedContext: PreparedExecutionContext;
  readonly networkPolicyInputs: PreparedNetworkPolicyRefreshInputs | null;
  readonly contentBundles: ExecutionContext["startupInputs"]["contentBundles"];
  readonly subscriptionAccount?: {
    readonly providerType: string;
    readonly accountId: string;
    readonly usageDue?: boolean;
  };
}) {
  const refreshes = args.networkPolicyInputs
    ? activeNetworkPolicyRefreshesAt(args.networkPolicyInputs, nowDate())
    : [];
  const {
    memory,
    featureFlags: preparedFeatureFlags,
    ...runnerContext
  } = args.preparedContext;
  const codexSandboxUsageEnabled = Boolean(
    preparedFeatureFlags[FeatureSwitchKey.SandboxSubscriptionUsage],
  );
  const antigravitySandboxUsageEnabled = Boolean(
    preparedFeatureFlags[FeatureSwitchKey.AntigravitySandboxSubscriptionUsage],
  );
  const refreshSubscriptionUsage =
    (codexSandboxUsageEnabled &&
      args.subscriptionAccount?.providerType === "codex-oauth-token" &&
      args.subscriptionAccount.usageDue === true) ||
    (antigravitySandboxUsageEnabled &&
      args.subscriptionAccount?.providerType === "antigravity" &&
      args.subscriptionAccount.usageDue === true);
  const runnerFeatureFlags: Record<string, boolean> = {};
  if (codexSandboxUsageEnabled) {
    runnerFeatureFlags[FeatureSwitchKey.SandboxSubscriptionUsage] = true;
  }
  if (antigravitySandboxUsageEnabled) {
    runnerFeatureFlags[FeatureSwitchKey.AntigravitySandboxSubscriptionUsage] =
      true;
  }
  if (refreshSubscriptionUsage) {
    runnerFeatureFlags[REFRESH_SUBSCRIPTION_USAGE_FLAG] = true;
  }
  const hasRunnerFeatureFlags = Object.keys(runnerFeatureFlags).length > 0;
  return {
    ...runnerContext,
    ...(hasRunnerFeatureFlags ? { featureFlags: runnerFeatureFlags } : {}),
    startupInputs: {
      memory,
      contentBundles: args.contentBundles,
    },
    isFirstRun: args.run.isFirstRun,
    subscriptionUsageIdentity: {
      userId: args.run.userId,
      orgId: args.run.orgId,
      ...(args.subscriptionAccount
        ? {
            providerType: args.subscriptionAccount.providerType,
            accountId: args.subscriptionAccount.accountId,
          }
        : {}),
    },
    runId: args.run.id,
    reuseKey: args.reuseKey,
    prompt: args.run.prompt,
    ...(args.run.voice && { voice: args.run.voice }),
    appendSystemPrompt: args.run.appendSystemPrompt,
    vars: { ...args.run.vars, ...args.preparedContext.vars },
    sandboxToken: generateSandboxToken(
      args.run.userId,
      args.run.id,
      args.run.orgId,
      {
        threadId: args.run.chatThreadId,
        modelBillable: isBuiltInModelProviderType(args.run.modelProvider),
        modelUsageProvider: args.run.modelUsageProvider,
      },
    ),
    firewallToken: generateFirewallToken(
      args.run.userId,
      args.run.id,
      args.run.orgId,
    ),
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
