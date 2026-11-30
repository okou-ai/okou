import { computed } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  featureSwitchDefault,
  featureSwitches$,
} from "../external/feature-switch.ts";

export const worksChannelCards$ = computed(async (get) => {
  return (
    (await get(featureSwitches$))[FeatureSwitchKey.WorksChannelCards] === true
  );
});

/** `worksChannelCards$` before it resolves: the repository default. */
export const worksChannelCardsDefault = featureSwitchDefault(
  FeatureSwitchKey.WorksChannelCards,
);
