import {
  isAndroidHost,
  NODE_ANDROID_CAPABILITY,
  NODE_SERVICE_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
  NODE_V3_PRESENCE,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { androidVersionSchema } from "@okouai/api-contracts/validators/android-version";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ComputerUsePermissions } from "@okouai/db/jsonb-contracts/computer-use-host";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { command } from "ccstate";
import { sql } from "drizzle-orm";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import type { RemoteDeviceOwner } from "./remote-device-access";

const androidProfile = Object.freeze([
  NODE_ANDROID_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
  NODE_V3_PRESENCE,
  NODE_SERVICE_CAPABILITY,
]);

export function validAndroidHost(params: {
  readonly supportedCapabilities: readonly string[];
  readonly appVersion: string;
  readonly permissions: ComputerUsePermissions;
}) {
  const { supportedCapabilities, permissions } = params;
  return (
    androidVersionSchema.safeParse(params.appVersion).success &&
    new Set(supportedCapabilities).size === androidProfile.length &&
    androidProfile.every((capability) => {
      return supportedCapabilities.includes(capability);
    }) &&
    !permissions.accessibility &&
    !permissions.screenRecording &&
    permissions.automation?.chrome.status !== "granted" &&
    permissions.automation?.safari.status !== "granted"
  );
}

export function androidHostCondition() {
  return sql`${computerUseHosts.supportedCapabilities} @> jsonb_build_array(${NODE_ANDROID_CAPABILITY}::text)`;
}

/** Only consult rollout overrides for owners with an Android host. */
export const androidNodeEnabled$ = command(
  async ({ set }, owner: RemoteDeviceOwner, signal: AbortSignal) => {
    const context = await set(
      loadUserFeatureSwitchContext$,
      owner.orgId,
      owner.userId,
      signal,
    );
    return isFeatureEnabled(FeatureSwitchKey.AndroidNodeHost, context);
  },
);

export const visibleHost$ = command(
  async (
    { set },
    host: RemoteDeviceOwner & { supportedCapabilities: readonly string[] },
    signal: AbortSignal,
  ) => {
    return (
      !isAndroidHost(host.supportedCapabilities) ||
      (await set(androidNodeEnabled$, host, signal))
    );
  },
);
