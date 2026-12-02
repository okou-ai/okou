import type { AvailableRunModel } from "@okouai/api-contracts/contracts/model-providers";
import { getModelRunOptions } from "@okouai/api-contracts/contracts/model-run-options";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { numberFormat$ } from "../../../signals/locale-formatters.ts";

/** Fast consumes the selected personal subscription's usage allowance. */
export function ModelFastImpact({ runModel }: { runModel: AvailableRunModel }) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const route = runModel.memberEffective;
  const fast = getModelRunOptions(runModel.model).fast;
  if (!fast || route.runtimeProviderType !== "codex-oauth-token") {
    return t(($) => {
      return $.settings.models.picker.fastImpact.providerUsage;
    });
  }
  return t(
    ($) => {
      return $.settings.models.picker.fastImpact.subscriptionUsage;
    },
    {
      multiplier: numberFormat.format(fast.chatGptUsageMultiplier),
    },
  );
}
