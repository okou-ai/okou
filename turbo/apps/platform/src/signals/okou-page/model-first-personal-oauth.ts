import { isV2ModelAvailable } from "@okouai/api-contracts/contracts/v2-model-helpers";
import { command } from "ccstate";
import {
  findUserModel,
  userModelAllowedForPlan,
  userModels$,
} from "../external/user-models.ts";

export const selectedModelAvailable$ = command(
  async (
    { get },
    selectedModel: string | null,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const models = await get(userModels$);
    signal.throwIfAborted();
    const runModel = findUserModel(models, selectedModel);
    return (
      runModel !== undefined &&
      isV2ModelAvailable(runModel) &&
      userModelAllowedForPlan(runModel)
    );
  },
);
