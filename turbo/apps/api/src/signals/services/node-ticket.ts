import {
  createPrivateKey,
  createPublicKey,
  hkdfSync,
  randomUUID,
  sign,
  type KeyObject,
} from "node:crypto";

import type {
  NodeTunnelPipeGrant,
  NodeTunnelService,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { env, envSingleton } from "../../lib/env";
import { now } from "../../lib/time";

/** Active signing key ID; rotating keys adds a new ID next to this one. */
const NODE_TICKET_KID = "v1";
const NODE_TICKET_KEY_INFO = `okou-node-ticket-ed25519-${NODE_TICKET_KID}`;
const NODE_TICKET_TYPE = "okou-node-ticket";
const BRIDGE_TOKEN_TYPE = "okou-bridge-token";
const NODE_TICKET_ISSUER = "okou-api";
export const NODE_TICKET_TTL_SECONDS = 5 * 60;
export const BRIDGE_TOKEN_TTL_SECONDS = 30;
// DER prefix of a PKCS#8 Ed25519 private key wrapping a 32-byte seed.
const ED25519_PKCS8_PREFIX = Buffer.from(
  "302e020100300506032b657004220420",
  "hex",
);
// DER prefix of an SPKI Ed25519 public key before the raw 32-byte key.
const ED25519_SPKI_PREFIX_BYTES = 12;

interface NodeTicketKey {
  readonly kid: string;
  readonly privateKey: KeyObject;
  readonly publicKey: string;
}

const getNodeTicketKey = envSingleton((): NodeTicketKey => {
  const masterKey = Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex");
  const seed = Buffer.from(
    hkdfSync("sha256", masterKey, "", NODE_TICKET_KEY_INFO, 32),
  );
  const privateKey = createPrivateKey({
    key: Buffer.concat([ED25519_PKCS8_PREFIX, seed]),
    format: "der",
    type: "pkcs8",
  });
  const spki = createPublicKey(privateKey).export({
    format: "der",
    type: "spki",
  });
  return {
    kid: NODE_TICKET_KID,
    privateKey,
    publicKey: spki.subarray(ED25519_SPKI_PREFIX_BYTES).toString("base64url"),
  };
});

export function nodeTicketPublicKeys(): {
  readonly kid: string;
  readonly publicKey: string;
}[] {
  const key = getNodeTicketKey();
  return [{ kid: key.kid, publicKey: key.publicKey }];
}

function base64UrlJson(value: unknown): string {
  return Buffer.from(JSON.stringify(value), "utf8").toString("base64url");
}

/**
 * Signs a compact EdDSA JWS node ticket (see docs/node-tunnel-protocol.md).
 * `maxTtlSeconds` caps the lifetime so a ticket never outlives its approval.
 */
export function signNodeTicket(
  params: {
    readonly nodeId: string;
    readonly orgId: string;
    readonly userId: string;
    readonly scope:
      | readonly NodeTunnelService[]
      | readonly ["svc:screen"]
      | readonly ["svc:terminal"]
      | readonly ["svc:agent"]
      | readonly [`tcp://127.0.0.1:${number}`];
    readonly ticketId?: string;
    readonly service?: "control" | "network";
    readonly ownerSession?: boolean;
    readonly maxTtlSeconds?: number;
    /** Absolute owner-grant deadline, independent of short-lived ticket renewal. */
    readonly accessDeadline?: number | undefined;
    readonly managedPort?: number;
    readonly delegation?: NodeTunnelPipeGrant;
    /** Target `iroh` 64-hex `EndpointId` bound to Tunnel v3 tickets (`eid` claim). */
    readonly endpointId?: string;
  },
  iat = Math.floor(now() / 1000),
): { readonly ticket: string; readonly ticketExp: number } {
  const key = getNodeTicketKey();
  const lifetime =
    params.scope[0] === "svc:screen" || params.scope[0] === "svc:terminal"
      ? 15 * 60
      : NODE_TICKET_TTL_SECONDS;
  const ttlSeconds = Math.max(
    1,
    Math.min(lifetime, params.maxTtlSeconds ?? lifetime),
  );
  const exp = Math.min(iat + ttlSeconds, params.accessDeadline ?? Infinity);
  // A v2 session retains its initial access deadline across reauth. Keep
  // short-lived service grants out of sessions opened with a longer lifetime.
  // Re-authentication cannot switch between an agent and the device owner.
  const accessor = `${params.orgId}:${params.userId}`;
  const subject = params.ownerSession ? `${accessor}:owner` : accessor;
  const signingInput = `${base64UrlJson({
    alg: "EdDSA",
    typ: NODE_TICKET_TYPE,
    kid: key.kid,
  })}.${base64UrlJson({
    iss: NODE_TICKET_ISSUER,
    aud: params.nodeId,
    sub:
      params.accessDeadline === undefined
        ? subject
        : `${subject}:${params.accessDeadline}`,
    scope: params.service ? ["svc:" + params.service] : params.scope,
    ...(params.service
      ? {
          operations: [
            ...params.scope.map((target) => {
              return target.replace(/^svc:/, "");
            }),
            ...(params.service === "control" && params.ownerSession
              ? ["terminal", "desktop"]
              : []),
          ],
        }
      : {}),
    ...(params.ownerSession ? { owner: true } : {}),
    ...(params.endpointId ? { eid: params.endpointId } : {}),
    iat,
    exp,
    access_exp: params.accessDeadline,
    jti: params.ticketId ?? randomUUID(),
    ...(params.delegation
      ? {
          link: `relay:delegate:${params.delegation.pipeId}`,
          grant: params.delegation,
        }
      : params.managedPort
        ? { link: `relay:${accessor}:${params.managedPort}` }
        : {}),
  })}`;
  const signature = sign(
    null,
    Buffer.from(signingInput, "utf8"),
    key.privateKey,
  ).toString("base64url");
  return { ticket: `${signingInput}.${signature}`, ticketExp: exp };
}

/**
 * Signs a single-use, 30-second EdDSA JWS authorizing a specific local bridge
 * (`aud = localEndpointId`) to dial a single target node (`target = targetEndpointId`).
 */
export function signBridgeToken(
  params: {
    readonly localEndpointId: string;
    readonly targetEndpointId: string;
    readonly orgId: string;
    readonly userId: string;
    readonly relayUrls: readonly string[];
    readonly relayToken?: string;
    readonly directAddrs: readonly string[];
    readonly tokenId?: string;
  },
  iat = Math.floor(now() / 1000),
): { readonly bridgeToken: string; readonly bridgeTokenExp: number } {
  const key = getNodeTicketKey();
  const exp = iat + BRIDGE_TOKEN_TTL_SECONDS;
  const signingInput = `${base64UrlJson({
    alg: "EdDSA",
    typ: BRIDGE_TOKEN_TYPE,
    kid: key.kid,
  })}.${base64UrlJson({
    iss: NODE_TICKET_ISSUER,
    aud: params.localEndpointId,
    target: params.targetEndpointId,
    sub: `${params.orgId}:${params.userId}`,
    iat,
    exp,
    jti: params.tokenId ?? randomUUID(),
    relayUrls: [...params.relayUrls],
    ...(params.relayToken ? { relayToken: params.relayToken } : {}),
    directAddrs: [...params.directAddrs],
  })}`;
  const signature = sign(
    null,
    Buffer.from(signingInput, "utf8"),
    key.privateKey,
  ).toString("base64url");
  return { bridgeToken: `${signingInput}.${signature}`, bridgeTokenExp: exp };
}
