import { getModelProviderPresentationLabel } from "@okouai/api-contracts/contracts/model-providers";
import {
  v2ModelAvailability,
  v2ModelProviderToSubscriptionType,
  type V2ModelItem,
} from "@okouai/api-contracts/contracts/models";
import { sameSelectedModel } from "@okouai/core/auto-run-model";
import chalk from "chalk";
import { formatModelSelectionArgument } from "./model-catalog-display";

export function formatModelChoice(
  model: V2ModelItem,
  defaultModel: string | null,
): string {
  const type = v2ModelProviderToSubscriptionType(model.provider) ?? "built-in";
  const kind = type === "built-in" ? "built-in" : "subscription";
  const label = getModelProviderPresentationLabel(type);
  const argument = formatModelSelectionArgument(model.id);
  const marker = sameSelectedModel(model.id, defaultModel) ? " (default)" : "";
  const efforts = model.efforts?.length ? model.efforts.join(", ") : "none";
  return [
    `  - ${model.name} ${chalk.dim(`(${argument})${marker}`)}`,
    `    provider: ${kind} (${label}; ${type})`,
    `    efforts: ${efforts}`,
  ].join("\n");
}

export function formatRunModelStatus(runModel: V2ModelItem): string | null {
  switch (v2ModelAvailability(runModel)) {
    case "available":
      return null;
    case "reconnect_required":
      return "reconnect_required: Reconnect your personal subscription in Settings > Models.";
    case "plan_restricted":
      return "plan_restricted: Review your organization's plan in Billing.";
  }
}
