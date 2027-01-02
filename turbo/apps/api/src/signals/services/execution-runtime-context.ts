import type { CodexServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
import type { ReasoningEffort } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { SANDBOX_CLI_VERSIONS } from "@okouai/core/frameworks";
import {
  preparedExecutionContextSchema,
  type PreparedExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import {
  IMAGE_MODEL_CONFIGS,
  type ImageModel,
} from "@okouai/core/image-model-catalog";
import { command } from "ccstate";
import { joinAllInOrder } from "../utils";
import { billableFirewallsForPermissions } from "./built-in-route-pricing";
import {
  FREE_PRESENTATION_SLIDE_LIMIT,
  PRESENTATION_SLIDE_LIMIT_ENV,
} from "@okouai/core/presentation-generation-instructions";
import type { AdmittedExecutionFacts } from "./admitted-execution-facts";
import { dataRouterEnvironment } from "./data-router-environment";
import type { ExecutionMemoryInput } from "./execution-storage.service";
import type { ThreadModelSelection } from "./thread-model.signals";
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
  readonly modelProvider: ThreadModelSelection["pin"]["modelProviderType"];
  readonly modelProviderId: ThreadModelSelection["pin"]["accountId"];
  readonly selectedModel: string;
  readonly selectedImageModel: ImageModel | null;
  readonly chatThreadId: string;
  readonly framework: ThreadModelSelection["cliAgentType"];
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

function nativeModelEnvironment({
  run,
  facts,
}: ExecutionInput): Record<string, string> {
  const { type, upstreamModel } = facts.modelProvider;
  if (type === "antigravity") {
    if (!run.modelProviderId) {
      throw new Error("An Antigravity run requires its member account");
    }
    return { OKOU_ANTIGRAVITY_MODEL: upstreamModel };
  }
  if (type !== "grok") {
    return {};
  }
  if (!run.modelProviderId || run.framework !== "grok") {
    throw new Error("A Grok run requires its member account and native CLI");
  }
  return {
    // A default alone lets Grok silently pick a different available model.
    GROK_CONFIG: JSON.stringify({
      models: { default: upstreamModel, allowed_models: [upstreamModel] },
    }),
    // Isolate cached models and settings from previous Runs in this Home.
    GROK_HOME: `/tmp/okou-grok-${run.id}`,
    GROK_AUTH_PATH: "/etc/grok/okou-auth.json",
    GROK_OIDC_ISSUER: "https://auth.x.ai",
    GROK_OIDC_CLIENT_ID: `okou-${SANDBOX_CLI_VERSIONS.grok}`,
  };
}

function executionPlatform({ run, facts }: ExecutionInput) {
  const framework = run.framework;
  const integration = facts.integration;
  const provider = facts.modelProvider;
  return {
    ...emptyEnvironment(),
    platformEnvironment: {
      // Runner usage diagnostics also consume this flag, independently of Node access.
      OKOU_LIVE_AGENT_CONTEXT: "1",
      ...(facts.featureFlags.agentLiveProgress
        ? { OKOU_RUN_ACTIVITY: "1" }
        : {}),
      ...(facts.workflowAsSkills ? { OKOU_WORKFLOW_AS_SKILLS: "1" } : {}),
      ...(facts.workspaceMcpOnly
        ? {
            OKOU_WORKSPACE_MCP_ONLY: "1",
            OKOU_GOOGLE_DRIVE_MCP_ONLY: "1",
            OKOU_GOOGLE_SLIDES_MCP_ONLY: "1",
            OKOU_GOOGLE_DOCS_MCP_ONLY: "1",
            OKOU_GOOGLE_SHEETS_MCP_ONLY: "1",
          }
        : {}),
      ...(facts.calendarMcpOnly ? { OKOU_GOOGLE_CALENDAR_MCP_ONLY: "1" } : {}),
      ...(facts.contactsMcpOnly ? { OKOU_GOOGLE_CONTACTS_MCP_ONLY: "1" } : {}),
      ...(facts.nodeAccess &&
      run.triggerSource &&
      sandboxNodeSources.includes(run.triggerSource)
        ? { OKOU_SANDBOX_NODE: "1" }
        : {}),
      ...(facts.runContext ? { OKOU_RUN_CONTEXT: facts.runContext } : {}),
      ...runPlatformEnvironment(run),
      ...nativeModelEnvironment({ run, facts }),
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
      if (
        facts.modelProvider.type === "grok" &&
        (key.startsWith("GROK_") || key === "XAI_API_KEY")
      ) {
        return false;
      }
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
          const framework = run.framework;
          const prepared: PreparedExecutionContext = {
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
            piLaunchConfig:
              framework === "pi" ? { schemaVersion: 2 } : undefined,
            piSessionId:
              framework === "pi"
                ? run.triggerSource === "proactive"
                  ? run.id
                  : run.chatThreadId
                : undefined,
            featureFlags: facts.featureFlags,
            realAgentInPreview: facts.realAgentInPreview,
            apiStartTime: facts.apiStartTime,
            memory: memory.memory,
            continueSession: facts.continueSession,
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
            debugRun: facts.debugRun,
            integrationHeartbeat: facts.integrationHeartbeat,
          };
          return {
            context: preparedExecutionContextSchema.parse(prepared),
            storageCacheWrites: memory.cacheWrites,
          };
        })(),
        resources.networkPolicyInputs,
      ],
      signal,
    );
    signal.throwIfAborted();
    return {
      ...prepared,
      networkPolicyInputs:
        networkPolicy.inputs && facts.workspaceMcpOnly
          ? { ...networkPolicy.inputs, workspaceMcpOnly: true }
          : networkPolicy.inputs,
    };
  },
);
