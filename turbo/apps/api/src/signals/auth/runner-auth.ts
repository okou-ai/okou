import { timingSafeEqual } from "node:crypto";

import { OFFICIAL_RUNNER_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/runner-primitives";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";

const L = logger("RunnerAuth");

function validateOfficialRunnerSecret(providedSecret: string): boolean {
  const expectedSecret = env("OFFICIAL_RUNNER_SECRET");
  const provided = Buffer.from(providedSecret, "utf8");
  const expected = Buffer.from(expectedSecret, "utf8");

  if (provided.length !== expected.length) {
    return false;
  }

  return timingSafeEqual(provided, expected);
}

export function isOfficialRunnerAuthorization(
  authHeader: string | undefined,
): boolean {
  if (!authHeader?.startsWith("Bearer ")) {
    return false;
  }

  const token = authHeader.slice("Bearer ".length);
  if (!token.startsWith(OFFICIAL_RUNNER_TOKEN_PREFIX)) {
    return false;
  }

  const secret = token.slice(OFFICIAL_RUNNER_TOKEN_PREFIX.length);
  if (!validateOfficialRunnerSecret(secret)) {
    L.warn("Invalid official runner secret");
    return false;
  }

  return true;
}
