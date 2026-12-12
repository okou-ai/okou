import {
  createHmac,
  hkdfSync,
  randomBytes,
  timingSafeEqual,
} from "node:crypto";
import type { DesktopShellPipeGrant } from "@okouai/api-contracts/contracts/desktop-shell";

import { env, envSingleton } from "../../lib/env";
import { now } from "../../lib/time";

const PIPE_SIGNING_KEY_INFO = "okou-pipe-signing-v1";
// Matches MAX_PIPE_LIFETIME_MS (1 hour) in @okouai/pipe-worker and the
// one-hour Remote Device approval window.
export const PIPE_GRANT_MAX_TTL_SECONDS = 60 * 60;
const PIPE_GRANT_CLOCK_SKEW_SECONDS = 5 * 60;
const PIPE_SUBJECT_COMPONENT_PATTERN = /^[A-Za-z0-9_-]{1,128}$/;

export interface PipeGrantIdentity {
  readonly orgId: string;
  readonly userId: string;
  readonly port: number;
  readonly maxTtlSeconds?: number;
}

const getPipeSigningKey = envSingleton((): Buffer => {
  const masterKey = Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex");
  return Buffer.from(
    hkdfSync("sha256", masterKey, "", PIPE_SIGNING_KEY_INFO, 32),
  );
});

export function pipeRelayUrl(): string {
  return env("OKOU_PIPE_RELAY_URL");
}

function signRoleGrant(
  pipeId: string,
  sub: string,
  role: "client" | "host",
  port: number,
  exp: number,
): string {
  return createHmac("sha256", getPipeSigningKey())
    .update(`v3:${pipeId}:${sub}:${role}:${port}:${exp}`)
    .digest("base64url");
}

export function signPipeHostGrant(params: {
  readonly pipeId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly port: number;
  readonly exp: number;
}): string {
  return signRoleGrant(
    params.pipeId,
    `${params.orgId}:${params.userId}`,
    "host",
    params.port,
    params.exp,
  );
}

/**
 * Verifies that a caller-provided `(pipeId, port, exp, clientSig)` matches an
 * active, unexpired grant minted by this API for `(orgId, userId)`.
 */
export function verifyPipeClientSignature(params: {
  readonly pipeId: string;
  readonly orgId: string;
  readonly userId: string;
  readonly port: number;
  readonly exp: number;
  readonly clientSig: string;
}): boolean {
  if (
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(params.orgId) ||
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(params.userId)
  ) {
    return false;
  }
  const nowSeconds = Math.floor(now() / 1000);
  if (
    !Number.isInteger(params.exp) ||
    params.exp <= nowSeconds ||
    params.exp >
      nowSeconds + PIPE_GRANT_MAX_TTL_SECONDS + PIPE_GRANT_CLOCK_SKEW_SECONDS
  ) {
    return false;
  }
  const expected = Buffer.from(
    signRoleGrant(
      params.pipeId,
      `${params.orgId}:${params.userId}`,
      "client",
      params.port,
      params.exp,
    ),
    "utf8",
  );
  const actual = Buffer.from(params.clientSig, "utf8");
  return expected.length === actual.length && timingSafeEqual(expected, actual);
}

export function createPipeGrant(
  identity: PipeGrantIdentity,
): DesktopShellPipeGrant {
  if (
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(identity.orgId) ||
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(identity.userId)
  ) {
    throw new Error("Invalid pipe grant subject identity");
  }
  if (
    !Number.isInteger(identity.port) ||
    identity.port < 1 ||
    identity.port > 65_535
  ) {
    throw new Error("Invalid pipe grant port");
  }
  const ttlSeconds = Math.max(
    1,
    Math.min(
      PIPE_GRANT_MAX_TTL_SECONDS,
      identity.maxTtlSeconds ?? PIPE_GRANT_MAX_TTL_SECONDS,
    ),
  );
  const pipeId = randomBytes(32).toString("base64url");
  const sub = `${identity.orgId}:${identity.userId}`;
  const exp = Math.floor(now() / 1000) + ttlSeconds;
  const clientSig = signRoleGrant(pipeId, sub, "client", identity.port, exp);
  const hostSig = signRoleGrant(pipeId, sub, "host", identity.port, exp);
  return { pipeId, sub, port: identity.port, exp, clientSig, hostSig };
}
