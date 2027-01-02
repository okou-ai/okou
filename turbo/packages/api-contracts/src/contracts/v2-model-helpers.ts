import type { PersonalSubscriptionProviderType } from "./model-provider-types";
import type {
  V2ModelAvailability,
  V2ModelItem,
  V2ModelProvider,
  V2ModelTier,
} from "./models";

export function v2ModelAvailability(
  model: Pick<V2ModelItem, "availability">,
): V2ModelAvailability {
  return model.availability ?? "available";
}

export function isV2ModelAvailable(
  model: Pick<V2ModelItem, "availability">,
): boolean {
  return v2ModelAvailability(model) === "available";
}

export function isV2ModelConfigurable(
  model: Pick<V2ModelItem, "availability">,
): boolean {
  return v2ModelAvailability(model) !== "plan_restricted";
}

export function v2ModelSupportsTier(
  model: Pick<V2ModelItem, "tiers">,
  tier: V2ModelTier,
): boolean {
  return model.tiers?.includes(tier) ?? false;
}

export function v2ModelProviderToSubscriptionType(
  provider: V2ModelProvider,
): PersonalSubscriptionProviderType | null {
  switch (provider) {
    case "claude":
      return "claude-code-oauth-token";
    case "codex":
      return "codex-oauth-token";
    case "antigravity":
    case "grok":
      return provider;
    case "built-in":
      return null;
  }
}

export function subscriptionTypeToV2ModelProvider(
  type: PersonalSubscriptionProviderType,
): Exclude<V2ModelProvider, "built-in"> {
  switch (type) {
    case "claude-code-oauth-token":
      return "claude";
    case "codex-oauth-token":
      return "codex";
    case "antigravity":
    case "grok":
      return type;
  }
}
