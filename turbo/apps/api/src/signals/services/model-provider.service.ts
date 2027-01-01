import {
  getFrameworkForType,
  type ModelProviderCodexRuntimeConfig,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  getModelProviderCodexRuntimeCapabilities,
  getSecretNameForType,
  getSecretsForAuthMethod,
  hasAuthMethods,
  MODEL_PROVIDER_TYPES,
} from "../../lib/model-provider-config";
import { getModelProviderCodexCatalogForModel } from "../../lib/okou-codex-catalog";
import { command } from "ccstate";
import { notFound } from "../../lib/error";

import {
  type BuiltInModelRuntimeRoute,
  isBuiltInModelRuntimeRoutePermitted,
} from "./built-in-model-runtime-route.service";
import {
  disconnectPersonalModelProviderAccounts$,
  isPersonalSubscriptionProviderType,
} from "./model-provider-account.service";

import type { SupportedFramework } from "@okouai/core/frameworks";
import type { ResolvedModelProviderEnvironment } from "./agent-run-contracts";
import { compileModelEnvironment } from "./execution-model-runtime";
import type { ModelSourceSnapshot } from "./execution-model-source.service";

export const deleteUserModelProvider$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly type: ModelProviderType;
    },
    signal: AbortSignal,
  ) => {
    if (!isPersonalSubscriptionProviderType(args.type)) {
      return notFound("Resource not found");
    }
    return await set(
      disconnectPersonalModelProviderAccounts$,
      {
        ...args,
        selection: { kind: "provider", type: args.type },
      },
      signal,
    );
  },
);

/** Check stored references only. The firewall resolves credentials at egress. */
function modelCredentialsAreUsable(
  source: ModelSourceSnapshot,
  type: ModelProviderType,
): boolean {
  function hasSecret(name: string) {
    return source.credentials.some((credential) => {
      return credential.kind === "secret-reference" && credential.name === name;
    });
  }
  if (hasAuthMethods(type)) {
    const method = source.configuration.authMethod;
    const rules = method ? getSecretsForAuthMethod(type, method) : undefined;
    return (
      rules !== undefined &&
      Object.entries(rules).every(([name, rule]) => {
        return !rule.required || hasSecret(name);
      })
    );
  }
  const name = getSecretNameForType(type);
  return name !== undefined && hasSecret(name);
}

export function prepareSubscriptionModelEnvironment(
  source: ModelSourceSnapshot,
  selectedModel: string,
  upstreamModel: string,
): ResolvedModelProviderEnvironment | null {
  const type = source.configuration.providerType;
  if (
    source.identity.kind !== "member" ||
    !isPersonalSubscriptionProviderType(type) ||
    !modelCredentialsAreUsable(source, type)
  ) {
    return null;
  }
  const environment = compileModelEnvironment({
    source,
    selection: { kind: "subscription", selectedModel, upstreamModel },
  });
  const codexRuntimeConfig = resolveModelProviderCodexRuntimeConfig({
    type,
    logicalModel: selectedModel,
    runtimeModel: upstreamModel,
    environment,
  });
  return {
    subscriptionAccountId: source.identity.accountId,
    ...(source.identity.codexMemberDigest
      ? { codexMemberDigest: source.identity.codexMemberDigest }
      : {}),
    type,
    environment,
    selectedModel,
    upstreamModel,
    ...(codexRuntimeConfig ? { codexRuntimeConfig } : {}),
  };
}

/** The run facts a Built-in model environment is prepared from. */
interface ManagedModelEnvironmentInput {
  readonly framework: SupportedFramework;
  readonly selectedModel: string;
  readonly builtInModelRuntimeRoute: BuiltInModelRuntimeRoute;
}

/** Exact managed-key reference → managed runtime placeholders. */
export function prepareManagedModelEnvironment(
  source: ModelSourceSnapshot,
  args: ManagedModelEnvironmentInput,
): ResolvedModelProviderEnvironment | null {
  if (source.identity.kind !== "built-in") {
    throw new Error("Managed preparation requires a managed source");
  }
  const route = args.builtInModelRuntimeRoute;
  if (
    route.selectedModel !== args.selectedModel ||
    !isBuiltInModelRuntimeRoutePermitted(route) ||
    getFrameworkForType(route.providerType) !== args.framework ||
    route.modelKeyId !== source.identity.modelKeyId
  ) {
    return null;
  }
  const environment = compileModelEnvironment({
    source,
    selection: {
      kind: "built-in",
      selectedModel: route.selectedModel,
      providerType: route.providerType,
      upstreamModel: route.upstreamModel,
      modelKeyId: route.modelKeyId,
    },
  });
  const codexRuntimeConfig = resolveModelProviderCodexRuntimeConfig({
    type: route.providerType,
    logicalModel: route.selectedModel,
    runtimeModel: route.upstreamModel,
    environment,
  });
  return {
    subscriptionAccountId: null,
    type: "built-in",
    concreteType: route.providerType,
    environment,
    selectedModel: route.selectedModel,
    builtInModelRuntimeRoute: route,
    upstreamModel: route.upstreamModel,
    ...(codexRuntimeConfig ? { codexRuntimeConfig } : {}),
  };
}

function resolveModelProviderCodexRuntimeConfig(args: {
  readonly type: ModelProviderType;
  readonly logicalModel: string | null;
  readonly runtimeModel: string;
  readonly environment: Readonly<Record<string, string>>;
}): ModelProviderCodexRuntimeConfig | undefined {
  const providerCapabilities = getModelProviderCodexRuntimeCapabilities(
    args.type,
  );
  if (!providerCapabilities) {
    return undefined;
  }
  const modelCatalog = args.logicalModel
    ? getModelProviderCodexCatalogForModel(args.logicalModel, args.runtimeModel)
    : undefined;
  const baseUrl = args.environment.OPENAI_BASE_URL;
  if (!baseUrl) {
    throw new Error(`Missing OPENAI_BASE_URL for Codex provider ${args.type}`);
  }
  return {
    providerId: args.type,
    name: MODEL_PROVIDER_TYPES[args.type].label,
    baseUrl,
    envKey: "OPENAI_API_KEY",
    requiresOpenaiAuth: false,
    wireApi: "responses",
    supportsWebsockets: providerCapabilities.supportsWebsockets,
    ...(modelCatalog ? { modelCatalog } : {}),
  };
}
