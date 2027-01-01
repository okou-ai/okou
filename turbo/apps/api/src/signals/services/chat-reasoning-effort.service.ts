import type { CodexServiceTier } from "@okouai/api-contracts/contracts/chat-threads";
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
import {
  pinSupportsServiceTier,
  unsupportedCodexServiceTier,
  type ModelFirstPin,
} from "./model-selection.service";

export interface ResolvedChatModelSettings {
  readonly selectedModel: string;
  readonly codexServiceTier: CodexServiceTier | null;
  readonly reasoningEffort: ReasoningEffort | undefined;
  readonly modelSettings: ModelSettings;
  readonly modelSettingsPatch: ModelSettingsPatch | undefined;
}

/** Validate overrides against the final model and provider, including replacements. */
export function resolveChatModelSettings(args: {
  readonly catalog: ModelCatalog;
  readonly pin: ModelFirstPin;
  readonly codexServiceTier: CodexServiceTier | null;
  readonly storedTier?: boolean;
  readonly modelSettings: ModelSettings;
  readonly requested?: ReasoningEffort;
}): ResolvedChatModelSettings | ReturnType<typeof badRequestMessage> {
  const { selectedModel, modelProviderType } = args.pin;
  let { codexServiceTier } = args;
  if (
    codexServiceTier !== null &&
    !pinSupportsServiceTier(args.catalog, args.pin, codexServiceTier)
  ) {
    // Old threads can retain Fast after the route stops offering it.
    if (!args.storedTier || codexServiceTier !== "fast") {
      return unsupportedCodexServiceTier(codexServiceTier);
    }
    codexServiceTier = null;
  }
  if (
    args.requested !== undefined &&
    !isCatalogRouteEffortSupported(
      args.catalog,
      selectedModel,
      args.requested,
      modelProviderType,
    )
  ) {
    return badRequestMessage(
      "Reasoning effort is not supported by the selected model",
    );
  }
  const modelSettingsPatch =
    args.requested !== undefined
      ? { model: selectedModel, effort: args.requested }
      : undefined;
  const modelSettings = modelSettingsPatch
    ? withModelReasoningEffort(args.modelSettings, modelSettingsPatch)
    : args.modelSettings;
  return {
    selectedModel,
    codexServiceTier,
    reasoningEffort:
      args.requested ??
      catalogModelReasoningEffort(
        args.catalog,
        selectedModel,
        modelSettings,
        modelProviderType,
      ),
    modelSettings,
    modelSettingsPatch,
  };
}
