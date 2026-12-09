import type { V2ModelItem } from "@okouai/api-contracts/contracts/models";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { numberFormat$ } from "../../../signals/locale-formatters.ts";

/** Fast consumes the selected personal subscription's usage allowance. */
export function ModelFastImpact({ runModel }: { runModel: V2ModelItem }) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  if (runModel.fastMultiplier === undefined || runModel.provider !== "codex") {
    return t(($) => {
      return $.settings.models.picker.fastImpact.providerUsage;
    });
  }
  return t(
    ($) => {
      return $.settings.models.picker.fastImpact.subscriptionUsage;
    },
    {
      multiplier: numberFormat.format(runModel.fastMultiplier),
    },
  );
}
