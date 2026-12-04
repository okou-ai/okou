import type { ReasoningEffort } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import type {
  V2ModelItem,
  V2ModelsResponse,
} from "@okouai/api-contracts/contracts/models";
import { isV2ModelConfigurable } from "@okouai/api-contracts/contracts/v2-model-helpers";
import type { ModelProviderSelection } from "../../views/okou-page/components/model-provider-picker.tsx";
import { findUserModel } from "../external/user-models.ts";

/**
 * The saved preference of the selected model, independent of the route's
 * current capability; without one the model's server default applies.
 */
export function preferredChatReasoningEffort(
  selection: ModelProviderSelection | null | undefined,
  models?: V2ModelsResponse | null,
): ReasoningEffort | undefined {
  const model = selection?.selectedModel;
  if (!model) {
    return undefined;
  }
  const saved = selection.modelSettings?.[model]?.effort;
  if (saved !== undefined) {
    return saved;
  }
  return findUserModel(models, model)?.defaultEffort;
}

/**
 * Selectable reasoning efforts already narrowed by the server for the caller's
 * execution route.
 */
export function availableChatReasoningEfforts(
  selection: ModelProviderSelection | null | undefined,
  runModel: V2ModelItem | undefined,
): readonly ReasoningEffort[] {
  const model = selection?.selectedModel;
  if (!selection || !model || !runModel || !isV2ModelConfigurable(runModel)) {
    return [];
  }
  return runModel.efforts ?? [];
}

/** Resolve the value this UI can execute without mutating the saved preference. */
export function effectiveChatReasoningEffort(
  selection: ModelProviderSelection | null | undefined,
  runModel: V2ModelItem | undefined,
): ReasoningEffort | undefined {
  const model = selection?.selectedModel;
  if (!selection || !model || !runModel) {
    return undefined;
  }
  const available = availableChatReasoningEfforts(selection, runModel);
  const preferred = preferredChatReasoningEffort(selection);
  if (preferred && available.includes(preferred)) {
    return preferred;
  }
  const defaultEffort = runModel.defaultEffort;
  return defaultEffort !== undefined && available.includes(defaultEffort)
    ? defaultEffort
    : undefined;
}

/**
 * The saved effort a new thread may request: only one the selected route
 * still offers. Otherwise the server applies the route default and keeps the
 * saved preference.
 */
export function requestedNewThreadReasoningEffort(
  selection: ModelProviderSelection | null | undefined,
  runModel: V2ModelItem | undefined,
): ReasoningEffort | undefined {
  const model = selection?.selectedModel;
  const saved = model ? selection.modelSettings?.[model]?.effort : undefined;
  return saved !== undefined &&
    availableChatReasoningEfforts(selection, runModel).includes(saved)
    ? saved
    : undefined;
}

/** Preserve the map across model and Fast changes; never copy one model's effort. */
export function withChatModelSettings(
  selection: ModelProviderSelection | null,
  previous: ModelProviderSelection | null,
) {
  if (!selection) {
    return selection;
  }
  return {
    ...selection,
    modelSettings: selection.modelSettings ?? previous?.modelSettings ?? {},
  };
}
