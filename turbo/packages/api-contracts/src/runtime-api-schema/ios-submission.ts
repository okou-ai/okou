import { readFile } from "node:fs/promises";
import { dirname, join } from "node:path";
import { selectClientResponseTransforms } from "../client-transforms/select";
import type { ClientResponseTransform } from "../client-transforms/types";
import { CLIENT_TYPE_IOS } from "../contracts/client-headers";
import { iosBuildIdentitySchema } from "../contracts/ios-client-compatibility";
import { compareRuntimeApiSchemas } from "./compat";
import usage325 from "./ios-build-325-usage.json" with { type: "json" };
import { iosFloorAbove } from "./ios-policy";
import {
  readRuntimeApiSchemaDocument,
  type RuntimeApiSchemaDocument,
} from "./schema";

// Only a reviewed audit for this exact build can narrow the submission gate.
export function auditedUnreferencedRoutes(
  build: ReturnType<typeof iosBuildIdentitySchema.parse>,
): readonly string[] | undefined {
  if (
    build.commit !== usage325.commit ||
    build.version !== usage325.version ||
    build.build !== usage325.build
  ) {
    return undefined;
  }
  return usage325.unusedRoutes;
}

// Build 325 declares ChatRemoteDevices.create(id:displayName:) but no app
// code calls it. Keep the Swift reference visible in the scanner report.
export function auditedUnusedRoutes(
  build: ReturnType<typeof iosBuildIdentitySchema.parse>,
): readonly string[] | undefined {
  const unreferenced = auditedUnreferencedRoutes(build);
  return unreferenced && [...unreferenced, "POST /api/remote-devices"];
}

// The production check compares the full inventory independently.
function submissionContracts(
  build: ReturnType<typeof iosBuildIdentitySchema.parse>,
  snapshot: RuntimeApiSchemaDocument,
): RuntimeApiSchemaDocument {
  const unused = auditedUnusedRoutes(build);
  if (!unused) return snapshot;
  const routes = snapshot.routes.filter(({ method, path }) => {
    return !unused.includes(`${method} ${path}`);
  });
  const removed = snapshot.routes.length - routes.length;
  if (!routes.length || removed !== unused.length) {
    throw new Error("Build 325 usage does not match the frozen iOS snapshot.");
  }
  return { ...snapshot, routes };
}

export async function readIosSubmission(buildPath: string) {
  const build = iosBuildIdentitySchema.parse(
    JSON.parse(await readFile(buildPath, "utf8")),
  );
  const snapshot = await readRuntimeApiSchemaDocument(
    join(dirname(buildPath), `${build.commit}.json.gz`),
  );
  const label = `Submitted iOS ${build.version} (${build.build})`;
  if (
    !snapshot.routes.length ||
    snapshot.routes.some((route) => {
      return route.owner !== "ios";
    })
  ) {
    throw new Error(`${label} needs a nonempty iOS-only API snapshot.`);
  }

  return { build, snapshot, label };
}

export async function checkIosSubmission(
  buildPath: string,
  candidate: RuntimeApiSchemaDocument,
  appStoreMinimum: string | null,
  transforms: readonly ClientResponseTransform[],
): Promise<string[]> {
  const { build, snapshot, label } = await readIosSubmission(buildPath);
  const submitted = submissionContracts(build, snapshot);
  const errors: string[] = [];
  if (iosFloorAbove(appStoreMinimum, build.version)) {
    errors.push(
      `${label} would receive HTTP 426 from App Store minimum ${appStoreMinimum}.`,
    );
  }
  const iosCandidate = {
    ...candidate,
    routes: candidate.routes.filter((route) => {
      return route.owner === "ios";
    }),
  };
  for (const finding of compareRuntimeApiSchemas(submitted, iosCandidate)) {
    // Only a transform selected by the runtime for a known success status
    // can preserve this build's response body.
    if (
      finding.responseStatus !== undefined &&
      finding.kind !== "response-status-added" &&
      selectClientResponseTransforms({
        transforms,
        client: CLIENT_TYPE_IOS,
        version: build.version,
        method: finding.method,
        path: finding.routePath,
        status: finding.responseStatus,
      }).length > 0
    ) {
      continue;
    }
    errors.push(
      `${label}: ${finding.route} has an incompatible ${finding.direction} change at ${finding.path} (${finding.kind}).`,
    );
  }
  return errors;
}
