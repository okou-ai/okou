import { ANTIGRAVITY_FIREWALL_PLACEHOLDER } from "../../lib/model-provider-firewalls";
import {
  preparedExecutionContextSchema,
  type PreparedExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import {
  IMAGE_MODEL_CONFIGS,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { monotonicNow } from "../../lib/time";
import { joinAllInOrder } from "../utils";
import { db$ } from "../external/db";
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
  runPlatformEnvironment,
} from "./run-execution-defaults";
import type { prepareExecutionNetworkPolicy$ } from "./run-execution-publication.service";
import {
  modelProviderEnvironment,
  paidToolPlatformEnvironment,
} from "./thread-environment.signals";

/** Captured inputs for one admitted Thread Run. */
export type ExecutionContextRun = Pick<
  typeof agentRuns.$inferSelect,
  | "id"
  | "orgId"
  | "userId"
  | "triggerSource"
  | "modelUsageProvider"
  | "modelLongContextMinTotalInputTokens"
  | "reasoningEffort"
  | "codexServiceTier"
> & {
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
  return {
    ...emptyEnvironment(),
    platformEnvironment: {
      ...runPlatformEnvironment(run),
      ...paidToolPlatformEnvironment({
        disabledTools: facts.disabledPaidTools,
        framework,
        modelProviderType: facts.modelProvider.type,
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

const codexImageModelChanged$ = command(
  async ({ get }, { run, facts }: ExecutionInput, signal: AbortSignal) => {
    const previousRunId = facts.nativeContinuation.generationRunId;
    if (
      run.framework !== "codex" ||
      previousRunId === null ||
      run.selectedImageModel === null
    ) {
      return false;
    }
    const [previous] = await get(db$)
      .select({ selectedImageModel: agentRuns.selectedImageModel })
      .from(agentRuns)
      .where(
        and(
          eq(agentRuns.id, previousRunId),
          eq(agentRuns.orgId, run.orgId),
          eq(agentRuns.userId, run.userId),
          eq(agentRuns.chatThreadId, run.chatThreadId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return (
      previous !== undefined &&
      previous.selectedImageModel !== run.selectedImageModel
    );
  },
);

function antigravityEnvironment(
  facts: ExecutionInput["facts"],
): ReturnType<typeof emptyEnvironment> {
  if (facts.modelProvider.type !== "antigravity") {
    return emptyEnvironment();
  }
  if (!facts.modelProvider.id) {
    throw new Error("An Antigravity run requires its member account");
  }
  // The native CLI reads this local marker before it makes any request.
  // The firewall owns the real token lifetime. The synthetic refresh value also
  // satisfies the existing Guest validator during a mixed-version rollout.
  const antigravityPlaceholderToken = {
    access_token: ANTIGRAVITY_FIREWALL_PLACEHOLDER,
    refresh_token: "okou-antigravity-local-refresh-placeholder",
    token_type: "Bearer",
    expiry: "2099-01-01T00:00:00Z",
  };
  const antigravityPlaceholder = JSON.stringify({
    ...antigravityPlaceholderToken,
    token: antigravityPlaceholderToken,
    auth_method: "consumer",
  });
  return {
    ...emptyEnvironment(),
    platformEnvironment: {
      OKOU_ANTIGRAVITY_MODEL: facts.modelProvider.upstreamModel,
      OKOU_ANTIGRAVITY_OAUTH_TOKEN: antigravityPlaceholder,
    },
    reservedSecretAliases: ["OKOU_ANTIGRAVITY_OAUTH_TOKEN"],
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
  const data = dataRouterEnvironment();
  const token = facts.okouToken;
  const tokenEnvironment = {
    ...emptyEnvironment(),
    platformEnvironment: { OKOU_TOKEN: token },
    reservedSecretAliases: ["OKOU_TOKEN"],
  };
  const antigravity = antigravityEnvironment(facts);
  const environment = mergeEnvironments(
    [
      connectorEnvironment,
      modelEnvironment,
      platform,
      data,
      tokenEnvironment,
      antigravity,
    ],
    [
      data,
      modelEnvironment,
      connectorEnvironment,
      platform,
      tokenEnvironment,
      antigravity,
    ],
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
    { set },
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
          const [memory, imageModelChanged] = await Promise.all([
            resources.memory,
            set(codexImageModelChanged$, input, signal),
          ]);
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
            platformEnvironment: {
              ...environment.platformEnvironment,
              ...(imageModelChanged
                ? { OKOU_CODEX_IMAGE_MODEL_CHANGED: "1" }
                : {}),
            },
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
