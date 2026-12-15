import { createHmac, hkdfSync, randomBytes } from "node:crypto";

import { env, envSingleton } from "../../lib/env";
import { now } from "../../lib/time";

const PIPE_SIGNING_KEY_INFO = "okou-pipe-signing-v1";
// Matches MAX_PIPE_LIFETIME_MS (1 hour) in @okouai/pipe-worker and the
// one-hour Remote Device approval window.
export const PIPE_GRANT_MAX_TTL_SECONDS = 60 * 60;
const PIPE_SUBJECT_COMPONENT_PATTERN = /^[A-Za-z0-9_-]{1,128}$/;

/**
 * Port signed into tunnel pipe grants. A tunnel pipe carries the session
 * itself and opens no TCP port on the node; the relay only needs both ends to
 * sign the same value.
 */
const TUNNEL_PIPE_PORT = 1;
interface PipeGrantIdentity {
  readonly orgId: string;
  readonly userId: string;
  readonly maxTtlSeconds?: number;
  readonly managedPort?: number;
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
  grant: {
    pipeId: string;
    sub: string;
    port: number;
    exp: number;
  },
  role: "client" | "host",
): string {
  const { pipeId, sub, port, exp } = grant;
  return createHmac("sha256", getPipeSigningKey())
    .update(
      `${port >= 16 ? "v5" : "v4"}:tunnel:${pipeId}:${sub}:${role}:${port}:${exp}`,
    )
    .digest("base64url");
}

export function createHostPipeGrant(identity: PipeGrantIdentity) {
  if (
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(identity.orgId) ||
    !PIPE_SUBJECT_COMPONENT_PATTERN.test(identity.userId)
  ) {
    throw new Error("Invalid pipe grant subject identity");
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
  const grant = {
    pipeId,
    sub,
    port: identity.managedPort ?? TUNNEL_PIPE_PORT,
    exp,
  };
  return { ...grant, hostSig: signRoleGrant(grant, "host") };
}

export function sandboxClientGrant(
  orgId: string,
  userId: string,
  pipeId: string,
  exp: number,
) {
  const grant = {
    pipeId,
    sub: `${orgId}:${userId}`,
    port: TUNNEL_PIPE_PORT,
    exp,
  };
  return {
    ...grant,
    mode: "tunnel" as const,
    relayUrl: pipeRelayUrl(),
    clientSig: signRoleGrant(grant, "client"),
  };
}

export function createPipeGrant(identity: PipeGrantIdentity) {
  const grant = createHostPipeGrant(identity);
  return { ...grant, clientSig: signRoleGrant(grant, "client") };
}

export function pipeRevocation(pipeId: string) {
  const exp = Math.floor(now() / 1000) + 60;
  const url = new URL(`/v1/pipes/${pipeId}?exp=${exp}`, pipeRelayUrl());
  if (url.protocol === "wss:") {
    url.protocol = "https:";
  }
  if (url.protocol === "ws:") {
    url.protocol = "http:";
  }
  const signature = createHmac("sha256", getPipeSigningKey())
    .update(`v5:revoke:${pipeId}:${exp}`)
    .digest("base64url");
  return { url, signature };
}
