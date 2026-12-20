import { command } from "ccstate";
import { and, desc, eq, inArray, or, sql } from "drizzle-orm";
import {
  createPrivateKey,
  createPublicKey,
  sign,
  verify,
  type KeyObject,
} from "node:crypto";

import {
  MAX_IROH_RELAY_URLS,
  type IrohHostTransport,
  type IrohSandboxTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";

import type { ComputerUseIrohTransport } from "@okouai/db/jsonb-contracts/computer-use-host";
import type { SandboxIrohTransport } from "@okouai/db/jsonb-contracts/sandbox-node";
import { irohRelayNodes as nodes } from "@okouai/db/runtime/iroh-relay";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgIrohRelayScopes as grants } from "@okouai/db/schema/iroh-relay";
import { env, envSingleton } from "../../lib/env";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { now } from "../../lib/time";
import { db$ } from "../external/db";
import { safeSync } from "../utils";
import { runtimeStatusForEntitlement } from "./org-plan-entitlement-read.service";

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

export const IROH_RELAY_TOKEN_PREFIX = "okr1";
export const IROH_RELAY_TOKEN_TTL_SECONDS = 24 * 60 * 60;
const RAW_ED25519_BASE64URL_PATTERN = /^[A-Za-z0-9_-]{43}$/u;

export type OkouRelayEnv = "preview" | "staging" | "production";

export interface IrohRelayTokenClaims {
  readonly env: OkouRelayEnv;
  readonly userId: string;
  readonly orgId: string;
  readonly exp: number;
  readonly scopes: readonly string[];
}

export interface IrohRelaySession {
  readonly relayUrls: readonly string[];
  readonly relayRegions: Record<string, string>;
  readonly relayToken: string;
}

export interface ResolveIrohRelaySessionParams {
  readonly userId: string;
  readonly orgId: string;
  readonly targetRelayUrls?: readonly string[];
}

function parseHttpsOrigin(raw: string): {
  readonly origin: string;
  readonly host: string;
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
    return { origin: parsed.origin, host: parsed.host };
  });
  return "ok" in result ? result.ok : null;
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
    readonly scopes: readonly string[];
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
  const payload: IrohRelayTokenClaims = {
    env: signingKey.env,
    userId,
    orgId,
    exp: issuedAtSec + IROH_RELAY_TOKEN_TTL_SECONDS,
    scopes: [...new Set(params.scopes)].sort(),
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
    const db = get(db$);
    const [plan] = await db
      .select({
        cn2RelayAllowed: orgPlanEntitlements.cn2RelayAllowed,
        relayScopes: sql`CASE
          WHEN ${orgPlanEntitlements.source} = 'stripe_subscription'
            AND ${orgPlanEntitlements.stripeSubscriptionId} IS NOT NULL
          THEN ${orgPlanEntitlements.sourceMetadata} ->> 'relayScopes'
        END`.mapWith(nullableDriverValueDecoder(pgTextDecoder)),
        status: orgPlanEntitlements.status,
      })
      .from(orgPlanEntitlements)
      .where(eq(orgPlanEntitlements.orgId, params.orgId))
      .limit(1);
    signal?.throwIfAborted();

    // Explicit org grants supplement standard access and live subscription benefits.
    const includedScopes = ["standard"];
    if (plan && runtimeStatusForEntitlement(plan.status) === "active") {
      // An explicit subscription list supersedes the legacy all-CN2 switch.
      // Only exact matches against the directory can enter the signed token.
      if (plan.relayScopes !== null) {
        for (const entry of plan.relayScopes.split(",")) {
          const scope = entry.trim();
          if (scope) {
            includedScopes.push(scope);
          }
        }
      } else if (plan.cn2RelayAllowed) {
        includedScopes.push("cn2-us", "cn2-ap");
      }
    }
    const orgScopes = db
      .select({ scope: grants.scope })
      .from(grants)
      .where(eq(grants.orgId, params.orgId));

    // A target can promote its current home, never supply an address or grant.
    const home = params.targetRelayUrls?.[0];
    const preferred = home ? parseHttpsOrigin(home)?.host : undefined;
    const selected = await db
      .select({
        hostname: nodes.hostname,
        scope: nodes.scope,
        region: nodes.region,
      })
      .from(nodes)
      .where(
        and(
          eq(nodes.enabled, true),
          or(
            inArray(nodes.scope, includedScopes),
            inArray(nodes.scope, orgScopes),
          ),
        ),
      )
      .orderBy(
        ...(preferred ? [desc(eq(nodes.hostname, preferred))] : []),
        // Keep the cutoff stable across database locales.
        sql`${nodes.hostname} COLLATE "C"`,
      )
      .limit(MAX_IROH_RELAY_URLS);
    signal?.throwIfAborted();
    if (selected.length === 0) {
      return null;
    }
    const relayUrls: string[] = [];
    const relayRegions: Record<string, string> = {};
    for (const { hostname, region } of selected) {
      relayUrls.push(`https://${hostname}`);
      if (region) {
        relayRegions[hostname] = region;
      }
    }
    const relayToken = signIrohRelayToken({
      userId: params.userId,
      orgId: params.orgId,
      scopes: selected.map(({ scope }) => {
        return scope;
      }),
    });
    return relayToken ? { relayUrls, relayRegions, relayToken } : null;
  },
);

export function verifyEd25519Hex(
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

// Peers can report a stale home. Treat origins only as hints. The directory
// query above supplies every address and scope returned to the dialer.
function validateRelayList(relayUrls: readonly string[]): string[] | null {
  const normalized: string[] = [];
  for (const raw of relayUrls) {
    const parsed = parseHttpsOrigin(raw);
    if (!parsed) {
      return null;
    }
    normalized.push(parsed.origin);
  }
  return [...new Set(normalized)];
}

/**
 * Verifies Ed25519 proof-of-possession and relay origin syntax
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
 * Verifies Ed25519 proof-of-possession and relay origin syntax for a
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
