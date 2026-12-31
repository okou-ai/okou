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
export function retiredIosRoutes(build: Build): string[] {
  if (
    build.build !== usage435.build ||
    build.version !== usage435.version ||
    build.commit !== usage435.commit
  )
    return [];
  return [
    // Clients through 0.155.0 can still follow old approval links. They
    // handle the router's 404. Wallet polls instead need 403 and stay bound.
    "DELETE /api/chat-threads/:id/connector-selections",
    "DELETE /api/chat-threads/:threadId/remote-access/:protocol/:connectionId",
    "DELETE /api/ios-live-activities",
    "GET /api/artifact-mention-candidates",
    "GET /api/artifacts/catalog",
    "GET /api/browser/authorization-requests/:requestToken",
    "GET /api/chat-connector-overview",
    "GET /api/chat-connector-overview/target",
    "GET /api/chat-threads/:id/connector-selections",
    "GET /api/chat-threads/:threadId/artifacts",
    "GET /api/chat-threads/:threadId/connector-access",
    "GET /api/chat-threads/:threadId/remote-access",
    "GET /api/computer-use/authorization-requests/:requestToken",
    "GET /api/computer-use/shell/authorizations/:id",
    "GET /api/connector-account-access/defaults",
    "GET /api/mcp-connectors/tools/form",
    "GET /api/ssh/authorizations/:id",
    "GET /api/vnc/authorizations/:id",
    "GET /api/vnc/connections",
    "POST /api/browser/authorization-requests/:requestToken/apply",
    "POST /api/chat-threads/:id/computer-use-host",
    "POST /api/chat-threads/:threadId/connector-account-approval",
    "POST /api/chat-threads/:threadId/member-connector-account-approval",
    "POST /api/chat-threads/:threadId/remote-connection-approval",
    "POST /api/computer-use/authorization-requests/:requestToken/apply",
    "POST /api/computer-use/shell/authorizations/:id/approve",
    "POST /api/computer-use/shell/authorizations/:id/deny",
    "POST /api/computer-use/shell/authorizations/:id/revoke",
    "POST /api/connector-account-access/:connectionId/approve",
    "POST /api/ios-live-activities",
    "POST /api/ios-notifications/prefetch",
    "POST /api/mcp-connectors/tools/answer",
    "POST /api/node-tunnel/pair-stream",
    "POST /api/remote-devices/batch-approval",
    "POST /api/ssh/authorizations/:id/approve",
    "POST /api/ssh/authorizations/:id/revoke",
    "POST /api/vnc/authorizations/:id/approve",
    "POST /api/vnc/authorizations/:id/revoke",
    "PUT /api/chat-threads/:id/connector-selections",
    "PUT /api/chat-threads/:threadId/connector-access/:connectionId",
    "PUT /api/chat-threads/:threadId/connector-current",
    "PUT /api/chat-threads/:threadId/remote-access/:protocol/:connectionId",
    "PUT /api/connector-account-access/:connectionId/default-enabled",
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
    iosRetiredRoutes: verifiedIosRetirements(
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

// The minimum must already be deployed before the pre-launch proof applies.
function verifiedIosRetirements(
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
  return retiredIosRoutes(iosBuildIdentitySchema.parse(submission));
}
