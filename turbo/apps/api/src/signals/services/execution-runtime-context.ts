import type { CodexServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import type { ReasoningEffort } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import {
  preparedExecutionContextSchema,
  type PreparedExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import {
  IMAGE_MODEL_CONFIGS,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import { command } from "ccstate";
import { monotonicNow } from "../../lib/time";
import { joinAllInOrder } from "../utils";
import { billableFirewallsForPermissions } from "./built-in-route-pricing";
import {
  FREE_PRESENTATION_SLIDE_LIMIT,
  PRESENTATION_SLIDE_LIMIT_ENV,
} from "@okouai/core/presentation-generation-instructions";
import type { AdmittedExecutionFacts } from "./admitted-execution-facts";
import { NATIVE_CONTEXT_RECOVERY_PROMPT } from "./chat-session-continuity.service";
import { dataRouterEnvironment } from "./data-router-environment";
import type { ExecutionMemoryInput } from "./execution-storage.service";
import type { ModelFirstPin } from "./model-selection.service";
import {
  emptyEnvironment,
  environmentPermissionManifest,
  mergeEnvironments,
} from "./run-environment";
import {
  DEFAULT_DISALLOWED_TOOLS,
  sandboxNodeSources,
  runPlatformEnvironment,
} from "./run-execution-defaults";
import type { prepareExecutionNetworkPolicy$ } from "./run-execution-publication.service";
import {
  modelProviderEnvironment,
  paidToolPlatformEnvironment,
} from "./thread-environment.signals";

/** Captured inputs for one admitted Thread Run. */
export type ExecutionContextRun = {
  readonly id: string;
  readonly orgId: string;
  readonly userId: string;
  readonly triggerSource: string | null;
  readonly modelUsageProvider: string | null;
  readonly modelLongContextMinTotalInputTokens: number | null;
  readonly reasoningEffort: ReasoningEffort | null;
  readonly codexServiceTier: CodexServiceTier | null;
  readonly modelProvider: ModelFirstPin["modelProviderType"];
  readonly selectedModel: string;
  readonly selectedImageModel: ImageModel | null;
  readonly chatThreadId: string;
  readonly framework: "claude-code" | "codex" | "pi" | "antigravity";
  readonly vars: Record<string, string>;
};

type ExecutionInput = {
  readonly run: ExecutionContextRun;
  readonly facts: AdmittedExecutionFacts;
};

export interface ExecutionRuntimeResources {
  readonly memory: Promise<ExecutionMemoryInput>;
  readonly networkPolicyInputs: ReturnType<
    (typeof prepareExecutionNetworkPolicy$)["write"]
  >;
}

function executionPlatform({ run, facts }: ExecutionInput) {
  const framework = run.framework;
  const integration = facts.integration;
  const provider = facts.modelProvider;
  if (provider.type === "antigravity" && !provider.id) {
    throw new Error("An Antigravity run requires its member account");
  }
  return {
    ...emptyEnvironment(),
    platformEnvironment: {
      // Runner usage diagnostics also consume this flag, independently of Node access.
      OKOU_LIVE_AGENT_CONTEXT: "1",
      ...(facts.nodeAccess &&
      run.triggerSource &&
      sandboxNodeSources.includes(run.triggerSource)
        ? {
            OKOU_SANDBOX_NODE: "1",
            ...(framework === "pi" && facts.piDelegation
              ? { OKOU_PI_DELEGATION: "1" }
              : {}),
          }
        : {}),
      ...(facts.runContext ? { OKOU_RUN_CONTEXT: facts.runContext } : {}),
      ...runPlatformEnvironment(run),
      ...(provider.type === "antigravity"
        ? { OKOU_ANTIGRAVITY_MODEL: provider.upstreamModel }
        : {}),
      ...paidToolPlatformEnvironment({
        disabledTools: facts.disabledPaidTools,
        framework,
        modelProviderType: provider.type,
        piExecution: framework === "pi",
      }),
      ...(facts.limitsPresentationSlides
        ? {
            [PRESENTATION_SLIDE_LIMIT_ENV]: String(
              FREE_PRESENTATION_SLIDE_LIMIT,
            ),
          }
        : {}),
      ...(integration ? { OKOU_CURRENT_INTEGRATION: integration } : {}),
      ...(run.reasoningEffort
        ? { OKOU_REASONING_EFFORT: run.reasoningEffort }
        : {}),
      ...(run.codexServiceTier
        ? { OKOU_CODEX_SERVICE_TIER: run.codexServiceTier }
        : {}),
      ...(run.selectedImageModel === null
        ? {}
        : {
            OKOU_RUN_IMAGE_MODEL:
              IMAGE_MODEL_CONFIGS[run.selectedImageModel].alias,
          }),
    },
  };
}

function executionEnvironment(input: ExecutionInput) {
  const { run, facts } = input;
  const { connectorEnvironment } = facts;
  const modelEnvironment = modelProviderEnvironment(
    facts.modelProvider,
    run.vars,
    facts.modelProviderPermissions,
  );
  const platform = executionPlatform(input);
  const data =
    run.triggerSource === "proactive"
      ? emptyEnvironment()
      : dataRouterEnvironment();
  const token = facts.okouToken;
  const tokenEnvironment = {
    ...emptyEnvironment(),
    platformEnvironment: { OKOU_TOKEN: token },
    reservedSecretAliases: ["OKOU_TOKEN"],
  };
  const environment = mergeEnvironments(
    [connectorEnvironment, modelEnvironment, platform, data, tokenEnvironment],
    [data, modelEnvironment, connectorEnvironment, platform, tokenEnvironment],
  );
  const untrustedEnvironment = Object.fromEntries(
    Object.entries(environment.environment ?? {}).filter(([key]) => {
      return !key.startsWith("OKOU_") && !key.startsWith("ZERO_");
    }),
  );
  return { environment, untrustedEnvironment };
}

export const prepareExecutionRuntimeContext$ = command(
  async (
    _context,
    input: ExecutionInput,
    resources: ExecutionRuntimeResources,
    signal: AbortSignal,
  ) => {
    const { run, facts } = input;
    const model = {
      provider: facts.modelProvider,
      piModelConfig: facts.modelProvider.piModelConfig,
    };
    const { environment, untrustedEnvironment } = executionEnvironment(input);
    const connectorRuntimeTargets = [...environment.runtimeTargets];
    const [prepared, networkPolicy] = await joinAllInOrder(
      [
        (async () => {
          const memory = await resources.memory;
          signal.throwIfAborted();
          const prepared: PreparedExecutionContext = {
            ...executionModelConfiguration(
              run,
              model,
              run.triggerSource === "proactive",
            ),
            featureFlags: facts.featureFlags,
            realAgentInPreview: facts.realAgentInPreview,
            apiStartTime: facts.apiStartTime,
            memory: memory.memory,
            nativeContinuation: {
              ...facts.nativeContinuation,
              recoveryPrompt:
                facts.nativeContinuation.recoveryPrompt === null
                  ? null
                  : NATIVE_CONTEXT_RECOVERY_PROMPT,
            },
            environment:
              Object.keys(untrustedEnvironment).length === 0
                ? null
                : untrustedEnvironment,
            platformEnvironment: environment.platformEnvironment ?? {},
            vars: environment.vars ?? null,
            firewalls: [...environment.firewalls],
            networkPolicies: environment.networkPolicies,
            secretConnectorMap: environment.secretConnectorMap ?? null,
            secretConnectorMetadataMap:
              environment.secretConnectorMetadataMap ?? null,
            connectorRuntimeTargets,
            billableFirewalls: billableFirewallsForPermissions({
              modelProvider: model.provider,
              permissions: environmentPermissionManifest(environment),
            }),
            disallowedTools: [...DEFAULT_DISALLOWED_TOOLS],
            userTimezone: facts.userTimezone,
            captureNetworkBodies: facts.captureNetworkBodies ? true : undefined,
            debugRun: facts.debugRun,
            integrationHeartbeat: facts.integrationHeartbeat,
          };
          return {
            context: preparedExecutionContextSchema.parse(prepared),
            storageCacheWrites: memory.cacheWrites,
            readyAt: monotonicNow(),
          };
        })(),
        resources.networkPolicyInputs,
      ],
      signal,
    );
    signal.throwIfAborted();
    return {
      ...prepared,
      networkPolicyInputs: networkPolicy.inputs,
      networkPolicyTiming: networkPolicy.timing,
    };
  },
);

function executionModelConfiguration(
  run: ExecutionContextRun,
  model: {
    readonly provider: AdmittedExecutionFacts["modelProvider"];
    readonly piModelConfig: AdmittedExecutionFacts["modelProvider"]["piModelConfig"];
  },
  useRunSession: boolean,
): Pick<
  PreparedExecutionContext,
  | "cliAgentType"
  | "modelUsageProvider"
  | "modelUsageLongContextMinTotalInputTokens"
  | "codexRuntimeConfig"
  | "piModelConfig"
  | "piLaunchConfig"
  | "piSessionId"
> {
  const framework = run.framework;
  return {
    cliAgentType: framework,
    modelUsageProvider:
      run.modelProvider === "built-in"
        ? (run.modelUsageProvider ?? undefined)
        : run.selectedModel,
    modelUsageLongContextMinTotalInputTokens:
      run.modelProvider === "built-in"
        ? (run.modelLongContextMinTotalInputTokens ?? undefined)
        : 0,
    codexRuntimeConfig: model.provider.codexRuntimeConfig ?? null,
    piModelConfig: model.piModelConfig,
    piLaunchConfig: framework === "pi" ? { schemaVersion: 2 } : undefined,
    piSessionId:
      framework === "pi"
        ? useRunSession
          ? run.id
          : run.chatThreadId
        : undefined,
  };
}
