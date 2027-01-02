import type { ModelCatalogResponse } from "@okouai/api-contracts/contracts/model-catalog";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import {
  isPersonalSubscriptionProviderType,
  type PersonalSubscriptionProviderType,
} from "@okouai/api-contracts/contracts/model-provider-types";
import type { AvailableRunModel } from "@okouai/api-contracts/contracts/model-providers";
import {
  narrowRouteReasoningEfforts,
  reasoningEffortSchema,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { getModelRunOptions } from "@okouai/api-contracts/contracts/model-run-options";
import {
  subscriptionTypeToV2ModelProvider,
  type V2ModelItem,
  type V2ModelTier,
} from "@okouai/api-contracts/contracts/models";
import {
  AUTO_SELECTED_MODEL,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import { isPiExecutionRoute, piCatalogModel } from "@okouai/core/pi-execution";
import { mockApi } from "../msw-contract.ts";
import {
  getMockModelCatalog,
  mockModelShortName,
} from "./api-model-catalog.ts";
import { getMockAvailableRunModelsResponse } from "./api-run-models.ts";
import { getMockUserModelPreference } from "./api-user-model-preference.ts";

function resolveMockEfforts(params: {
  readonly catalog: ModelCatalogResponse;
  readonly runModel: AvailableRunModel;
  readonly modelId: string;
  readonly providerType: PersonalSubscriptionProviderType;
  readonly route: ModelCatalogResponse["routes"][number] | undefined;
}): {
  readonly efforts: readonly ReasoningEffort[];
  readonly defaultEffort: ReasoningEffort | undefined;
} {
  const { catalog, runModel, modelId, providerType, route } = params;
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
): V2ModelItem | null {
  if (runModel.model === null || isAutoSelectedModel(runModel.model)) {
    return {
      id: AUTO_SELECTED_MODEL,
      name: "Okou",
      shortName: "Okou",
      provider: "built-in",
    };
  }
  const providerType = runModel.memberEffective.providerType;
  if (!isPersonalSubscriptionProviderType(providerType)) {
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
  });
  const tiers = resolveMockTiers(runModel);
  const fastMultiplier = tiers.includes("priority")
    ? getModelRunOptions(runModel.model).fast?.chatGptUsageMultiplier
    : undefined;
  const availability =
    runModel.memberEffective.availability === "available"
      ? undefined
      : runModel.memberEffective.availability;

  const name = catalogEntry?.displayName ?? runModel.modelLabel;
  return {
    id: runModel.model,
    name,
    shortName: mockModelShortName(runModel.model) ?? name,
    provider: subscriptionTypeToV2ModelProvider(providerType),
    ...(availability !== undefined ? { availability } : {}),
    ...(efforts.length > 0 ? { efforts: [...efforts] } : {}),
    ...(defaultEffort !== undefined ? { defaultEffort } : {}),
    ...(tiers.length > 0 ? { tiers } : {}),
    ...(fastMultiplier !== undefined ? { fastMultiplier } : {}),
  };
}

export function buildMockV2ModelsResponse() {
  const catalog = getMockModelCatalog();
  const available = getMockAvailableRunModelsResponse();
  const { updatedAt, ...preference } = getMockUserModelPreference();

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
    const projected = projectMockRunModel(runModel, catalog);
    return projected ? [projected] : [];
  });

  return modelControlsContract.models.responses[200].parse({
    preference: {
      ...preference,
      ...(updatedAt !== null ? { updatedAt } : {}),
    },
    models,
  });
}

export const apiModelsV2Handlers = [
  mockApi(modelControlsContract.models, ({ respond }) => {
    return respond(200, buildMockV2ModelsResponse());
  }),
];
