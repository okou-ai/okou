import type { ComputerUseHostKind } from "@okouai/api-contracts/contracts/computer-use";
import type { NodeAccessVersion } from "./node-access-versions";
import {
  createPrivateKey,
  createPublicKey,
  hkdfSync,
  randomUUID,
  sign,
  type KeyObject,
} from "node:crypto";

import type {
  NodeTunnelService,
  ThreadNodeConnectRequest,
} from "@okouai/api-contracts/contracts/node-tunnel";
import { env, envSingleton } from "../../lib/env";
import { now } from "../../lib/time";

/** Active signing key ID; rotating keys adds a new ID next to this one. */
const NODE_TICKET_KID = "v1";
const NODE_TICKET_KEY_INFO = `okou-node-ticket-ed25519-${NODE_TICKET_KID}`;
const NODE_TICKET_TYPE = "okou-node-ticket";
const NODE_TICKET_ISSUER = "okou-api";
export const NODE_TICKET_TTL_SECONDS = 5 * 60;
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

function signTicket(
  type: "okou-node-stream" | typeof NODE_TICKET_TYPE,
  payload: object,
) {
  const key = getNodeTicketKey();
  const input = `${base64UrlJson({ alg: "EdDSA", typ: type, kid: key.kid })}.${base64UrlJson(payload)}`;
  const signature = sign(null, Buffer.from(input, "utf8"), key.privateKey);
  return `${input}.${signature.toString("base64url")}`;
}

// A standalone node compares subjects across renewals and stream grants.
// A member already has a random ID specific to this connection.
function deviceAccessor(params: {
  readonly hostKind: ComputerUseHostKind;
  readonly nodeId: string;
  readonly userId: string;
  readonly orgId: string;
  readonly accessVersion: NodeAccessVersion;
}) {
  if (params.hostKind !== "standalone") {
    return `${params.orgId}:${params.userId}`;
  }
  const memberId = params.accessVersion.memberId;
  return memberId ? `${params.nodeId}:member:${memberId}` : params.nodeId;
}

// A stream grant is valid for one action on an already authenticated session.
// Its distinct type prevents it from opening or renewing a tunnel.
export function signStreamGrant(params: {
  hostKind: ComputerUseHostKind;
  nodeId: string;
  userId: string;
  orgId: string;
  endpointId: string;
  accessVersion: NodeAccessVersion;
  sessionId: string;
  operation: "terminal" | "desktop" | "agent";
}) {
  const id = randomUUID();
  const ticket = signTicket("okou-node-stream", {
    iss: NODE_TICKET_ISSUER,
    aud: params.nodeId,
    sub: `${deviceAccessor(params)}:owner`,
    eid: params.endpointId,
    access_version: params.accessVersion,
    sessionId: params.sessionId,
    operation: params.operation,
    exp: Math.floor(now() / 1000) + 45,
    jti: id,
  });
  return { id, ticket };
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
    readonly ownerSession?: boolean;
    readonly maxTtlSeconds?: number;
    /** Absolute owner-grant deadline, independent of short-lived ticket renewal. */
    readonly accessDeadline?: number | undefined;
    /** Target `iroh` 64-hex `EndpointId` bound to Tunnel v3 tickets (`eid` claim). */
    readonly endpointId: string;
    readonly bridge?: {
      readonly nonce: string;
      readonly relayUrls: readonly string[];
      readonly directAddrs: readonly string[];
    };
  } & (
    | {
        readonly hostKind: ComputerUseHostKind;
        readonly accessVersion: NodeAccessVersion;
        readonly service: "control" | "network";
        readonly scope: readonly (
          NodeTunnelService | "svc:agent-pty" | "svc:agent-sessions"
        )[];
        readonly browserSessionId?: string | null;
      }
    | {
        readonly service: "network";
        readonly runId: string;
        readonly scope: readonly ["tcp"];
        readonly directLoopback: true | undefined;
      }
    | {
        readonly service: "control";
        readonly runId: string;
        readonly scope: readonly ["svc:fs" | "svc:exec"];
      }
    | {
        readonly service?: never;
        readonly runId: string;
        readonly epoch: string;
        readonly scope: readonly [
          Extract<
            ThreadNodeConnectRequest["target"],
            "svc:agent" | "svc:agent:context"
          >,
        ];
      }
  ),
  iat = Math.floor(now() / 1000),
): { readonly ticket: string; readonly ticketExp: number } {
  const ttlSeconds = Math.max(
    1,
    Math.min(
      NODE_TICKET_TTL_SECONDS,
      params.maxTtlSeconds ?? NODE_TICKET_TTL_SECONDS,
    ),
  );
  const exp = Math.min(iat + ttlSeconds, params.accessDeadline ?? Infinity);
  // A session retains its initial access deadline across reauth. Keep
  // short-lived service grants out of sessions opened with a longer lifetime.
  // Re-authentication cannot switch between an agent and the device owner.
  const accessor =
    "runId" in params
      ? `${params.orgId}:${params.userId}`
      : deviceAccessor(params);
  const subject = params.ownerSession ? `${accessor}:owner` : accessor;
  const ticket = signTicket(NODE_TICKET_TYPE, {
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
    bridge: params.bridge,
    eid: params.endpointId,
    directLoopback:
      "directLoopback" in params ? params.directLoopback : undefined,
    ...(!("runId" in params) &&
    params.service === "control" &&
    params.scope.includes("svc:chrome") &&
    params.browserSessionId
      ? { chrome_run: params.browserSessionId }
      : {}),
    ...("runId" in params ? { runId: params.runId } : {}),
    ...("epoch" in params ? { epoch: params.epoch } : {}),
    iat,
    exp,
    access_exp: params.accessDeadline,
    access_version: "runId" in params ? undefined : params.accessVersion,
    jti: randomUUID(),
  });
  return { ticket, ticketExp: exp };
}
