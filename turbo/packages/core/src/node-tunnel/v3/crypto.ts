const encoder = new TextEncoder();

export const BRIDGE_DESCRIPTOR_DOMAIN = "okou-bridge-descriptor-v3";
export const WS_CHALLENGE_DOMAIN = "okou-bridge-challenge-v3";

export interface SignedBridgeDescriptorInput {
  readonly localEndpointId: string;
  readonly wtPort: number;
  readonly wsPort: number;
  readonly wtCertSha256: string;
  readonly wtCertExp: number;
  readonly bridgeSig: string;
}

export function encodeBase64Url(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) {
    binary += String.fromCharCode(byte);
  }
  return btoa(binary)
    .replaceAll("+", "-")
    .replaceAll("/", "_")
    .replace(/=+$/u, "");
}

export function decodeBase64Url(input: string): Uint8Array<ArrayBuffer> {
  if (!/^[A-Za-z0-9_-]+$/u.test(input)) {
    throw new Error("Invalid base64url encoding");
  }
  const padded = input
    .replaceAll("-", "+")
    .replaceAll("_", "/")
    .padEnd(Math.ceil(input.length / 4) * 4, "=");
  const binary = atob(padded);
  const buffer = new ArrayBuffer(binary.length);
  const bytes = new Uint8Array(buffer);
  for (let index = 0; index < binary.length; index += 1) {
    bytes[index] = binary.charCodeAt(index);
  }
  return bytes;
}

export function hexToBytes(hex: string): Uint8Array<ArrayBuffer> | null {
  if (hex.length % 2 !== 0 || !/^[0-9a-f]+$/u.test(hex)) {
    return null;
  }
  const buffer = new ArrayBuffer(hex.length / 2);
  const bytes = new Uint8Array(buffer);
  for (let index = 0; index < bytes.length; index += 1) {
    bytes[index] = Number.parseInt(hex.slice(index * 2, index * 2 + 2), 16);
  }
  return bytes;
}

export function bytesToHex(bytes: Uint8Array): string {
  let hex = "";
  for (const byte of bytes) {
    hex += byte.toString(16).padStart(2, "0");
  }
  return hex;
}

export interface EphemeralIrohIdentity {
  /** 32-byte raw Ed25519 seed (64 lowercase hex chars). */
  readonly seedHex: string;
  /** 32-byte raw Ed25519 public key / `iroh::EndpointId` (64 lowercase hex chars). */
  readonly endpointId: string;
}

/**
 * Generates a fresh Ed25519 identity via WebCrypto so CLI and pure-browser
 * Tunnel v3 dialers can submit their `clientEndpointId` for strict relay
 * allowlist admission before dialing the upstream `iroh-relay` Container.
 *
 * Returns `null` if the host runtime lacks WebCrypto Ed25519 key generation.
 */
export async function generateEphemeralIrohIdentity(): Promise<EphemeralIrohIdentity | null> {
  try {
    const generated = await globalThis.crypto.subtle.generateKey(
      { name: "Ed25519" },
      true,
      ["sign", "verify"],
    );
    if (
      typeof generated !== "object" ||
      generated === null ||
      !("privateKey" in generated) ||
      !("publicKey" in generated)
    ) {
      return null;
    }
    const [pkcs8Buf, rawPubBuf] = await Promise.all([
      globalThis.crypto.subtle.exportKey("pkcs8", generated.privateKey),
      globalThis.crypto.subtle.exportKey("raw", generated.publicKey),
    ]);
    const pkcs8 = new Uint8Array(pkcs8Buf);
    const rawPub = new Uint8Array(rawPubBuf);
    // RFC 8410 Ed25519 PKCS#8 PrivateKeyInfo is 48 bytes with the 32-byte seed at offset 16.
    if (pkcs8.byteLength !== 48 || rawPub.byteLength !== 32) {
      return null;
    }
    return {
      seedHex: bytesToHex(pkcs8.subarray(16)),
      endpointId: bytesToHex(rawPub),
    };
  } catch {
    return null;
  }
}

export function generateNonceBase64Url(byteLength = 32): string {
  const bytes = new Uint8Array(byteLength);
  globalThis.crypto.getRandomValues(bytes);
  return encodeBase64Url(bytes);
}

/**
 * Verifies a raw 64-byte Ed25519 signature (base64url no-pad) against a
 * 32-byte public key encoded as 64 lowercase hex characters (`iroh::EndpointId`).
 */
export async function verifyEd25519(
  endpointIdHex: string,
  message: string,
  signatureBase64Url: string,
): Promise<boolean> {
  if (endpointIdHex.length !== 64) {
    return false;
  }
  const rawPublicKey = hexToBytes(endpointIdHex);
  if (rawPublicKey?.byteLength !== 32) {
    return false;
  }
  let signature: Uint8Array<ArrayBuffer>;
  try {
    signature = decodeBase64Url(signatureBase64Url);
  } catch {
    return false;
  }
  if (signature.byteLength !== 64) {
    return false;
  }
  try {
    const key = await globalThis.crypto.subtle.importKey(
      "raw",
      rawPublicKey,
      { name: "Ed25519" },
      false,
      ["verify"],
    );
    return await globalThis.crypto.subtle.verify(
      "Ed25519",
      key,
      signature,
      encoder.encode(message),
    );
  } catch {
    return false;
  }
}

export function bridgeDescriptorPayload(
  descriptor: Omit<SignedBridgeDescriptorInput, "bridgeSig">,
): string {
  return `${BRIDGE_DESCRIPTOR_DOMAIN}\n${descriptor.localEndpointId}\n${descriptor.wtPort}\n${descriptor.wsPort}\n${descriptor.wtCertSha256}\n${descriptor.wtCertExp}`;
}

export function verifyBridgeDescriptor(
  descriptor: SignedBridgeDescriptorInput,
): Promise<boolean> {
  return verifyEd25519(
    descriptor.localEndpointId,
    bridgeDescriptorPayload(descriptor),
    descriptor.bridgeSig,
  );
}

export function wsChallengePayload(params: {
  readonly localEndpointId: string;
  readonly wsPort: number;
  readonly origin: string;
  readonly nonce: string;
}): string {
  return `${WS_CHALLENGE_DOMAIN}\n${params.localEndpointId}\n${params.wsPort}\n${params.origin}\n${params.nonce}`;
}

export function verifyWsChallengeProof(params: {
  readonly localEndpointId: string;
  readonly wsPort: number;
  readonly origin: string;
  readonly nonce: string;
  readonly signature: string;
}): Promise<boolean> {
  return verifyEd25519(
    params.localEndpointId,
    wsChallengePayload(params),
    params.signature,
  );
}
