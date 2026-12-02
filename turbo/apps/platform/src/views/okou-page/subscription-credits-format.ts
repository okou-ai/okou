import type { ModelProviderResponse } from "@okouai/api-contracts/contracts/model-providers";
import { i18n } from "../../i18n/index.ts";

/** Number formatters for {@link formatSubscriptionCredits}. */
interface SubscriptionCreditsFormats {
  readonly number: Intl.NumberFormat;
  readonly twoDecimalMax: Intl.NumberFormat;
}

/** Missing snapshots are unsupported/disabled; null snapshots are unavailable. */
export function formatSubscriptionCredits(
  {
    type,
    subscriptionCredits: credits,
  }: Pick<ModelProviderResponse, "type" | "subscriptionCredits">,
  formats: SubscriptionCreditsFormats,
): {
  label: string;
  value: string;
  text: string;
} | null {
  if (
    credits === undefined ||
    (type !== "codex-oauth-token" && type !== "claude-code-oauth-token")
  ) {
    return null;
  }
  const provider = type === "codex-oauth-token" ? "ChatGPT" : "Claude";
  const label = i18n.t(
    ($) => {
      return $.settings.models.personal.creditsLabel;
    },
    { provider },
  );
  const value = credits?.unlimited
    ? i18n.t(($) => {
        return $.settings.models.personal.creditsUnlimited;
      })
    : credits === null || credits.balance === null
      ? "—"
      : credits.balance > 0 && credits.balance < 0.01
        ? `< ${formats.number.format(0.01)}`
        : formats.twoDecimalMax.format(credits.balance);
  const text = i18n.t(
    ($) => {
      return $.settings.models.personal.creditsBalance;
    },
    { provider, value },
  );
  return { label, value, text };
}
