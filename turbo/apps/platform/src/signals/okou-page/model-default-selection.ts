import type {
  V2ModelItem,
  V2ModelsResponse,
  V2ModelTier,
} from "@okouai/api-contracts/contracts/models";
import {
  isV2ModelConfigurable,
  v2ModelSupportsTier,
} from "@okouai/api-contracts/contracts/v2-model-helpers";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { command } from "ccstate";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import {
  findUserModel,
  userModelAllowedForPlan,
  userModels$,
} from "../external/user-models.ts";
import { withChatModelSettings } from "./model-reasoning-effort.ts";
import { openSettingsBillingPlansDialog$ } from "./settings/settings-dialog.ts";

/** Whether the selected subscription model offers the service tier. */
export function isServiceTierAvailableForSelection(params: {
  readonly models: V2ModelsResponse | null | undefined;
  readonly selectedModel: string | null | undefined;
  readonly tier: V2ModelTier;
}): boolean {
  const runModel = findUserModel(params.models, params.selectedModel);
  // Availability can change without changing this model's Fast capability.
  // Preserve the saved choice through reconnect and plan restrictions; send
  // readiness and admission own whether it can run now.
  return runModel !== undefined && v2ModelSupportsTier(runModel, params.tier);
}

/** Whether a configurable model row offers the Fast (priority) toggle. */
export function isRunModelFastModeAvailable(
  runModel: V2ModelItem | undefined,
): boolean {
  return (
    !!runModel &&
    !isAutoSelectedModel(runModel.id) &&
    isV2ModelConfigurable(runModel) &&
    v2ModelSupportsTier(runModel, "priority")
  );
}

export function isCodexFastModeAvailableForSelection(params: {
  readonly models: V2ModelsResponse | null | undefined;
  readonly selectedModel: string | null | undefined;
}): boolean {
  return isServiceTierAvailableForSelection({ ...params, tier: "priority" });
}

function hasUsableModelRoute(
  models: V2ModelsResponse | null | undefined,
  model: string | null,
): boolean {
  if (!models || model === null || isAutoSelectedModel(model)) {
    return true;
  }
  // A plan-restricted route stays selected so the composer can offer the
  // upgrade instead of silently switching models.
  return findUserModel(models, model) !== undefined;
}

/**
 * Default for a new chat: the member's saved preference when its route is
 * usable, otherwise Auto. Null until `GET /api/v2/models` loads.
 */
export function resolveDefaultModelSelection(
  userModels: V2ModelsResponse | null | undefined,
): ModelProviderSelection | null {
  if (!userModels) {
    return null;
  }
  const userSelection = resolveModelFirstStoredUserSelection(userModels);
  if (
    userSelection &&
    hasUsableModelRoute(userModels, userSelection.selectedModel)
  ) {
    return userSelection;
  }
  return {
    selectedModel: null,
    modelSettings: userModels.preference.modelSettings,
  };
}

export function resolveModelFirstStoredUserSelection(
  userModels: V2ModelsResponse | null | undefined,
): ModelProviderSelection | null {
  if (!userModels) {
    return null;
  }
  const { preference } = userModels;
  const rawModel = preference.selectedModel;
  const selectedModel =
    rawModel === null || isAutoSelectedModel(rawModel) ? null : rawModel;
  const userSelection: ModelProviderSelection = {
    selectedModel,
    modelSettings: preference.modelSettings,
  };
  if (
    preference.serviceTier === "priority" &&
    isCodexFastModeAvailableForSelection({
      models: userModels,
      selectedModel,
    })
  ) {
    return { ...userSelection, codexServiceTier: "fast" };
  }
  return userSelection;
}

export const selectExplicitModel$ = command(
  async (
    { set },
    params: {
      selection: ModelProviderSelection | null;
      previousSelection: ModelProviderSelection | null;
    },
    signal: AbortSignal,
  ) => {
    const result = await set(resolveExplicitModelSelection$, params, signal);
    if (result.kind === "compare-plans") {
      await set(openSettingsBillingPlansDialog$, "model_selection", signal);
    }
    return result;
  },
);

type ExplicitModelSelectionResult =
  | { kind: "compare-plans" }
  | { kind: "select"; selection: ModelProviderSelection | null };

const resolveExplicitModelSelection$ = command(
  async (
    { get },
    params: {
      selection: ModelProviderSelection | null;
      previousSelection: ModelProviderSelection | null;
    },
    signal: AbortSignal,
  ): Promise<ExplicitModelSelectionResult> => {
    const models = await get(userModels$);
    signal.throwIfAborted();
    const selectedRunModel = findUserModel(
      models,
      params.selection?.selectedModel,
    );
    if (
      selectedRunModel !== undefined &&
      !userModelAllowedForPlan(selectedRunModel)
    ) {
      return { kind: "compare-plans" };
    }
    return {
      kind: "select",
      selection: withChatModelSettings(
        params.selection,
        params.previousSelection,
      ),
    };
  },
);
