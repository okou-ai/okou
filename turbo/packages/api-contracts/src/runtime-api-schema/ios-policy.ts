import { strictObject } from "zod";
import {
  type IosCompatibilityPolicy,
  iosBuildIdentitySchema,
  iosCompatibilityPolicySchema,
} from "../contracts/ios-client-compatibility";
import { compareVersions, parseStableVersion } from "./gate";
import usage435 from "./ios-build-435-usage.json" with { type: "json" };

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

type Build = ReturnType<typeof iosBuildIdentitySchema.parse>;

// Remove this audit with the 435 pin. Other unreferenced routes stay protected.
export function retiredComposerRoutes(build: Build): string[] {
  if (
    build.build !== usage435.build ||
    build.version !== usage435.version ||
    build.commit !== usage435.commit
  )
    return [];
  return [
    "GET /api/voice-io/quota",
    "POST /api/voice-io/transcribe/segment",
    "POST /api/voice-io/polish/segments",
  ].filter((route) => {
    return usage435.unreferencedRoutes.includes(route);
  });
}

export function iosGatePolicy(
  currentInput: unknown,
  baseInput: unknown,
  availabilityInput: unknown,
  submissionInput?: unknown,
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
    iosRetiredComposerRoutes: verifiedComposerRetirements(
      current,
      base,
      available,
      submissionInput,
    ),
    iosAppStoreFloor: {
      floor: store,
      baseFloor: base.appStoreMinimumSupportedVersion,
    },
    iosAppStorePublishedVersion: available["app-store"]?.publishedVersion,
    iosPolicyErrors: errors,
  };
}

// The 0.153.0 through 0.156.0 clients all upload packets. The minimum must
// already be deployed before this pre-launch proof can apply.
function verifiedComposerRetirements(
  current: IosCompatibilityPolicy,
  base: IosCompatibilityPolicy,
  available: ReturnType<typeof availabilitySchema.parse>,
  submission: unknown,
): string[] {
  if (
    current.appStoreMinimumSupportedVersion !== null ||
    base.appStoreMinimumSupportedVersion !== null ||
    available["app-store"] ||
    current.testFlightMinimumSupportedVersion !== "0.153.0" ||
    base.testFlightMinimumSupportedVersion !== "0.153.0" ||
    submission === undefined
  )
    return [];
  return retiredComposerRoutes(iosBuildIdentitySchema.parse(submission));
}
