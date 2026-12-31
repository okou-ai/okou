import type { ModelPriceTier } from "@okouai/api-contracts/contracts/model-price-tiers";
import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import type { GrokAccount } from "@okouai/api-contracts/contracts/third-party-subscriptions";
import type { TFunction } from "i18next";
import { i18n } from "../../../../i18n/index.ts";

export function personalAccountCard<
  T extends ModelProviderResponse | GrokAccount,
>(accounts: readonly T[] | undefined, additionsEnabled: boolean) {
  if (!accounts || (!additionsEnabled && accounts.length === 0)) {
    return null;
  }
  const canAdd =
    additionsEnabled &&
    accounts.every((account) => {
      return (
        "hideAccountIdentity" in account && account.hideAccountIdentity === true
      );
    });
  return { accounts, canAdd };
}

export function personalProviderTitle(
  type: ModelProviderResponse["type"] | "grok",
  t: TFunction<"common"> = i18n.t,
): string {
  switch (type) {
    case "codex-oauth-token": {
      return t(($) => {
        return $.settings.models.personal.codexTitle;
      });
    }
    case "claude-code-oauth-token": {
      return t(($) => {
        return $.settings.models.personal.claudeTitle;
      });
    }
    case "grok": {
      return t(($) => {
        return $.settings.models.personal.grokTitle;
      });
    }
    case "antigravity": {
      return t(($) => {
        return $.settings.models.antigravity.title;
      });
    }
    default: {
      return t(($) => {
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
