import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { useLastResolved } from "ccstate-react";

export function useHolidayTemplates() {
  return (
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.HolidayTemplates] ===
    true
  );
}
