import { createPublicKey, verify } from "node:crypto";

import type {
  IrohHostTransport,
  IrohLocalBridge,
  IrohSandboxTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type {
  ComputerUseIrohLocalBridge,
  ComputerUseIrohTransport,
} from "@okouai/db/jsonb-contracts/computer-use-host";
import type { SandboxIrohTransport } from "@okouai/db/jsonb-contracts/sandbox-node";
import { env } from "../../lib/env";
import { safeSync } from "../utils";

const ED25519_SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");
const ENDPOINT_PROOF_DOMAIN = "okou-iroh-endpoint-proof-v3";
const BRIDGE_DESCRIPTOR_DOMAIN = "okou-bridge-descriptor-v3";
const MAX_PROOF_CLOCK_SKEW_SECONDS = 300;
const BLOCKED_RELAY_SUFFIXES = [
  "iroh.link",
  "n0.computer",
  "n0.network",
] as const;
const DEFAULT_ALLOWED_RELAY_SUFFIXES = [
  "relay.okou.ai",
  "relay.okou.site",
] as const;

function parseHttpsOrigin(raw: string): {
  readonly origin: string;
  readonly hostname: string;
} | null {
  const result = safeSync(() => {
    const parsed = new URL(raw.trim());
    if (parsed.protocol !== "https:") {
      return null;
    }
    if (parsed.username || parsed.password || parsed.search || parsed.hash) {
      return null;
    }
    if (parsed.pathname !== "" && parsed.pathname !== "/") {
      return null;
    }
    const hostname = parsed.hostname.toLowerCase().replace(/\.$/u, "");
    if (!hostname) {
      return null;
    }
    if (
      BLOCKED_RELAY_SUFFIXES.some((suffix) => {
        return hostname === suffix || hostname.endsWith(`.${suffix}`);
      })
    ) {
      return null;
    }
    return { origin: parsed.origin, hostname };
  });
  return "ok" in result ? result.ok : null;
}

function parseRelayOriginList(raw: string | undefined): string[] {
  if (!raw) {
    return [];
  }
  const origins: string[] = [];
  for (const entry of raw.split(",")) {
    const trimmed = entry.trim();
    if (!trimmed) {
      continue;
    }
    const parsed = parseHttpsOrigin(trimmed);
    if (parsed) {
      origins.push(parsed.origin);
    }
  }
  return [...new Set(origins)];
}

function extraAllowedRelayOrigins(): ReadonlySet<string> {
  const origins = new Set<string>();
  const primary = env("OKOU_IROH_RELAY_URL");
  if (primary) {
    const parsed = parseHttpsOrigin(primary);
    if (parsed) {
      origins.add(parsed.origin);
    }
  }
  for (const origin of parseRelayOriginList(env("OKOU_IROH_RELAY_URLS"))) {
    origins.add(origin);
  }
  for (const origin of parseRelayOriginList(env("OKOU_IROH_RELAY_ALLOWLIST"))) {
    origins.add(origin);
  }
  return origins;
}

/**
 * Returns deployment-configured extra self-hosted HTTPS relay origins
 * (beyond default `relay.okou.ai` / `relay.okou.site` domains) so browsers
 * using `iroh-wasm` enforce the exact same enterprise allowlist as the API.
 */
export function configuredExtraRelayOrigins(): string[] {
  const extra: string[] = [];
  for (const origin of extraAllowedRelayOrigins()) {
    const parsed = parseHttpsOrigin(origin);
    if (!parsed) {
      continue;
    }
    const matchesDefaultDomain = DEFAULT_ALLOWED_RELAY_SUFFIXES.some(
      (suffix) => {
        return (
          parsed.hostname === suffix || parsed.hostname.endsWith(`.${suffix}`)
        );
      },
    );
    if (!matchesDefaultDomain) {
      extra.push(parsed.origin);
    }
  }
  return extra;
}

/**
 * Validates and normalizes an Okou self-hosted `iroh-relay` HTTPS origin.
 * Public n0 relays, plaintext HTTP, credentials, paths/queries, and untrusted
 * third-party hosts are rejected.
 */
export function normalizeAllowedIrohRelayUrl(raw: string): string | null {
  const parsed = parseHttpsOrigin(raw);
  if (!parsed) {
    return null;
  }
  const matchesDefaultDomain = DEFAULT_ALLOWED_RELAY_SUFFIXES.some((suffix) => {
    return parsed.hostname === suffix || parsed.hostname.endsWith(`.${suffix}`);
  });
  if (matchesDefaultDomain || extraAllowedRelayOrigins().has(parsed.origin)) {
    return parsed.origin;
  }
  return null;
}

/**
 * Evaluates the explicit Tunnel v3 capability switch (default OFF).
 * Enabled only when `OKOU_TUNNEL_V3_ENABLED=true` or the user/org has
 * `FeatureSwitchKey.NodeTunnelV3` enabled.
 */
export function isTunnelV3Enabled(flags?: FeatureSwitchContext): boolean {
  if (env("OKOU_TUNNEL_V3_ENABLED") === "true") {
    return true;
  }
  return (
    flags !== undefined &&
    isFeatureEnabled(FeatureSwitchKey.NodeTunnelV3, flags)
  );
}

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

function validateRelayList(relayUrls: readonly string[]): string[] | null {
  const normalized: string[] = [];
  for (const raw of relayUrls) {
    const allowed = normalizeAllowedIrohRelayUrl(raw);
    if (!allowed) {
      return null;
    }
    normalized.push(allowed);
  }
  return [...new Set(normalized)];
}

/**
 * Verifies Ed25519 proof-of-possession, strict relay URL allowlist, and
 * optional signed local bridge descriptor reported by an `okou-node` host.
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
  const relayUrls = validateRelayList(transport.relayUrls);
  if (!relayUrls) {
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
    relayUrls,
    directAddrs: [...new Set(transport.directAddrs)],
    localBridge,
  };
}

/**
 * Verifies Ed25519 proof-of-possession and strict relay URL allowlist for a
 * Sandbox Guest ephemeral `iroh` endpoint (`sandbox:<runId>:<nodeId>`).
 */
export function verifySandboxIrohTransport(
  transport: IrohSandboxTransport,
  sandboxBinding: string,
  nowSec: number,
): SandboxIrohTransport | null {
  if (
    Math.abs(nowSec - transport.proofTimestamp) > MAX_PROOF_CLOCK_SKEW_SECONDS
  ) {
    return null;
  }
  const proofMsg = `${ENDPOINT_PROOF_DOMAIN}\n${sandboxBinding}\n${transport.endpointId}\n${transport.proofTimestamp}`;
  if (
    !verifyEd25519Hex(transport.endpointId, proofMsg, transport.endpointProof)
  ) {
    return null;
  }
  const relayUrls = validateRelayList(transport.relayUrls);
  if (!relayUrls) {
    return null;
  }
  return {
    endpointId: transport.endpointId,
    relayUrls,
    directAddrs: [...new Set(transport.directAddrs)],
  };
}

/**
 * Returns globally configured self-hosted `iroh-relay` URLs (RelayMap) from
 * `OKOU_IROH_RELAY_URL` and/or comma-separated `OKOU_IROH_RELAY_URLS`
 * (never public n0 relays).
 */
export function configuredIrohRelayUrls(): string[] {
  const urls: string[] = [];
  const primary = env("OKOU_IROH_RELAY_URL");
  if (primary) {
    const allowed = normalizeAllowedIrohRelayUrl(primary);
    if (allowed) {
      urls.push(allowed);
    }
  }
  for (const candidate of parseRelayOriginList(env("OKOU_IROH_RELAY_URLS"))) {
    const allowed = normalizeAllowedIrohRelayUrl(candidate);
    if (allowed) {
      urls.push(allowed);
    }
  }
  return [...new Set(urls)];
}

/**
 * Merges host-advertised and API-configured relay URLs, filtering every URL
 * through the strict Okou HTTPS allowlist before minting `bridgeToken` or
 * returning `target.relayUrls`.
 */
export function resolveTargetRelayUrls(
  hostRelayUrls: readonly string[],
): string[] {
  const allowed: string[] = [];
  for (const raw of [...hostRelayUrls, ...configuredIrohRelayUrls()]) {
    const normalized = normalizeAllowedIrohRelayUrl(raw);
    if (normalized) {
      allowed.push(normalized);
    }
  }
  return [...new Set(allowed)];
}
