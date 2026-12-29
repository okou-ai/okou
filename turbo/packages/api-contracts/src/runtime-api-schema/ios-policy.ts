import { strictObject } from "zod";
import {
  type IosCompatibilityPolicy,
  iosBuildIdentitySchema,
  iosCompatibilityPolicySchema,
} from "../contracts/ios-client-compatibility";
import { compareVersions, parseStableVersion } from "./gate";

const availabilitySchema = strictObject({
  "app-store": iosBuildIdentitySchema
    .extend({ publishedVersion: iosBuildIdentitySchema.shape.version })
    .optional(),
  testflight: iosBuildIdentitySchema.optional(),
});

export function iosFloorAbove(floor: string | null, version: string): boolean {
  if (floor === null) return false;
  const minimum = parseStableVersion(floor);
  const target = parseStableVersion(version);
  if (!minimum || !target)
    throw new Error("Expected validated stable iOS versions");
  return compareVersions(minimum, target) > 0;
}

export function iosGatePolicy(
  currentInput: unknown,
  baseInput: unknown,
  availabilityInput: unknown,
  unusedRoutes?: readonly string[],
) {
  const current = iosCompatibilityPolicySchema.parse(currentInput);
  const base = iosCompatibilityPolicySchema.parse(baseInput);
  const available = availabilitySchema.parse(availabilityInput);
  const errors: string[] = [];
  const store = current.appStoreMinimumSupportedVersion;
  const beta = current.testFlightMinimumSupportedVersion;

  if (
    store !== null &&
    store !== base.appStoreMinimumSupportedVersion &&
    store !== available["app-store"]?.version
  ) {
    errors.push(
      `App Store minimum ${store} needs public release verification for that exact marketing version.`,
    );
  }
  if (store !== null && (beta === null || iosFloorAbove(store, beta))) {
    errors.push("TestFlight minimum must be at least the App Store minimum.");
  }
  if (beta !== base.testFlightMinimumSupportedVersion) {
    if (
      beta === null ||
      iosFloorAbove(base.testFlightMinimumSupportedVersion, beta)
    ) {
      errors.push("The TestFlight minimum may only rise.");
    } else if (
      !available.testflight ||
      iosFloorAbove(beta, available.testflight.version)
    ) {
      errors.push(
        `TestFlight minimum ${beta} needs a verified, currently installable TestFlight replacement.`,
      );
    }
  }

  return {
    iosRetiredRoutes: retiredRoutesForBuild325(
      current,
      base,
      available["app-store"] !== undefined,
      unusedRoutes,
    ),
    iosAppStoreFloor: {
      floor: store,
      baseFloor: base.appStoreMinimumSupportedVersion,
    },
    iosAppStorePublishedVersion: available["app-store"]?.publishedVersion,
    iosPolicyErrors: errors,
  };
}

// No App Store release preceded build 325. Remove these proofs with its audit.
function retiredRoutesForBuild325(
  current: IosCompatibilityPolicy,
  base: IosCompatibilityPolicy,
  hasPublicRelease: boolean,
  unusedRoutes?: readonly string[],
): string[] {
  const beta = current.testFlightMinimumSupportedVersion;
  if (
    !unusedRoutes ||
    current.appStoreMinimumSupportedVersion !== null ||
    base.appStoreMinimumSupportedVersion !== null ||
    base.testFlightMinimumSupportedVersion !== beta
  )
    return [];

  // Build 325 predates this route. TestFlight 0.139.0 uses workspace search.
  if (beta === "0.139.0" && !hasPublicRelease) {
    return ["GET /api/chat-threads/:id/artifact-mention-candidates"];
  }
  if (beta !== "0.105.0") return [];
  return [
    "GET /api/remote-devices",
    "POST /api/remote-devices",
    "POST /api/chat-threads/:threadId/remote-device-approval",
    "PUT /api/remote-devices/:deviceId/channels/:kind/:channelId",
    "PUT /api/remote-devices/:deviceId/connections/:kind/:connectionId",
    "GET /api/user-preferences",
  ].filter((route) => {
    return unusedRoutes.includes(route);
  });
}
