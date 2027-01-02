import {
  getModelProviderPresentationLabel,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  v2ModelAvailability,
  v2ModelProviderToSubscriptionType,
  type V2ModelItem,
} from "@okouai/api-contracts/contracts/models";

type ModelProviderRouteKind = "built-in" | "subscription";

export function getModelProviderRouteKind(
  runModel: V2ModelItem,
): ModelProviderRouteKind {
  return runModel.provider === "built-in" ? "built-in" : "subscription";
}

export function getModelProviderTypeLabel(type: ModelProviderType): string {
  return getModelProviderPresentationLabel(type);
}

export function formatModelProviderRoute(runModel: V2ModelItem): string {
  const kind = getModelProviderRouteKind(runModel);
  const providerType: ModelProviderType =
    runModel.provider === "built-in"
      ? "built-in"
      : (v2ModelProviderToSubscriptionType(runModel.provider) ?? "built-in");
  const label = getModelProviderTypeLabel(providerType);
  return `${kind} (${label}; ${providerType})`;
}

export function formatModelEfforts(model: V2ModelItem): string {
  return model.efforts?.length ? model.efforts.join(", ") : "none";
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
