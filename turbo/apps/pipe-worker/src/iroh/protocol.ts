import { blake3DeriveKey } from "./blake3";

// Wire protocol implementation matching upstream `iroh-relay 1.7.0`.

export const IROH_PROTOCOL_V1 = "iroh-relay-v1" as const;
export const IROH_PROTOCOL_V2 = "iroh-relay-v2" as const;
export const IROH_PROTOCOL_V3 = "iroh-relay-v3" as const;

export type IrohProtocolVersion =
  typeof IROH_PROTOCOL_V1 | typeof IROH_PROTOCOL_V2 | typeof IROH_PROTOCOL_V3;

export const MAX_PACKET_SIZE = 64 * 1024;
export const ENDPOINT_ID_BYTES = 32;
export const CHALLENGE_BYTES = 16;
export const SIGNATURE_BYTES = 64;
export const PING_PAYLOAD_BYTES = 8;

const DOMAIN_SEP_CHALLENGE_V1 = "iroh-relay handshake v1 challenge signature";
const DOMAIN_SEP_CHALLENGE_V3 = "iroh-relay handshake v3 challenge signature";

export const NO_CONTENT_CHALLENGE_HEADER = "X-Iroh-Challenge";
export const NO_CONTENT_RESPONSE_HEADER = "X-Iroh-Response";
export const NO_CONTENT_CHALLENGE_PATTERN = /^[A-Za-z0-9._-]{1,63}$/u;

export const FrameType = {
  ServerChallenge: 0x00,
  ClientAuth: 0x01,
  ServerConfirmsAuth: 0x02,
  ServerDeniesAuth: 0x03,
  ClientToRelayDatagram: 0x04,
  ClientToRelayDatagramBatch: 0x05,
  RelayToClientDatagram: 0x06,
  RelayToClientDatagramBatch: 0x07,
  EndpointGone: 0x08,
  Ping: 0x09,
  Pong: 0x0a,
  Health: 0x0b,
  Restarting: 0x0c,
  Status: 0x0d,
} as const;

export const IrohStatus = {
  Healthy: 0,
  SameEndpointIdConnected: 1,
  RateLimited: 2,
} as const;

export type IrohStatusCode = (typeof IrohStatus)[keyof typeof IrohStatus];

const STATUS_DISPLAY_TEXT: Record<IrohStatusCode, string> = {
  [IrohStatus.Healthy]:
    "The connection is healthy and has recovered from previous problems",
  [IrohStatus.SameEndpointIdConnected]:
    "Another endpoint connected with the same endpoint id. No more messages will be received.",
  [IrohStatus.RateLimited]:
    "The relay is rate-limiting this endpoint; outbound relay traffic is being throttled. Send less data over the relay, or, if you operate this relay, raise Limits::client_rx. Read more about rate limiting at https://docs.iroh.computer/relays/rate-limiting",
};

const UTF8_ENCODER = new TextEncoder();

const HEX_LUT: readonly string[] = Array.from({ length: 256 }, (_, byte) => {
  return byte.toString(16).padStart(2, "0");
});

export function bytesToHexSlice(
  bytes: Uint8Array,
  start: number,
  end: number,
): string {
  let out = "";
  for (let i = start; i < end; i += 1) {
    out += HEX_LUT[bytes[i] ?? 0] ?? "00";
  }
  return out;
}

export function bytesToHex(bytes: Uint8Array): string {
  return bytesToHexSlice(bytes, 0, bytes.byteLength);
}

export function hexToBytes(hex: string): Uint8Array<ArrayBuffer> | null {
  if (hex.length % 2 !== 0 || !/^[0-9a-f]*$/iu.test(hex)) {
    return null;
  }
  const out = new Uint8Array(hex.length / 2);
  for (let i = 0; i < out.length; i += 1) {
    out[i] = Number.parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  }
  return out;
}

/**
 * Canonicalizes a relay URL identically to `iroh_base::RelayUrl::signature_canonical`.
 *
 * Equivalent spellings map to the same string: `ws`/`wss` become `http`/`https`,
 * default ports, userinfo, query, and fragment are dropped, a single trailing dot
 * is stripped from domains, and the path ends with `/`.
 */
export function canonicalizeRelayUrl(raw: string): string | null {
  let parsed: URL;
  try {
    parsed = new URL(raw.trim());
  } catch {
    return null;
  }
  let scheme: "http" | "https";
  let defaultPort: string;
  if (parsed.protocol === "http:" || parsed.protocol === "ws:") {
    scheme = "http";
    defaultPort = "80";
  } else if (parsed.protocol === "https:" || parsed.protocol === "wss:") {
    scheme = "https";
    defaultPort = "443";
  } else {
    return null;
  }

  let host = parsed.hostname;
  if (!host) {
    return null;
  }
  if (!host.startsWith("[")) {
    if (host.endsWith(".")) {
      host = host.slice(0, -1);
    }
    if (!host || host.endsWith(".")) {
      return null;
    }
  }

  const port =
    parsed.port && parsed.port !== defaultPort ? `:${parsed.port}` : "";
  const path = parsed.pathname || "/";
  const normalizedPath = path.endsWith("/") ? path : `${path}/`;
  return `${scheme}://${host}${port}${normalizedPath}`;
}

export function parseCanonicalRelayUrls(raw: string | undefined): string[] {
  if (!raw) {
    return [];
  }
  const urls: string[] = [];
  for (const part of raw.split(",")) {
    const trimmed = part.trim();
    if (!trimmed) {
      continue;
    }
    const canonical = canonicalizeRelayUrl(trimmed);
    if (canonical && !urls.includes(canonical)) {
      urls.push(canonical);
    }
  }
  return urls;
}

export function offeredProtocolVersions(
  canonicalUrls: readonly string[],
): readonly IrohProtocolVersion[] {
  return canonicalUrls.length > 0
    ? [IROH_PROTOCOL_V3, IROH_PROTOCOL_V2, IROH_PROTOCOL_V1]
    : [IROH_PROTOCOL_V2, IROH_PROTOCOL_V1];
}

export function parseSubprotocolHeader(header: string | null): string[] {
  if (!header) {
    return [];
  }
  return header
    .split(",")
    .map((entry) => {
      return entry.trim();
    })
    .filter((entry) => {
      return entry.length > 0;
    });
}

export function selectProtocolVersion(
  clientProtocols: readonly string[],
  offered: readonly IrohProtocolVersion[],
): IrohProtocolVersion | null {
  for (const candidate of offered) {
    if (clientProtocols.includes(candidate)) {
      return candidate;
    }
  }
  return null;
}

export function isIrohProtocolVersion(
  value: string | null,
): value is IrohProtocolVersion {
  return (
    value === IROH_PROTOCOL_V1 ||
    value === IROH_PROTOCOL_V2 ||
    value === IROH_PROTOCOL_V3
  );
}

function encodeUnsignedLeb128(value: number): Uint8Array {
  const bytes: number[] = [];
  let remaining = value >>> 0;
  do {
    let byte = remaining & 0x7f;
    remaining >>>= 7;
    if (remaining !== 0) {
      byte |= 0x80;
    }
    bytes.push(byte);
  } while (remaining !== 0);
  return new Uint8Array(bytes);
}

export function encodeServerChallenge(
  challenge: Uint8Array,
): Uint8Array<ArrayBuffer> {
  if (challenge.byteLength !== CHALLENGE_BYTES) {
    throw new Error("ServerChallenge must be 16 bytes");
  }
  const frame = new Uint8Array(1 + CHALLENGE_BYTES);
  frame[0] = FrameType.ServerChallenge;
  frame.set(challenge, 1);
  return frame;
}

export function encodeServerConfirmsAuth(): Uint8Array<ArrayBuffer> {
  return new Uint8Array([FrameType.ServerConfirmsAuth]);
}

export function encodeServerDeniesAuth(
  reason: string,
): Uint8Array<ArrayBuffer> {
  const reasonBytes = UTF8_ENCODER.encode(reason);
  const lenPrefix = encodeUnsignedLeb128(reasonBytes.byteLength);
  const frame = new Uint8Array(
    1 + lenPrefix.byteLength + reasonBytes.byteLength,
  );
  frame[0] = FrameType.ServerDeniesAuth;
  frame.set(lenPrefix, 1);
  frame.set(reasonBytes, 1 + lenPrefix.byteLength);
  return frame;
}

export interface DecodedClientAuth {
  readonly publicKey: Uint8Array<ArrayBuffer>;
  readonly signature: Uint8Array<ArrayBuffer>;
}

/**
 * Decodes postcard-encoded `ClientAuth`:
 * `[0x01, ...publicKey(32B), 0x40(varint 64), ...signature(64B)]`.
 */
export function decodeClientAuth(bytes: Uint8Array): DecodedClientAuth | null {
  const expectedLength = 1 + ENDPOINT_ID_BYTES + 1 + SIGNATURE_BYTES;
  if (
    bytes.byteLength !== expectedLength ||
    bytes[0] !== FrameType.ClientAuth ||
    bytes[1 + ENDPOINT_ID_BYTES] !== SIGNATURE_BYTES
  ) {
    return null;
  }
  const publicKey = new Uint8Array(ENDPOINT_ID_BYTES);
  publicKey.set(bytes.subarray(1, 1 + ENDPOINT_ID_BYTES));
  const signature = new Uint8Array(SIGNATURE_BYTES);
  signature.set(
    bytes.subarray(
      1 + ENDPOINT_ID_BYTES + 1,
      1 + ENDPOINT_ID_BYTES + 1 + SIGNATURE_BYTES,
    ),
  );
  return { publicKey, signature };
}

export function challengeMessageToSign(
  challenge: Uint8Array,
  canonicalRelayUrl: string | null,
): Uint8Array<ArrayBuffer> {
  if (canonicalRelayUrl === null) {
    return blake3DeriveKey(DOMAIN_SEP_CHALLENGE_V1, challenge);
  }
  const urlBytes = UTF8_ENCODER.encode(canonicalRelayUrl);
  const combined = new Uint8Array(challenge.byteLength + urlBytes.byteLength);
  combined.set(challenge, 0);
  combined.set(urlBytes, challenge.byteLength);
  return blake3DeriveKey(DOMAIN_SEP_CHALLENGE_V3, combined);
}

export async function verifyClientAuthSignature(
  auth: DecodedClientAuth,
  challenge: Uint8Array,
  version: IrohProtocolVersion,
  canonicalRelayUrls: readonly string[],
): Promise<boolean> {
  let cryptoKey: CryptoKey;
  try {
    cryptoKey = await crypto.subtle.importKey(
      "raw",
      auth.publicKey,
      { name: "Ed25519" },
      false,
      ["verify"],
    );
  } catch {
    return false;
  }

  if (version !== IROH_PROTOCOL_V3) {
    const message = challengeMessageToSign(challenge, null);
    try {
      return await crypto.subtle.verify(
        "Ed25519",
        cryptoKey,
        auth.signature,
        message,
      );
    } catch {
      return false;
    }
  }

  for (const canonicalUrl of canonicalRelayUrls) {
    const message = challengeMessageToSign(challenge, canonicalUrl);
    try {
      if (
        await crypto.subtle.verify(
          "Ed25519",
          cryptoKey,
          auth.signature,
          message,
        )
      ) {
        return true;
      }
    } catch {
      return false;
    }
  }
  return false;
}

export type DecodedClientFrame =
  | {
      readonly kind: "datagrams";
      readonly dstEndpointId: Uint8Array<ArrayBuffer>;
      readonly ecnByte: number;
      readonly segmentSize: number | null;
      readonly contents: Uint8Array<ArrayBuffer>;
    }
  | {
      readonly kind: "ping";
      readonly data: Uint8Array<ArrayBuffer>;
    }
  | {
      readonly kind: "pong";
      readonly data: Uint8Array<ArrayBuffer>;
    };

export type DecodeClientFrameResult =
  | { readonly ok: true; readonly frame: DecodedClientFrame }
  | { readonly ok: false; readonly reason: "too_large" | "invalid" };

export function decodeClientFrame(bytes: Uint8Array): DecodeClientFrameResult {
  if (bytes.byteLength === 0) {
    return { ok: false, reason: "invalid" };
  }
  if (bytes.byteLength > MAX_PACKET_SIZE) {
    return { ok: false, reason: "too_large" };
  }
  const tag = bytes[0];
  if (
    tag === FrameType.ClientToRelayDatagram ||
    tag === FrameType.ClientToRelayDatagramBatch
  ) {
    const isBatch = tag === FrameType.ClientToRelayDatagramBatch;
    const minLen = 1 + ENDPOINT_ID_BYTES + 1 + (isBatch ? 2 : 0);
    if (bytes.byteLength < minLen) {
      return { ok: false, reason: "invalid" };
    }
    const dstEndpointId = new Uint8Array(ENDPOINT_ID_BYTES);
    dstEndpointId.set(bytes.subarray(1, 1 + ENDPOINT_ID_BYTES));
    const ecnByte = (bytes[1 + ENDPOINT_ID_BYTES] ?? 0) & 0x03;
    let payloadOffset = 1 + ENDPOINT_ID_BYTES + 1;
    let segmentSize: number | null = null;
    if (isBatch) {
      const rawSegSize =
        ((bytes[payloadOffset] ?? 0) << 8) | (bytes[payloadOffset + 1] ?? 0);
      segmentSize = rawSegSize > 0 ? rawSegSize : null;
      payloadOffset += 2;
    }
    const contentsLen = bytes.byteLength - payloadOffset;
    const contents = new Uint8Array(contentsLen);
    contents.set(bytes.subarray(payloadOffset));
    return {
      ok: true,
      frame: {
        kind: "datagrams",
        dstEndpointId,
        ecnByte,
        segmentSize,
        contents,
      },
    };
  }
  if (tag === FrameType.Ping || tag === FrameType.Pong) {
    if (bytes.byteLength !== 1 + PING_PAYLOAD_BYTES) {
      return { ok: false, reason: "invalid" };
    }
    const data = new Uint8Array(PING_PAYLOAD_BYTES);
    data.set(bytes.subarray(1, 1 + PING_PAYLOAD_BYTES));
    return {
      ok: true,
      frame: { kind: tag === FrameType.Ping ? "ping" : "pong", data },
    };
  }
  return { ok: false, reason: "invalid" };
}

export function encodeRelayToClientDatagrams(
  srcEndpointId: Uint8Array,
  ecnByte: number,
  segmentSize: number | null,
  contents: Uint8Array,
): Uint8Array<ArrayBuffer> {
  const isBatch = segmentSize !== null && segmentSize > 0;
  const headerLen = 1 + ENDPOINT_ID_BYTES + 1 + (isBatch ? 2 : 0);
  const frame = new Uint8Array(headerLen + contents.byteLength);
  frame[0] = isBatch
    ? FrameType.RelayToClientDatagramBatch
    : FrameType.RelayToClientDatagram;
  frame.set(srcEndpointId, 1);
  frame[1 + ENDPOINT_ID_BYTES] = ecnByte & 0x03;
  if (isBatch) {
    frame[1 + ENDPOINT_ID_BYTES + 1] = (segmentSize >>> 8) & 0xff;
    frame[1 + ENDPOINT_ID_BYTES + 2] = segmentSize & 0xff;
  }
  frame.set(contents, headerLen);
  return frame;
}

export function encodeEndpointGone(
  endpointId: Uint8Array,
): Uint8Array<ArrayBuffer> {
  const frame = new Uint8Array(1 + ENDPOINT_ID_BYTES);
  frame[0] = FrameType.EndpointGone;
  frame.set(endpointId, 1);
  return frame;
}

export function encodePing(data: Uint8Array): Uint8Array<ArrayBuffer> {
  const frame = new Uint8Array(1 + PING_PAYLOAD_BYTES);
  frame[0] = FrameType.Ping;
  frame.set(data.subarray(0, PING_PAYLOAD_BYTES), 1);
  return frame;
}

export function encodePong(data: Uint8Array): Uint8Array<ArrayBuffer> {
  const frame = new Uint8Array(1 + PING_PAYLOAD_BYTES);
  frame[0] = FrameType.Pong;
  frame.set(data.subarray(0, PING_PAYLOAD_BYTES), 1);
  return frame;
}

export function encodeHealth(problem: string): Uint8Array<ArrayBuffer> {
  const text = UTF8_ENCODER.encode(problem);
  const frame = new Uint8Array(1 + text.byteLength);
  frame[0] = FrameType.Health;
  frame.set(text, 1);
  return frame;
}

export function encodeStatus(status: IrohStatusCode): Uint8Array<ArrayBuffer> {
  return new Uint8Array([FrameType.Status, status]);
}

export function encodeRestarting(
  reconnectInMs: number,
  tryForMs: number,
): Uint8Array<ArrayBuffer> {
  const frame = new Uint8Array(9);
  const view = new DataView(frame.buffer);
  frame[0] = FrameType.Restarting;
  view.setUint32(1, reconnectInMs >>> 0, false);
  view.setUint32(5, tryForMs >>> 0, false);
  return frame;
}

export function encodeHealthOrStatus(
  version: IrohProtocolVersion,
  status: IrohStatusCode,
): Uint8Array<ArrayBuffer> {
  if (version === IROH_PROTOCOL_V1) {
    return encodeHealth(STATUS_DISPLAY_TEXT[status]);
  }
  return encodeStatus(status);
}
