import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { computed } from "ccstate";

import { featureSwitches$ } from "../external/feature-switch.ts";

export const peopleCampaignEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.PeopleCampaign];
});
