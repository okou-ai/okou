import { array, object } from "zod";
import { initContract } from "./base";
import {
  availableRunModelsResponseSchema,
  modelProviderResponseSchema,
} from "./model-providers";
import { modelsV2Contract, v2ModelsResponseSchema } from "./models";
import {
  personalModelProviderAccountsByIdContract,
  personalSubscriptionsContract,
} from "./personal-model-providers";
import { runModelsMainContract } from "./run-models";
import { thirdPartySubscriptionsMainContract } from "./third-party-subscriptions";

// Same operations, with the full provider set for CLI and scoped MCP readers.
// Consolidate with the installed session contracts once supported native
// readers accept these enums (#61769, #61895, #61896).
const { get } = personalSubscriptionsContract;
const { activate } = personalModelProviderAccountsByIdContract;
const { list: subscriptions } = thirdPartySubscriptionsMainContract;
const { list: models } = modelsV2Contract;
const { list: runModels } = runModelsMainContract;

export const modelControlsContract = initContract().router({
  get: {
    ...get,
    responses: { ...get.responses, 200: modelProviderResponseSchema },
  },
  activate: {
    ...activate,
    responses: { ...activate.responses, 200: modelProviderResponseSchema },
  },
  subscriptions: {
    ...subscriptions,
    responses: {
      ...subscriptions.responses,
      200: object({ subscriptions: array(modelProviderResponseSchema) }),
    },
  },
  models: {
    ...models,
    responses: { ...models.responses, 200: v2ModelsResponseSchema },
  },
  runModels: {
    ...runModels,
    responses: {
      ...runModels.responses,
      200: availableRunModelsResponseSchema,
    },
  },
});
