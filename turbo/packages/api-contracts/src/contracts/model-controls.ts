import { array, object } from "zod";
import { initContract } from "./base";
import {
  availableRunModelsResponseSchema,
  modelProviderResponseSchema,
} from "./model-providers";
import { modelsV2Contract } from "./models";
import {
  personalModelProviderAccountsByIdContract,
  personalSubscriptionsContract,
} from "./personal-model-providers";
import { runModelsMainContract } from "./run-models";
import { thirdPartySubscriptionsMainContract } from "./third-party-subscriptions";

// CLI and scoped MCP readers still share some endpoints with legacy clients
// that have narrower subscription and run-model enums.
const { get } = personalSubscriptionsContract;
const { activate } = personalModelProviderAccountsByIdContract;
const { list: subscriptions } = thirdPartySubscriptionsMainContract;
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
  models: modelsV2Contract.list,
  runModels: {
    ...runModels,
    responses: {
      ...runModels.responses,
      200: availableRunModelsResponseSchema,
    },
  },
});
