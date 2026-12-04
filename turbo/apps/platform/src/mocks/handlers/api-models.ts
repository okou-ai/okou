import type { ModelCatalogResponse } from "@okouai/api-contracts/contracts/model-catalog";
import type { AvailableRunModel } from "@okouai/api-contracts/contracts/model-providers";
import {
  narrowRouteReasoningEfforts,
  reasoningEffortSchema,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { getModelRunOptions } from "@okouai/api-contracts/contracts/model-run-options";
import {
  modelsV2Contract,
  subscriptionTypeToV2ModelProvider,
  type V2ModelItem,
  type V2ModelsResponse,
  type V2ModelTier,
} from "@okouai/api-contracts/contracts/models";
import {
  AUTO_SELECTED_MODEL,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isPiExecutionRoute, piCatalogModel } from "@okouai/core/pi-execution";
import { mockApi } from "../msw-contract.ts";
import { getCurrentMockFeatureSwitches } from "./api-feature-switches.ts";
import { getMockModelCatalog } from "./api-model-catalog.ts";
import { getMockAvailableRunModelsResponse } from "./api-run-models.ts";
import { getMockUserModelPreference } from "./api-user-model-preference.ts";

function resolveMockEfforts(params: {
  readonly catalog: ModelCatalogResponse;
  readonly runModel: AvailableRunModel;
  readonly modelId: string;
  readonly providerType:
    "claude-code-oauth-token" | "codex-oauth-token" | "antigravity";
  readonly route: ModelCatalogResponse["routes"][number] | undefined;
  readonly codexExecution: boolean;
}): {
  readonly efforts: readonly ReasoningEffort[];
  readonly defaultEffort: ReasoningEffort | undefined;
} {
  const { catalog, runModel, modelId, providerType, route, codexExecution } =
    params;
  const rawEfforts =
    route?.efforts ?? runModel.subscriptionOptions?.efforts ?? [];
  const routeEfforts = rawEfforts.flatMap((effort) => {
    const parsed = reasoningEffortSchema.safeParse(effort);
    return parsed.success ? [parsed.data] : [];
  });
  const piExecution = isPiExecutionRoute({
    catalogModel: piCatalogModel(catalog, modelId),
    modelProviderType: providerType,
    runtimeProviderType: runModel.memberEffective.runtimeProviderType,
    codexServiceTier: undefined,
    codexExecution,
  });
  const narrowed = narrowRouteReasoningEfforts({
    model: modelId,
    efforts: routeEfforts,
    piExecution,
    runtimeProviderType: runModel.memberEffective.runtimeProviderType,
  });
  const efforts = runModel.subscriptionOptions
    ? narrowed.filter((effort) => {
        return runModel.subscriptionOptions?.efforts.includes(effort);
      })
    : narrowed;
  const parsedDefault =
    route?.defaultEffort !== null && route?.defaultEffort !== undefined
      ? reasoningEffortSchema.safeParse(route.defaultEffort)
      : null;
  const defaultEffort =
    parsedDefault?.success && efforts.includes(parsedDefault.data)
      ? parsedDefault.data
      : undefined;
  return { efforts, defaultEffort };
}

function resolveMockTiers(runModel: AvailableRunModel): V2ModelTier[] {
  const tiers: V2ModelTier[] = [];
  if (runModel.subscriptionOptions?.serviceTier === "priority") {
    tiers.push("priority");
  }
  if (runModel.subscriptionOptions?.ultrafastAvailable === true) {
    tiers.push("ultrafast");
  }
  return tiers;
}

function projectMockRunModel(
  runModel: AvailableRunModel,
  catalog: ModelCatalogResponse,
  codexExecution: boolean,
): V2ModelItem | null {
  if (runModel.model === null || isAutoSelectedModel(runModel.model)) {
    return {
      id: AUTO_SELECTED_MODEL,
      name: "Auto",
      provider: "built-in",
    };
  }
  const providerType = runModel.memberEffective.providerType;
  if (
    providerType !== "claude-code-oauth-token" &&
    providerType !== "codex-oauth-token" &&
    providerType !== "antigravity"
  ) {
    return null;
  }
  const catalogEntry = catalog.models.find((entry) => {
    return entry.model === runModel.model;
  });
  if (catalogEntry && catalogEntry.replacedBy !== null) {
    return null;
  }
  const route = catalog.routes.find((candidate) => {
    return (
      candidate.enabled &&
      candidate.model === runModel.model &&
      candidate.providerType === providerType
    );
  });
  const { efforts, defaultEffort } = resolveMockEfforts({
    catalog,
    runModel,
    modelId: runModel.model,
    providerType,
    route,
    codexExecution,
  });
  const tiers = resolveMockTiers(runModel);
  const fastMultiplier = tiers.includes("priority")
    ? getModelRunOptions(runModel.model).fast?.chatGptUsageMultiplier
    : undefined;
  const availability =
    runModel.memberEffective.availability === "available"
      ? undefined
      : runModel.memberEffective.availability;

  return {
    id: runModel.model,
    name: catalogEntry?.displayName ?? runModel.modelLabel,
    provider: subscriptionTypeToV2ModelProvider(providerType),
    ...(availability !== undefined ? { availability } : {}),
    ...(efforts.length > 0 ? { efforts: [...efforts] } : {}),
    ...(defaultEffort !== undefined ? { defaultEffort } : {}),
    ...(tiers.length > 0 ? { tiers } : {}),
    ...(fastMultiplier !== undefined ? { fastMultiplier } : {}),
  };
}

export function buildMockV2ModelsResponse(): V2ModelsResponse {
  const catalog = getMockModelCatalog();
  const available = getMockAvailableRunModelsResponse();
  const preference = getMockUserModelPreference();
  const switches = getCurrentMockFeatureSwitches();
  const codexExecution = switches[FeatureSwitchKey.CodexExecution] === true;

  const catalogModelOrder = new Map(
    catalog.models.map((entry) => {
      return [entry.model, entry.sortOrder] as const;
    }),
  );
  const rank = (model: string | null): number => {
    if (model === null || isAutoSelectedModel(model)) {
      return Number.MIN_SAFE_INTEGER;
    }
    return catalogModelOrder.get(model) ?? Number.MAX_SAFE_INTEGER;
  };
  const sortedAvailable = [...available.models].sort((left, right) => {
    return rank(left.model) - rank(right.model);
  });

  const models = sortedAvailable.flatMap((runModel) => {
    const projected = projectMockRunModel(runModel, catalog, codexExecution);
    return projected ? [projected] : [];
  });

  return {
    preference: {
      selectedModel: preference.selectedModel,
      serviceTier: preference.serviceTier,
      modelSettings: preference.modelSettings,
      selectedImageModel: preference.selectedImageModel,
      ...(preference.updatedAt !== null
        ? { updatedAt: preference.updatedAt }
        : {}),
    },
    models,
  };
}

export const apiModelsV2Handlers = [
  mockApi(modelsV2Contract.list, ({ respond }) => {
    return respond(200, buildMockV2ModelsResponse());
  }),
];
