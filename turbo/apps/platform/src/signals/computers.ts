import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { computed } from "ccstate";
import { featureSwitches$ } from "./external/feature-switch.ts";
import { ROUTES } from "./route-paths.ts";

export const computersEnabled$ = computed(async (get) => {
  return (await get(featureSwitches$))[FeatureSwitchKey.Computers];
});

export const computerDirectoryPath$ = computed(async (get) => {
  return (await get(computersEnabled$)) ? ROUTES.computers : ROUTES.connectors;
});
