import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import type {
  ExecutionContext,
  PreparedExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import { command } from "ccstate";
import { monotonicNow, nowDate } from "../../lib/time";
import { generateFirewallToken, generateSandboxToken } from "../auth/tokens";
import { createSessionOutputPublisher } from "../external/realtime";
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
  readonly threadHidden: boolean;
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

export async function buildExecutionContext(args: {
  readonly run: ExecutionPublicationRun;
  readonly reuseKey: string;
  readonly preparedContext: PreparedExecutionContext;
  readonly networkPolicyInputs: PreparedNetworkPolicyRefreshInputs | null;
  readonly contentBundles: ExecutionContext["startupInputs"]["contentBundles"];
  readonly subscriptionAccount?: {
    readonly providerType: string;
    readonly accountId: string;
  };
}) {
  const {
    memory,
    featureFlags: preparedFeatureFlags,
    ...runnerContext
  } = args.preparedContext;
  const { agentLiveProgress, onDemandConnectorSkills, sessionOutputRpc } =
    preparedFeatureFlags;
  const publisher =
    sessionOutputRpc && !args.run.threadHidden
      ? await createSessionOutputPublisher(
          args.run.userId,
          args.run.orgId,
          args.run.id,
          args.run.chatThreadId,
        )
      : undefined;
  const refreshes = args.networkPolicyInputs
    ? activeNetworkPolicyRefreshesAt(args.networkPolicyInputs, nowDate())
    : [];
  const forYouInnerVoice =
    preparedFeatureFlags.forYouInnerVoice &&
    !args.run.threadHidden &&
    args.run.triggerSource !== "proactive";
  const featureFlags = {
    ...(publisher ? { sessionOutputRpc: true } : {}),
    ...(sessionOutputRpc && !publisher ? { skipSessionOutput: true } : {}),
    ...(preparedFeatureFlags.sessionRestore ? { sessionRestore: true } : {}),
    ...(agentLiveProgress ? { agentLiveProgress: true } : {}),
    ...(onDemandConnectorSkills ? { onDemandConnectorSkills: true } : {}),
    ...(forYouInnerVoice ? { forYouInnerVoice: true } : {}),
  };
  return {
    ...runnerContext,
    ...(publisher ? { sessionOutputPublisher: publisher } : {}),
    ...(Object.keys(featureFlags).length > 0 ? { featureFlags } : {}),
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
        threadHidden: args.run.threadHidden,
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
