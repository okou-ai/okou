import type { ModelPriceTier } from "@okouai/api-contracts/contracts/model-price-tiers";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import type { GrokAccount } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import { i18n } from "../../../../i18n/index.ts";

export function grokAccountsCard(
  accounts: readonly GrokAccount[] | undefined,
  canAdd: boolean,
) {
  return accounts && (canAdd || accounts.length > 0)
    ? { accounts, canAdd }
    : null;
}

export function personalProviderTitle(
  type: ModelProviderResponse["type"] | "grok",
): string {
  switch (type) {
    case "codex-oauth-token": {
      return i18n.t(($) => {
        return $.settings.models.personal.codexTitle;
      });
    }
    case "claude-code-oauth-token": {
      return i18n.t(($) => {
        return $.settings.models.personal.claudeTitle;
      });
    }
    case "grok": {
      return i18n.t(($) => {
        return $.settings.models.personal.grokTitle;
      });
    }
    case "antigravity": {
      return i18n.t(($) => {
        return $.settings.models.antigravity.title;
      });
    }
    default: {
      return i18n.t(($) => {
        return $.settings.models.personal.disconnectAccount;
      });
    }
  }
}

/**
 * Media tiers (see `IMAGE_MODEL_PRICE_TIER`) compare one generation against
 * the others in the same category, so they read as cost per artifact.
 */
export function getMediaModelPriceTierLabel(tier: ModelPriceTier): string {
  switch (tier) {
    case "$": {
      return i18n.t(($) => {
        return $.settings.models.picker.generationPriceTiers.lowest;
      });
    }
    case "$$": {
      return i18n.t(($) => {
        return $.settings.models.picker.generationPriceTiers.typical;
      });
    }
    case "$$$": {
      return i18n.t(($) => {
        return $.settings.models.picker.generationPriceTiers.higher;
      });
    }
    case "$$$$": {
      return i18n.t(($) => {
        return $.settings.models.picker.generationPriceTiers.highest;
      });
    }
  }
}
