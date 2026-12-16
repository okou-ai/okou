import {
  withModelReasoningEffort,
  type ModelSettings,
  type ModelSettingsPatch,
  type ReasoningEffort,
} from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { badRequestMessage } from "../../lib/error";
import type { ModelCatalog } from "./model-catalog.service";
import {
  catalogModelReasoningEffort,
  isCatalogRouteEffortSupported,
} from "./model-route-capabilities.service";

/**
 * Accept a requested effort only when the model's catalog route lists it; the
 * saved preference falls back to the route's default effort.
 */
export function resolveChatReasoningEffort(args: {
  readonly catalog: ModelCatalog;
  readonly selectedModel: string | null;
  /** The selected route's provider type, when the caller resolved it. */
  readonly modelProviderType?: string | null;
  readonly modelSettings?: ModelSettings | null;
  readonly requested?: ReasoningEffort;
}):
  | {
      readonly reasoningEffort: ReasoningEffort | undefined;
      readonly modelSettings: ModelSettings;
      readonly modelSettingsPatch: ModelSettingsPatch | undefined;
    }
  | ReturnType<typeof badRequestMessage> {
  const storedSettings = args.modelSettings ?? {};
  if (
    args.requested !== undefined &&
    !isCatalogRouteEffortSupported(
      args.catalog,
      args.selectedModel,
      args.requested,
      args.modelProviderType,
    )
  ) {
    return badRequestMessage(
      "Reasoning effort is not supported by the selected model",
    );
  }
  const modelSettingsPatch =
    args.requested !== undefined && args.selectedModel
      ? { model: args.selectedModel, effort: args.requested }
      : undefined;
  const modelSettings = modelSettingsPatch
    ? withModelReasoningEffort(storedSettings, modelSettingsPatch)
    : storedSettings;
  return {
    reasoningEffort: catalogModelReasoningEffort(
      args.catalog,
      args.selectedModel,
      modelSettings,
      args.modelProviderType,
    ),
    modelSettings,
    modelSettingsPatch,
  };
}
