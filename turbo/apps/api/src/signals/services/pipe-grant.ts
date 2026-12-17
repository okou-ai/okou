import { createCipheriv, createHmac, hkdfSync, randomBytes } from "node:crypto";

import { env, envSingleton } from "../../lib/env";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { safeUrlParse, settle } from "../utils";
import { configuredIrohRelayUrls } from "./iroh-transport";

const L = logger("PipeGrant");
const IROH_ENDPOINT_ID_PATTERN = /^[0-9a-f]{64}$/u;
const IROH_ADMIT_MAX_TTL_SECONDS = 24 * 60 * 60;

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

interface NodeTarget {
  hostId: string;
  connectionGeneration: number;
}
function nodeUrl(
  target: NodeTarget,
  action: string,
  body = "",
  deadline = Infinity,
) {
  const url = new URL(
    `/v1/nodes/${target.hostId}/${target.connectionGeneration}/${action}`,
    pipeRelayUrl(),
  );
  const exp = Math.min(Math.floor(now() / 1000) + 30, deadline);
  const sig = createHmac("sha256", getPipeSigningKey())
    .update(`node-v1:${url.pathname}:${exp}:${body}`)
    .digest("base64url");
  url.search = new URLSearchParams({ exp: String(exp), sig }).toString();
  return url;
}

// Independent from the relay's MAC key. A relay may deliver a wake but
// cannot read pairing keys or mint a wake for a different host/generation.
function eventKey(target: NodeTarget) {
  return Buffer.from(
    hkdfSync(
      "sha256",
      Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex"),
      "",
      `okou-node-event-v1:${target.hostId}:${target.connectionGeneration}`,
      32,
    ),
  );
}
export function nodeCredentials(target: NodeTarget) {
  return {
    url: nodeUrl(target, "host").href,
    key: eventKey(target).toString("base64url"),
  };
}
export function nodeSignalUrl(target: NodeTarget, pipeId: string, exp: number) {
  return nodeUrl(target, pipeId, "", exp).href;
}
export async function nodeRequest(
  target: NodeTarget,
  signal?: AbortSignal,
  event?: { name: string; data: unknown },
) {
  let body: string | undefined;
  if (event) {
    const nonce = randomBytes(12);
    const cipher = createCipheriv("aes-256-gcm", eventKey(target), nonce);
    body = Buffer.concat([
      nonce,
      cipher.update(
        JSON.stringify({ ...event, until: Math.floor(now() / 1000) + 30 }),
      ),
      cipher.final(),
      cipher.getAuthTag(),
    ]).toString("base64url");
  }
  const url = nodeUrl(target, event ? "event" : "presence", body);
  url.protocol = url.protocol === "wss:" ? "https:" : "http:";
  const timeout = AbortSignal.timeout(3000);
  const response = await fetch(url, {
    method: event ? "POST" : "GET",
    body,
    cache: "no-store",
    redirect: "error",
    signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
  });
  if (response.status === 409) {
    return false;
  }
  if (response.status !== 204) {
    throw new Error("Node rendezvous unavailable");
  }
  return true;
}

/**
 * Returns the HTTP origin of `OKOU_PIPE_RELAY_URL` when `OKOU_IROH_RELAY_URLS`
 * / `OKOU_IROH_RELAY_URL` targets the co-hosted `pipe-worker` Container relay
 * (preview, staging, or production `pipe.okou.site`). Returns `null` when
 * configured against a separate external `iroh-relay` host.
 */
export function irohPipeRelayControlOrigin(): string | null {
  const pipeOrigin = safeUrlParse(pipeRelayUrl());
  if (!pipeOrigin) {
    return null;
  }
  if (pipeOrigin.protocol === "wss:") {
    pipeOrigin.protocol = "https:";
  } else if (pipeOrigin.protocol === "ws:") {
    pipeOrigin.protocol = "http:";
  }
  const normalized = pipeOrigin.origin;
  return configuredIrohRelayUrls().includes(normalized) ? normalized : null;
}

export type IrohRelayAdmissionStatus = "admitted" | "skipped" | "failed";

async function postIrohRelayControl(
  pathname: "/v1/iroh/admit" | "/v1/iroh/revoke",
  payload: Record<string, unknown>,
  signal?: AbortSignal,
): Promise<boolean> {
  const origin = irohPipeRelayControlOrigin();
  if (!origin) {
    return false;
  }
  const exp = Math.floor(now() / 1000) + 60;
  const body = JSON.stringify(payload);
  const sig = createHmac("sha256", getPipeSigningKey())
    .update(`iroh-admit-v1:${pathname}:${exp}:${body}`)
    .digest("base64url");
  const url = new URL(pathname, origin);
  url.search = new URLSearchParams({ exp: String(exp), sig }).toString();
  const timeout = AbortSignal.timeout(3000);
  const settled = await settle(
    fetch(url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body,
      cache: "no-store",
      redirect: "error",
      signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
    }),
    signal,
  );
  if (!settled.ok) {
    L.warn("Co-hosted iroh-relay control request failed", {
      pathname,
      error:
        settled.error instanceof Error
          ? settled.error.message
          : String(settled.error),
    });
    return false;
  }
  if (settled.value.status !== 204) {
    L.warn("Co-hosted iroh-relay control request rejected", {
      pathname,
      status: settled.value.status,
    });
    return false;
  }
  return true;
}

/**
 * Admits verified `iroh` EndpointIds on the co-hosted `pipe-worker` Container
 * relay so hosts, sandboxes, local bridges, and authorized v3 dialers pass
 * upstream `iroh-relay`'s `[access.http]` allowlist. Returns `"skipped"` when
 * using an external standalone `iroh-relay`, `"admitted"` on HTTP 204, or
 * `"failed"` when the co-hosted relay rejected or could not be reached.
 */
export async function admitIrohRelayEndpoints(
  endpointIds: readonly (string | null | undefined)[],
  ttlSeconds: number,
  signal?: AbortSignal,
): Promise<IrohRelayAdmissionStatus> {
  if (!irohPipeRelayControlOrigin()) {
    return "skipped";
  }
  const valid = [
    ...new Set(
      endpointIds.filter((eid): eid is string => {
        return typeof eid === "string" && IROH_ENDPOINT_ID_PATTERN.test(eid);
      }),
    ),
  ];
  if (valid.length === 0) {
    return "skipped";
  }
  const clampedTtl = Math.max(
    60,
    Math.min(IROH_ADMIT_MAX_TTL_SECONDS, Math.floor(ttlSeconds)),
  );
  const exp = Math.floor(now() / 1000) + clampedTtl;
  const ok = await postIrohRelayControl(
    "/v1/iroh/admit",
    { endpointIds: valid, exp },
    signal,
  );
  return ok ? "admitted" : "failed";
}

/**
 * Revokes an `iroh` EndpointId from the co-hosted `pipe-worker` Container
 * relay admission allowlist so future relay connections from that endpoint are
 * rejected. Does not restart the Container or drop other active relay sessions.
 */
export async function revokeIrohRelayEndpoint(
  endpointId: string,
  signal?: AbortSignal,
): Promise<boolean> {
  if (
    !irohPipeRelayControlOrigin() ||
    !IROH_ENDPOINT_ID_PATTERN.test(endpointId)
  ) {
    return false;
  }
  return await postIrohRelayControl("/v1/iroh/revoke", { endpointId }, signal);
}
