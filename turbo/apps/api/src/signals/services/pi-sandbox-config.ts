import {
  isBuiltInModelProviderType,
  modelProviderTypeSchema,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import { getSecretNameForType } from "../../lib/model-provider-config";
import { getModelProviderPiEndpoint } from "../../lib/model-provider-firewalls";
import {
  PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION,
  type PiModelConfig,
} from "@okouai/api-contracts/contracts/runners";
import {
  isPiExecutionRoute,
  isPresetUpstreamModel,
  type PiCatalogModel,
} from "@okouai/core/pi-execution";
import { isPiAgentModelSupported } from "@okouai/pi-agent-runtime";

import {
  AUTO_RUN_PROVIDER,
  isAutoRunPreset,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import type { ResolvedModelProviderEnvironment } from "./agent-run-contracts";
import type { BuiltInModelRuntimeRoute } from "./built-in-model-runtime-route.service";

/**
 * Resolve non-secret model metadata for the sandbox Pi runtime. Credentials
 * remain in the ordinary encrypted run context and are never embedded in this
 * launch metadata.
 */

function normalizedBaseUrl(url: string): string {
  return url.replace(/\/+$/, "");
}

function piProvider(concreteType: ModelProviderType): "openrouter" | null {
  return concreteType === "openrouter-codex" ? "openrouter" : null;
}

/**
 * Route canonical chat threads by model and provider route. Trigger source is
 * intentionally absent so every thread-bound launch shares the same admission.
 */
export function shouldUsePiExecution(args: {
  readonly chatThreadId: string | undefined;
  readonly modelProviderType: string | null | undefined;
  /** The selected model's catalog projection (`piCatalogModel`). */
  readonly catalogModel: PiCatalogModel | null;
  readonly codexServiceTier: "fast" | "ultrafast" | undefined;
  readonly builtInModelRuntimeRoute: BuiltInModelRuntimeRoute | undefined;
}): boolean {
  return (
    Boolean(args.chatThreadId) &&
    isPiExecutionRoute({
      catalogModel: args.catalogModel,
      modelProviderType: args.modelProviderType,
      runtimeProviderType:
        args.builtInModelRuntimeRoute?.providerType ?? args.modelProviderType,
      codexServiceTier: args.codexServiceTier,
    })
  );
}

interface PiModelProviderConfigInput {
  readonly upstreamModel?: string;
  readonly type: string;
  readonly concreteType?: string;
  readonly environment: Record<string, string>;
  readonly selectedModel: string | null;
}

/** Only Auto runs on Pi, through its managed OpenRouter preset. */
function resolvePiRouteModelConfig(
  provider: PiModelProviderConfigInput,
): PiModelConfig | null {
  if (
    !provider.selectedModel ||
    !isBuiltInModelProviderType(provider.type) ||
    !isAutoSelectedModel(provider.selectedModel) ||
    provider.concreteType !== AUTO_RUN_PROVIDER ||
    !isAutoRunPreset(provider.upstreamModel)
  ) {
    return null;
  }
  // An OpenRouter preset upstream configures reasoning and service tier
  // itself, so the client sends neither.
  return resolveOpenRouterPiModelConfig({
    ...provider,
    selectedModel: provider.selectedModel,
  });
}

function resolveOpenRouterPiModelConfig(
  provider: PiModelProviderConfigInput & { readonly selectedModel: string },
): PiModelConfig | null {
  const concreteType = modelProviderTypeSchema.safeParse(
    provider.concreteType ?? provider.type,
  );
  if (!concreteType.success) {
    return null;
  }
  const providerId = piProvider(concreteType.data);
  const credentialSecretName = getSecretNameForType(concreteType.data);
  if (!providerId || !credentialSecretName) {
    return null;
  }
  const model = provider.environment.OPENAI_MODEL ?? provider.selectedModel;
  // The provider environment was built from the catalog route; its upstream
  // model is the only model this Pi route may send.
  const expectedModel = provider.upstreamModel;
  if (model !== expectedModel) {
    return null;
  }
  if (!model) {
    return null;
  }
  const endpoint = getModelProviderPiEndpoint(
    concreteType.data,
    "openai-completions",
  );
  if (!endpoint) {
    return null;
  }
  const configuredBaseUrl = provider.environment.OPENAI_BASE_URL;
  if (
    configuredBaseUrl &&
    normalizedBaseUrl(configuredBaseUrl) !== normalizedBaseUrl(endpoint.baseUrl)
  ) {
    return null;
  }

  if (credentialSecretName !== "OPENROUTER_API_KEY") {
    return null;
  }
  const route = {
    provider: providerId,
    baseUrl: endpoint.baseUrl,
    model,
    ...(isPresetUpstreamModel(provider.upstreamModel)
      ? { catalogModel: provider.selectedModel }
      : {}),
  } as const;
  return isPiAgentModelSupported({
    ...route,
    apiKey: "sandbox-secret",
    dialect: "openai-completions",
    transport: "sse",
  })
    ? {
        schemaVersion: PI_MODEL_CONFIG_CHAT_COMPLETIONS_GENERATION,
        dialect: "openai-completions",
        transport: "sse",
        ...route,
        credentialBindings: [
          {
            kind: "api-key",
            environment: "OPENAI_API_KEY",
            secretName: credentialSecretName,
          },
        ],
      }
    : null;
}

export function materializePreparedPiProvider(
  piExecution: boolean,
  provider: ResolvedModelProviderEnvironment,
): ResolvedModelProviderEnvironment {
  if (!piExecution) {
    return provider;
  }
  const config = resolvePiRouteModelConfig(provider);
  if (!config) {
    throw new Error(
      "Selected Pi execution requires a supported model provider configuration",
    );
  }
  return { ...provider, piModelConfig: config };
}
