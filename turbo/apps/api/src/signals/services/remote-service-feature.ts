import { computed } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { organizationAuthContext$ } from "../auth/auth-context";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
const context$ = createUserFeatureSwitchContext(organizationAuthContext$);
export const webTerminalEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.WebTerminal, await get(context$));
});

export const nodeWebRtcEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.NodeWebRtc, await get(context$));
});
