import { command } from "ccstate";
import { eq } from "drizzle-orm";
import {
  createPrivateKey,
  createPublicKey,
  sign,
  verify,
  type KeyObject,
} from "node:crypto";

import type {
  IrohHostTransport,
  IrohSandboxTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import type { ComputerUseIrohTransport } from "@okouai/db/jsonb-contracts/computer-use-host";
import type { SandboxIrohTransport } from "@okouai/db/jsonb-contracts/sandbox-node";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { env, envSingleton } from "../../lib/env";
import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import { db$ } from "../external/db";
import { safeSync, settle } from "../utils";
import { runtimeStatusForEntitlement } from "./org-plan-entitlement-read.service";

const L = logger("IrohTransport");

const ED25519_SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");
const ED25519_PKCS8_PREFIX = Buffer.from(
  "302e020100300506032b657004220420",
  "hex",
);
const ENDPOINT_PROOF_DOMAIN = "okou-iroh-endpoint-proof-v3";
const MAX_PROOF_CLOCK_SKEW_SECONDS = 300;
const BLOCKED_RELAY_SUFFIXES = [
  "iroh.link",
  "iroh.network",
  "n0.computer",
  "n0.network",
] as const;
const DEFAULT_ALLOWED_RELAY_SUFFIXES = [
  "relay.okou.ai",
  "relay.okou.site",
] as const;

/** Hardcoded control plane for the standalone `okou-ai/okou-relay` fleet. */
export const OKOU_RELAY_CONTROL_URL = "https://relay.okou.site";
export const OKOU_RELAY_LIST_URL = `${OKOU_RELAY_CONTROL_URL}/v1/relays`;
export const IROH_RELAY_TOKEN_PREFIX = "okr1";
export const IROH_RELAY_TOKEN_TTL_SECONDS = 24 * 60 * 60;
const RELAY_LIST_CACHE_TTL_MS = 5 * 60 * 1000;
const RELAY_LIST_FETCH_TIMEOUT_MS = 3000;
const RAW_ED25519_BASE64URL_PATTERN = /^[A-Za-z0-9_-]{43}$/u;

export type OkouRelayEnv = "preview" | "staging" | "production";

export type IrohRelayScope = "standard" | "cn2-us" | "cn2-ap";

export interface IrohRelayTokenClaims {
  readonly env: OkouRelayEnv;
  readonly userId: string;
  readonly orgId: string;
  readonly exp: number;
  readonly scopes?: readonly IrohRelayScope[];
}

export interface IrohRelaySession {
  readonly relayUrls: readonly string[];
  readonly relayToken: string;
}

export interface ResolveIrohRelaySessionParams {
  readonly userId: string;
  readonly orgId: string;
  readonly callerCountry?: string | null;
  readonly targetRelayUrls?: readonly string[];
}

interface ConfiguredCn2Relays {
  readonly usUrl: string | null;
  readonly apUrl: string | null;
}

interface CachedRelayList {
  readonly urls: readonly string[];
  readonly fetchedAtMs: number;
}

const getRelayListCache = envSingleton(
  (): {
    entry: CachedRelayList | null;
  } => {
    return { entry: null };
  },
);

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

/**
 * Validates and normalizes an Okou `iroh-relay` HTTPS origin.
 * This module is the single source of truth for relay domain allowlisting.
 * Public n0 relays, plaintext HTTP, credentials, paths/queries, and untrusted
 * third-party hosts are rejected.
 */
export function normalizeAllowedIrohRelayUrl(raw: string): string | null {
  const parsed = parseHttpsOrigin(raw);
  if (!parsed) {
    return null;
  }
  const matchesAllowedDomain = DEFAULT_ALLOWED_RELAY_SUFFIXES.some((suffix) => {
    return parsed.hostname === suffix || parsed.hostname.endsWith(`.${suffix}`);
  });
  return matchesAllowedDomain ? parsed.origin : null;
}

/**
 * An explicit deployment-wide opt-in takes precedence over the user's
 * Tunnel v3 rollout default and Lab override.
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

const getRelayTokenSigningKey = envSingleton(
  (): {
    readonly env: OkouRelayEnv;
    readonly privateKey: KeyObject;
  } | null => {
    const relayEnv = env("OKOU_RELAY_ENV");
    const rawSeed = env("OKOU_RELAY_TOKEN_PRIVATE_KEY")?.trim();
    if (!relayEnv || !rawSeed || !RAW_ED25519_BASE64URL_PATTERN.test(rawSeed)) {
      return null;
    }
    const parsed = safeSync(() => {
      const seed = Buffer.from(rawSeed, "base64url");
      if (seed.length !== 32) {
        return null;
      }
      const privateKey = createPrivateKey({
        key: Buffer.concat([ED25519_PKCS8_PREFIX, seed]),
        format: "der",
        type: "pkcs8",
      });
      return { env: relayEnv, privateKey };
    });
    return "ok" in parsed ? parsed.ok : null;
  },
);

function normalizeConfiguredCn2RelayUrl(
  raw: string | undefined,
  envName: "OKOU_RELAY_CN2_US_URL" | "OKOU_RELAY_CN2_AP_URL",
): string | null {
  if (!raw) {
    return null;
  }
  const normalized = normalizeAllowedIrohRelayUrl(raw);
  if (!normalized) {
    L.warn("Ignoring disallowed CN2 relay URL configuration", { envName });
    return null;
  }
  return normalized;
}

const getConfiguredCn2Relays = envSingleton((): ConfiguredCn2Relays => {
  return {
    usUrl: normalizeConfiguredCn2RelayUrl(
      env("OKOU_RELAY_CN2_US_URL"),
      "OKOU_RELAY_CN2_US_URL",
    ),
    apUrl: normalizeConfiguredCn2RelayUrl(
      env("OKOU_RELAY_CN2_AP_URL"),
      "OKOU_RELAY_CN2_AP_URL",
    ),
  };
});

function isCn2RelayHostname(hostname: string): boolean {
  const firstLabel = hostname.split(".")[0] ?? "";
  return firstLabel === "cn2" || firstLabel.endsWith("-cn2");
}

function isCn2RelayUrl(url: string, config: ConfiguredCn2Relays): boolean {
  if (url === config.usUrl || url === config.apUrl) {
    return true;
  }
  const parsed = parseHttpsOrigin(url);
  return parsed !== null && isCn2RelayHostname(parsed.hostname);
}

function normalizeCountryCode(
  country: string | null | undefined,
): string | null {
  return country?.trim().toUpperCase() || null;
}

function scopesForCn2Relays(
  relayUrls: readonly string[],
  config: ConfiguredCn2Relays,
): readonly IrohRelayScope[] | undefined {
  const hasUs = config.usUrl !== null && relayUrls.includes(config.usUrl);
  const hasAp = config.apUrl !== null && relayUrls.includes(config.apUrl);
  if (!hasUs && !hasAp) {
    return undefined;
  }
  const scopes: IrohRelayScope[] = ["standard"];
  if (hasUs) {
    scopes.push("cn2-us");
  }
  if (hasAp) {
    scopes.push("cn2-ap");
  }
  return scopes;
}

/**
 * Signs a 24-hour Ed25519 relay token for `okou-relay`:
 * `okr1.<base64url(payload)>.<base64url(Ed25519 sig over "okr1." + base64url(payload))>`.
 * Returns `null` (fail closed) if `OKOU_RELAY_ENV` / `OKOU_RELAY_TOKEN_PRIVATE_KEY`
 * is missing or invalid, or if `userId`/`orgId` is empty.
 */
export function signIrohRelayToken(
  params: {
    readonly userId: string;
    readonly orgId: string;
    readonly scopes?: readonly IrohRelayScope[];
  },
  issuedAtSec = Math.floor(now() / 1000),
): string | null {
  const userId = params.userId.trim();
  const orgId = params.orgId.trim();
  if (!userId || !orgId) {
    return null;
  }
  const signingKey = getRelayTokenSigningKey();
  if (!signingKey) {
    return null;
  }
  const scopes =
    params.scopes && params.scopes.length > 0
      ? [...new Set(params.scopes)]
      : undefined;
  const payload: IrohRelayTokenClaims = {
    env: signingKey.env,
    userId,
    orgId,
    exp: issuedAtSec + IROH_RELAY_TOKEN_TTL_SECONDS,
    ...(scopes ? { scopes } : {}),
  };
  const encodedPayload = Buffer.from(JSON.stringify(payload), "utf8").toString(
    "base64url",
  );
  const signingInput = `${IROH_RELAY_TOKEN_PREFIX}.${encodedPayload}`;
  const signature = sign(
    null,
    Buffer.from(signingInput, "utf8"),
    signingKey.privateKey,
  ).toString("base64url");
  return `${signingInput}.${signature}`;
}

function parseRelayDirectoryBody(body: unknown): string[] | null {
  if (typeof body !== "object" || body === null) {
    return null;
  }
  const relays = (body as { readonly relays?: unknown }).relays;
  if (!Array.isArray(relays)) {
    return null;
  }
  const normalized: string[] = [];
  for (const entry of relays) {
    if (typeof entry !== "string") {
      return null;
    }
    const allowed = normalizeAllowedIrohRelayUrl(entry);
    if (!allowed) {
      return null;
    }
    normalized.push(allowed);
  }
  const unique = [...new Set(normalized)];
  return unique.length > 0 ? unique : null;
}

/**
 * Reads the active `okou-relay` fleet list from `GET https://relay.okou.site/v1/relays`
 * with an in-memory 5-minute TTL cache. On transient fetch failure, reuses the
 * last cached list if present; if unreachable with no cache, returns `null`
 * (fail closed, never falling back to hardcoded default relays or V2).
 */
export async function fetchOkouRelayUrls(
  signal?: AbortSignal,
): Promise<readonly string[] | null> {
  const cache = getRelayListCache();
  const nowMs = now();
  if (
    cache.entry &&
    nowMs - cache.entry.fetchedAtMs < RELAY_LIST_CACHE_TTL_MS
  ) {
    return cache.entry.urls;
  }
  const timeout = AbortSignal.timeout(RELAY_LIST_FETCH_TIMEOUT_MS);
  const settled = await settle(
    fetch(OKOU_RELAY_LIST_URL, {
      method: "GET",
      headers: { Accept: "application/json" },
      cache: "no-store",
      redirect: "error",
      signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
    }),
    signal,
  );
  if (!settled.ok) {
    L.warn("Failed to fetch Okou relay list", {
      url: OKOU_RELAY_LIST_URL,
      hasStaleCache: cache.entry !== null,
      error:
        settled.error instanceof Error
          ? settled.error.message
          : String(settled.error),
    });
    return cache.entry ? cache.entry.urls : null;
  }
  if (settled.value.status !== 200) {
    L.warn("Okou relay list returned non-200 status", {
      url: OKOU_RELAY_LIST_URL,
      status: settled.value.status,
      hasStaleCache: cache.entry !== null,
    });
    return cache.entry ? cache.entry.urls : null;
  }
  const jsonSettled = await settle(settled.value.json(), signal);
  if (!jsonSettled.ok) {
    L.warn("Failed to parse Okou relay list JSON", {
      url: OKOU_RELAY_LIST_URL,
      hasStaleCache: cache.entry !== null,
    });
    return cache.entry ? cache.entry.urls : null;
  }
  const urls = parseRelayDirectoryBody(jsonSettled.value);
  if (!urls) {
    L.warn("Okou relay list contained empty or untrusted entries", {
      url: OKOU_RELAY_LIST_URL,
      hasStaleCache: cache.entry !== null,
    });
    return cache.entry ? cache.entry.urls : null;
  }
  cache.entry = { urls, fetchedAtMs: nowMs };
  return urls;
}

function dedupeAllowedRelayUrls(urls: readonly (string | null)[]): string[] {
  const allowed: string[] = [];
  for (const raw of urls) {
    if (!raw) {
      continue;
    }
    const normalized = normalizeAllowedIrohRelayUrl(raw);
    if (normalized) {
      allowed.push(normalized);
    }
  }
  return [...new Set(allowed)];
}

async function selectDialerRelayUrls(
  params: {
    readonly normalizedTargetRelays: readonly string[];
    readonly targetHomeRelay: string | null;
    readonly targetHomeUsesConfiguredCn2: boolean;
    readonly cn2Allowed: boolean;
    readonly isChinaCaller: boolean;
    readonly config: ConfiguredCn2Relays;
  },
  signal?: AbortSignal,
): Promise<string[] | null> {
  const {
    normalizedTargetRelays,
    targetHomeRelay,
    targetHomeUsesConfiguredCn2,
    cn2Allowed,
    isChinaCaller,
    config,
  } = params;
  if (cn2Allowed && targetHomeUsesConfiguredCn2 && targetHomeRelay !== null) {
    if (!isChinaCaller && config.usUrl !== null) {
      // The home relay may change between registration and dial. Keep
      // advertised alternatives only while they are still configured.
      return dedupeAllowedRelayUrls([
        config.usUrl,
        ...normalizedTargetRelays.filter((url) => {
          return url === config.usUrl || url === config.apUrl;
        }),
      ]);
    }
    const cfRelays = await fetchOkouRelayUrls(signal);
    if (!cfRelays || cfRelays.length === 0) {
      return null;
    }
    const nonCn2TargetRelays = normalizedTargetRelays.filter((url) => {
      return !isCn2RelayUrl(url, config);
    });
    return isChinaCaller
      ? dedupeAllowedRelayUrls([
          targetHomeRelay,
          config.apUrl,
          config.usUrl,
          ...nonCn2TargetRelays,
          ...cfRelays,
        ])
      : dedupeAllowedRelayUrls([
          targetHomeRelay,
          ...nonCn2TargetRelays,
          ...cfRelays,
        ]);
  }
  const cfRelays = await fetchOkouRelayUrls(signal);
  if (!cfRelays || cfRelays.length === 0) {
    return null;
  }
  const safeTargetRelays = normalizedTargetRelays.filter((url) => {
    return !isCn2RelayUrl(url, config);
  });
  return dedupeAllowedRelayUrls([...safeTargetRelays, ...cfRelays]);
}

async function selectHostRelayUrls(
  cn2Allowed: boolean,
  isChinaCaller: boolean,
  config: ConfiguredCn2Relays,
  signal?: AbortSignal,
): Promise<string[] | null> {
  const cfRelays = await fetchOkouRelayUrls(signal);
  if (!cfRelays || cfRelays.length === 0) {
    return null;
  }
  return cn2Allowed && isChinaCaller
    ? dedupeAllowedRelayUrls([config.apUrl, config.usUrl, ...cfRelays])
    : [...cfRelays];
}

function analyzeRelayRoutingContext(
  params: ResolveIrohRelaySessionParams,
  config: ConfiguredCn2Relays,
) {
  const hasConfiguredCn2 = config.usUrl !== null || config.apUrl !== null;
  const isChinaCaller = normalizeCountryCode(params.callerCountry) === "CN";
  const normalizedTargetRelays = params.targetRelayUrls
    ? dedupeAllowedRelayUrls(params.targetRelayUrls)
    : undefined;
  const targetHomeRelay = normalizedTargetRelays?.[0] ?? null;
  const targetHomeUsesConfiguredCn2 =
    targetHomeRelay !== null &&
    (targetHomeRelay === config.usUrl || targetHomeRelay === config.apUrl);
  const needsEntitlementCheck =
    hasConfiguredCn2 &&
    (normalizedTargetRelays === undefined
      ? isChinaCaller
      : targetHomeUsesConfiguredCn2);
  return {
    isChinaCaller,
    normalizedTargetRelays,
    targetHomeRelay,
    targetHomeUsesConfiguredCn2,
    needsEntitlementCheck,
  };
}

/**
 * Resolves the active relay list and mints a fresh 24-hour Ed25519 relay token
 * for `{ userId, orgId }`, applying organization CN2 entitlement and regional /
 * target-home routing:
 * - Standard or overseas hosts receive only the Cloudflare relay fleet and a
 *   standard token (no CN2 scopes).
 * - Entitled mainland China hosts (`cf-ipcountry: CN`) receive `[ap-cn2, us-cn2, ...CF]`
 *   with matching `scopes` so `ap-cn2` wins as home relay while preserving CF fallback.
 * - Entitled non-CN dialers (e.g. US Sandboxes) dialing a host whose home relay is
 *   on CN2 receive US first and advertised, enabled CN2 candidates when US is
 *   configured so bulk return traffic stays on US CN2 GIA-E rather than CF or AP.
 * - Entitled CN dialers dialing a CN2 host receive `[targetHomeRelay, ap-cn2, us-cn2, ...CF]`.
 * - Non-entitled callers or callers dialing non-CN2 hosts have any CN2 URLs stripped
 *   and receive only standard Cloudflare relays and a standard token.
 */
export const resolveIrohRelaySession$ = command(
  async (
    { get },
    params: ResolveIrohRelaySessionParams,
    signal?: AbortSignal,
  ): Promise<IrohRelaySession | null> => {
    if (
      !params.userId.trim() ||
      !params.orgId.trim() ||
      !getRelayTokenSigningKey()
    ) {
      return null;
    }
    const config = getConfiguredCn2Relays();
    const ctx = analyzeRelayRoutingContext(params, config);

    let cn2Allowed = false;
    if (ctx.needsEntitlementCheck) {
      const [row] = await get(db$)
        .select({
          cn2RelayAllowed: orgPlanEntitlements.cn2RelayAllowed,
          status: orgPlanEntitlements.status,
        })
        .from(orgPlanEntitlements)
        .where(eq(orgPlanEntitlements.orgId, params.orgId))
        .limit(1);
      signal?.throwIfAborted();
      cn2Allowed =
        row?.cn2RelayAllowed === true &&
        runtimeStatusForEntitlement(row.status) === "active";
    }

    const relayUrls =
      ctx.normalizedTargetRelays === undefined
        ? await selectHostRelayUrls(
            cn2Allowed,
            ctx.isChinaCaller,
            config,
            signal,
          )
        : await selectDialerRelayUrls(
            {
              normalizedTargetRelays: ctx.normalizedTargetRelays,
              targetHomeRelay: ctx.targetHomeRelay,
              targetHomeUsesConfiguredCn2: ctx.targetHomeUsesConfiguredCn2,
              cn2Allowed,
              isChinaCaller: ctx.isChinaCaller,
              config,
            },
            signal,
          );
    if (!relayUrls || relayUrls.length === 0) {
      return null;
    }
    const scopes = cn2Allowed
      ? scopesForCn2Relays(relayUrls, config)
      : undefined;
    const relayToken = signIrohRelayToken({
      userId: params.userId,
      orgId: params.orgId,
      scopes,
    });
    return relayToken ? { relayUrls, relayToken } : null;
  },
);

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
 * Verifies Ed25519 proof-of-possession and strict relay URL allowlist
 * reported by an `okou-node` host.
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

  return {
    endpointId: transport.endpointId,
    relayUrls,
    directAddrs: [...new Set(transport.directAddrs)],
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
