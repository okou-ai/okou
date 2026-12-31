import { readFile } from "node:fs/promises";
import { dirname, join } from "node:path";
import { selectClientResponseTransforms } from "../client-transforms/select";
import type { ClientResponseTransform } from "../client-transforms/types";
import { CLIENT_TYPE_IOS } from "../contracts/client-headers";
import { iosBuildIdentitySchema } from "../contracts/ios-client-compatibility";
import { compareRuntimeApiSchemas } from "./compat";
import { iosFloorAbove, retiredComposerRoutes } from "./ios-policy";
import {
  readRuntimeApiSchemaDocument,
  type RuntimeApiRouteSnapshot,
  type RuntimeApiSchemaDocument,
} from "./schema";

function hasSuccessResponse(route: RuntimeApiRouteSnapshot): boolean {
  return Object.keys(route.responses).some((status) => {
    return /^2\d{2}$/u.test(status);
  });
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

  // The schema comparison permits fewer response statuses. A submitted
  // operation still needs a success path, even if a 2xx transform exists.
  const errorOnly = new Set<string>();
  for (const route of iosCandidate.routes) {
    if (!hasSuccessResponse(route))
      errorOnly.add(`${route.method} ${route.path}`);
  }
  for (const route of snapshot.routes) {
    const key = `${route.method} ${route.path}`;
    if (errorOnly.has(key) && hasSuccessResponse(route)) {
      errors.push(`${label}: ${key} lost all success responses.`);
    }
  }

  const retired = retiredComposerRoutes(build);
  for (const finding of compareRuntimeApiSchemas(snapshot, iosCandidate)) {
    if (finding.kind === "route-removed" && retired.includes(finding.route))
      continue;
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
