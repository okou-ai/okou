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
