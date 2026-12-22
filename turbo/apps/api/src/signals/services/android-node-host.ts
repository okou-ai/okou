import {
  NODE_ANDROID_CAPABILITY,
  NODE_SERVICE_CAPABILITY,
  NODE_TUNNEL_V3_CAPABILITY,
  NODE_V3_PRESENCE,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { androidVersionSchema } from "@okouai/api-contracts/validators/android-version";
import type { ComputerUsePermissions } from "@okouai/db/jsonb-contracts/computer-use-host";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { sql } from "drizzle-orm";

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
