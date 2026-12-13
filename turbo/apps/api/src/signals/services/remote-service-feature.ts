import { computed } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { organizationAuthContext$ } from "../auth/auth-context";
import { createUserFeatureSwitchContext } from "./feature-switches.service";
const context$ = createUserFeatureSwitchContext(organizationAuthContext$);
export const servicePermissionsEnabled$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.RemoteServicePermissions,
    await get(context$),
  );
});

export const remoteHostStatusEnabled$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.RemoteHostStatus,
    await get(context$),
  );
});

export const remoteSharingEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.RemoteSharing, await get(context$));
});

export const webTerminalEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.WebTerminal, await get(context$));
});

export const nodeWebRtcEnabled$ = computed(async (get) => {
  return isFeatureEnabled(FeatureSwitchKey.NodeWebRtc, await get(context$));
});

export const nodeOwnerAccessEnabled$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.NodeOwnerAccess,
    await get(context$),
  );
});
