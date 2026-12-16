import { createPublicKey, verify } from "node:crypto";

import type {
  IrohHostTransport,
  IrohLocalBridge,
} from "@okouai/api-contracts/contracts/node-tunnel";
import type {
  ComputerUseIrohLocalBridge,
  ComputerUseIrohTransport,
} from "@okouai/db/jsonb-contracts/computer-use-host";
import { env } from "../../lib/env";
import { safeSync } from "../utils";

const ED25519_SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");
const ENDPOINT_PROOF_DOMAIN = "okou-iroh-endpoint-proof-v3";
const BRIDGE_DESCRIPTOR_DOMAIN = "okou-bridge-descriptor-v3";
const MAX_PROOF_CLOCK_SKEW_SECONDS = 300;

function verifyEd25519Hex(
  endpointIdHex: string,
  message: string,
  signatureBase64Url: string,
): boolean {
  if (!/^[0-9a-f]{64}$/u.test(endpointIdHex)) {
    return false;
  }
  const result = safeSync(() => {
    const rawPub = Buffer.from(endpointIdHex, "hex");
    if (rawPub.length !== 32) {
      return false;
    }
    const sig = Buffer.from(signatureBase64Url, "base64url");
    if (sig.length !== 64) {
      return false;
    }
    const publicKey = createPublicKey({
      key: Buffer.concat([ED25519_SPKI_PREFIX, rawPub]),
      format: "der",
      type: "spki",
    });
    return verify(null, Buffer.from(message, "utf8"), publicKey, sig);
  });
  return "ok" in result && result.ok;
}

export function verifyIrohBridgeDescriptor(
  endpointId: string,
  bridge: IrohLocalBridge | ComputerUseIrohLocalBridge,
): boolean {
  const message = `${BRIDGE_DESCRIPTOR_DOMAIN}\n${endpointId}\n${bridge.wtPort}\n${bridge.wsPort}\n${bridge.wtCertSha256}\n${bridge.wtCertExp}`;
  return verifyEd25519Hex(endpointId, message, bridge.bridgeSig);
}

/**
 * Verifies Ed25519 proof-of-possession and optional signed local bridge descriptor
 * reported by an `okou-node` host during register, heartbeat, or state publish.
 */
export function verifyIrohTransportRegistration(
  transport: IrohHostTransport,
  installationId: string,
  nowSec: number,
): ComputerUseIrohTransport | null {
  if (
    Math.abs(nowSec - transport.proofTimestamp) > MAX_PROOF_CLOCK_SKEW_SECONDS
  ) {
    return null;
  }
  const proofMsg = `${ENDPOINT_PROOF_DOMAIN}\n${installationId}\n${transport.endpointId}\n${transport.proofTimestamp}`;
  if (
    !verifyEd25519Hex(transport.endpointId, proofMsg, transport.endpointProof)
  ) {
    return null;
  }

  let localBridge: ComputerUseIrohLocalBridge | null = null;
  if (transport.localBridge) {
    if (
      transport.localBridge.wtCertExp <= nowSec ||
      !verifyIrohBridgeDescriptor(transport.endpointId, transport.localBridge)
    ) {
      return null;
    }
    localBridge = {
      wtPort: transport.localBridge.wtPort,
      wsPort: transport.localBridge.wsPort,
      wtCertSha256: transport.localBridge.wtCertSha256,
      wtCertExp: transport.localBridge.wtCertExp,
      bridgeSig: transport.localBridge.bridgeSig,
    };
  }

  return {
    endpointId: transport.endpointId,
    relayUrls: [...new Set(transport.relayUrls)],
    directAddrs: [...new Set(transport.directAddrs)],
    localBridge,
  };
}

/** Returns globally configured self-hosted `iroh-relay` URLs (never public n0 relays). */
export function configuredIrohRelayUrls(): string[] {
  const configured = env("OKOU_IROH_RELAY_URL");
  if (!configured) {
    return [];
  }
  return [configured];
}

/** Merges host-advertised and API-configured relay URLs while preserving uniqueness. */
export function resolveTargetRelayUrls(
  hostRelayUrls: readonly string[],
): string[] {
  return [...new Set([...hostRelayUrls, ...configuredIrohRelayUrls()])];
}
