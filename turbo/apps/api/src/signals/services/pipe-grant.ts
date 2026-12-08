import { createHmac, hkdfSync, randomBytes } from "node:crypto";
import type { DesktopShellPipeGrant } from "@okouai/api-contracts/contracts/desktop-shell";

import { env, envSingleton } from "../../lib/env";
import { now } from "../../lib/time";

const PIPE_SIGNING_KEY_INFO = "okou-pipe-signing-v1";
// Matches MAX_PIPE_LIFETIME_MS (3 hours) in @okouai/pipe-worker.
const PIPE_GRANT_TTL_SECONDS = 3 * 60 * 60;
const PIPE_SUBJECT_COMPONENT_PATTERN = /^[A-Za-z0-9_-]{1,128}$/;

export interface PipeGrantIdentity {
  readonly orgId: string;
  readonly userId: string;
}

const getPipeSigningKey = envSingleton((): Buffer => {
  const masterKey = Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex");
  return Buffer.from(
    hkdfSync("sha256", masterKey, "", PIPE_SIGNING_KEY_INFO, 32),
  );
});

export function createPipeGrant(
  identity: PipeGrantIdentity,
): DesktopShellPipeGrant {
  if (
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(identity.orgId) ||
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(identity.userId)
  ) {
    throw new Error("Invalid pipe grant subject identity");
  }
  const pipeId = randomBytes(32).toString("base64url");
  const sub = `${identity.orgId}:${identity.userId}`;
  const exp = Math.floor(now() / 1000) + PIPE_GRANT_TTL_SECONDS;
  const sig = createHmac("sha256", getPipeSigningKey())
    .update(`v2:${pipeId}:${sub}:${exp}`)
    .digest("base64url");
  return { pipeId, sub, exp, sig };
}
