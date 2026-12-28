import { randomUUID, createHmac, hkdfSync } from "node:crypto";

import {
  CAPABILITIES,
  Capability,
} from "@okouai/api-contracts/contracts/capabilities";
import { REMOTE_AGENT_TOKEN_PREFIX } from "@okouai/api-contracts/contracts/remote-devices";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  workflowImportSourceSchema,
  type WorkflowImportSource,
} from "@okouai/api-contracts/contracts/workflow-import-source";
import {
  array,
  boolean,
  literal,
  number,
  object,
  string,
  uuid,
  type input,
  type infer as zInfer,
} from "zod";

import { runnerHeartbeatGenerationSchema } from "@okouai/api-contracts/contracts/runner-primitives";

import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { safeJsonParse } from "../utils";
import {
  RunAgentClaims,
  NodeAssignment,
  CliAuth,
  FirewallAuth,
  SandboxAuth,
  SkillImportAuth,
} from "../../types/auth";
import { singleton } from "../../lib/singleton";

const SKILL_IMPORT_SESSION_TTL_SECONDS = 24 * 60 * 60;

const SANDBOX_TOKEN_PREFIX = "vm0_sandbox_";
const FIREWALL_TOKEN_PREFIX = "vm0_firewall_";
const PAT_TOKEN_PREFIX = "vm0_pat_";
// Skill import sessions carry their own prefix so the upload handler is the
// only code that can accept them. They are never registered as a general auth
// token type, so no other route can be reached with one.
const SKILL_IMPORT_TOKEN_PREFIX = "vm0_skillimport_v2_";
// Covers the runner's two-hour execution budget plus claim, startup,
// finalization, and terminal report time.
const RUN_CONTROL_TOKEN_TTL_SECONDS = 3 * 60 * 60;

interface OkouTokenOptions {
  readonly chatThreadId?: string;
  readonly nodeAccess: boolean;
  readonly dataSearchEnabled: boolean;
}

const jwtBaseSchema = object({
  userId: string().min(1),
  scope: string(),
  iat: number(),
  exp: number(),
});

const runIdentityPayloadSchema = jwtBaseSchema.extend({
  runId: string().min(1),
  orgId: string().min(1),
});

const sandboxTokenPayloadSchema = runIdentityPayloadSchema.extend({
  scope: literal("sandbox"),
  threadId: uuid().nullable(),
  threadHidden: boolean().optional(),
  modelBillable: boolean(),
  modelUsageProvider: string().min(1).nullable(),
});

interface SandboxTokenClaims {
  readonly threadHidden?: boolean;
  readonly threadId: string | null;
  readonly modelBillable: boolean;
  readonly modelUsageProvider: string | null;
}

// The firewall resolver and post-Run Memory archive lookup require this
// host-only scope before checking the Run's authority.
const firewallTokenPayloadSchema = runIdentityPayloadSchema.extend({
  scope: literal("firewall"),
});

function isAgentCapability(value: string): value is Capability {
  return CAPABILITIES.some((capability) => {
    return capability === value;
  });
}

// Capability names are open-ended at the token boundary so tokens issued by a
// newer API remain valid on an older API. The validated output remains closed
// to known capabilities so unknown names cannot grant permissions.
const agentCapabilitiesSchema = array(string().min(1))
  .transform((capabilities) => {
    return capabilities.filter(isAgentCapability);
  })
  .readonly();

const okouTokenPayloadSchema = jwtBaseSchema.extend({
  scope: literal("okou"),
  runId: string().min(1),
  orgId: string().min(1),
  chatThreadId: uuid().optional(),
  browserSessionId: uuid().optional(),
  nodeAssignment: object({
    runnerId: uuid(),
    heartbeatGeneration: runnerHeartbeatGenerationSchema,
  }).optional(),
  capabilities: agentCapabilitiesSchema,
});

// A distinct signed scope lets a remote credential reach only explicitly
// admitted device operations. It cannot satisfy Run or owner authentication.
const remoteAgentSchema = jwtBaseSchema
  .extend({
    scope: literal("remote-agent"),
    orgId: string().min(1),
    capabilities: agentCapabilitiesSchema,
    browserSessionId: uuid(),
  })
  .strict();

const cliTokenPayloadSchema = jwtBaseSchema.extend({
  scope: literal("cli"),
  orgId: string().min(1),
  tokenId: string().min(1),
});

const skillImportTokenPayloadSchema = jwtBaseSchema.extend({
  scope: literal("skill-import"),
  orgId: string().min(1),
  provider: workflowImportSourceSchema,
  sessionId: uuid(),
});

type JwtPayloadInput =
  | input<typeof sandboxTokenPayloadSchema>
  | input<typeof firewallTokenPayloadSchema>
  | input<typeof okouTokenPayloadSchema>
  | input<typeof remoteAgentSchema>
  | input<typeof cliTokenPayloadSchema>
  | input<typeof skillImportTokenPayloadSchema>;

function base64UrlEncode(data: Buffer | string): string {
  const buffer = typeof data === "string" ? Buffer.from(data) : data;
  return buffer.toString("base64url");
}

function base64UrlDecode(data: string): Buffer {
  return Buffer.from(data, "base64url");
}

function deriveJwtKey(): Buffer {
  const masterKey = Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex");
  return Buffer.from(
    hkdfSync("sha256", masterKey, "", "jwt-sandbox-signing", 32),
  );
}

type FeatureEnabled = (key: FeatureSwitchKey) => boolean;

function runCapabilities(
  featureEnabled: FeatureEnabled,
  { nodeAccess, dataSearchEnabled }: OkouTokenOptions,
): Capability[] {
  const wechat = featureEnabled(FeatureSwitchKey.WechatIntegration);
  const enabled: Record<Capability, boolean> = {
    "subscription-usage:read": featureEnabled(
      FeatureSwitchKey.UsageSubscriptionTokens,
    ),
    "wechat:read": wechat,
    "wechat:write": wechat,
    "lark:write": featureEnabled(FeatureSwitchKey.LarkIntegration),
    "banking:read": featureEnabled(FeatureSwitchKey.Banking),
    "data-search:read": dataSearchEnabled,
    "computer-use:write": nodeAccess,
    "computer-use:update": nodeAccess,
    "computer-use:shell:write": nodeAccess,
    "sandbox-node:publish": nodeAccess,
  };
  return CAPABILITIES.filter((capability) => {
    return enabled[capability];
  });
}

const getJwtKey = singleton((): Buffer => {
  return deriveJwtKey();
});

function signJwt(payload: JwtPayloadInput): string {
  const header = { alg: "HS256", typ: "JWT" };
  const headerEncoded = base64UrlEncode(JSON.stringify(header));
  const payloadEncoded = base64UrlEncode(JSON.stringify(payload));
  const data = `${headerEncoded}.${payloadEncoded}`;
  const signature = createHmac("sha256", getJwtKey()).update(data).digest();
  return `${data}.${base64UrlEncode(signature)}`;
}

function verifyJwtPayload(rawJwt: string): unknown {
  const parts = rawJwt.split(".");
  if (parts.length !== 3) {
    return null;
  }

  const [headerEncoded, payloadEncoded, signatureEncoded] = parts;
  if (!headerEncoded || !payloadEncoded || !signatureEncoded) {
    return null;
  }

  const data = `${headerEncoded}.${payloadEncoded}`;
  const expectedSignature = createHmac("sha256", getJwtKey())
    .update(data)
    .digest();
  const actualSignature = base64UrlDecode(signatureEncoded);

  if (
    expectedSignature.length !== actualSignature.length ||
    !expectedSignature.equals(actualSignature)
  ) {
    return null;
  }

  const parsed = safeJsonParse(base64UrlDecode(payloadEncoded).toString());
  if (parsed === undefined) {
    return null;
  }

  const base = jwtBaseSchema.safeParse(parsed);
  if (!base.success || base.data.exp < Math.floor(now() / 1000)) {
    return null;
  }
  return parsed;
}

function verifyPrefixedToken(token: string, prefix: string): unknown {
  if (!token.startsWith(prefix)) {
    return null;
  }

  return verifyJwtPayload(token.slice(prefix.length));
}

export function isSandboxToken(token: string): boolean {
  return token.startsWith(SANDBOX_TOKEN_PREFIX);
}

export function isPatToken(token: string): boolean {
  return token.startsWith(PAT_TOKEN_PREFIX);
}

export function verifySandboxToken(token: string): SandboxAuth | null {
  const parsed = sandboxTokenPayloadSchema.safeParse(
    verifyPrefixedToken(token, SANDBOX_TOKEN_PREFIX),
  );

  if (!parsed.success) {
    return null;
  }

  return {
    scope: parsed.data.scope,
    userId: parsed.data.userId,
    runId: parsed.data.runId,
    orgId: parsed.data.orgId,
    threadId: parsed.data.threadId,
    modelBillable: parsed.data.modelBillable,
    modelUsageProvider: parsed.data.modelUsageProvider,
  };
}

export function verifyFirewallToken(token: string): FirewallAuth | null {
  const parsed = firewallTokenPayloadSchema.safeParse(
    verifyPrefixedToken(token, FIREWALL_TOKEN_PREFIX),
  );
  if (!parsed.success) {
    return null;
  }
  return {
    scope: parsed.data.scope,
    userId: parsed.data.userId,
    runId: parsed.data.runId,
    orgId: parsed.data.orgId,
  };
}

// Only dispatch knows the selected owner. Preserve the admitted identity,
// capabilities and expiry across candidates without mutating the shared input.
export function bindNodeAssignment(
  token: string,
  runId: string,
  { runnerId, heartbeatGeneration }: NodeAssignment,
): string {
  const parsed = okouTokenPayloadSchema.safeParse(
    verifyPrefixedToken(token, SANDBOX_TOKEN_PREFIX),
  );
  if (
    !parsed.success ||
    parsed.data.runId !== runId ||
    parsed.data.nodeAssignment ||
    !parsed.data.capabilities.includes("sandbox-node:publish")
  ) {
    throw new Error("Expected an unassigned Node-capable Run token");
  }
  return (
    SANDBOX_TOKEN_PREFIX +
    signJwt({
      ...parsed.data,
      nodeAssignment: { runnerId, heartbeatGeneration },
    })
  );
}

export function verifyOkouToken(token: string): RunAgentClaims | null {
  const parsed = okouTokenPayloadSchema.safeParse(
    verifyPrefixedToken(token, SANDBOX_TOKEN_PREFIX),
  );

  if (!parsed.success) {
    return null;
  }

  return {
    userId: parsed.data.userId,
    runId: parsed.data.runId,
    orgId: parsed.data.orgId,
    ...(parsed.data.chatThreadId
      ? { chatThreadId: parsed.data.chatThreadId }
      : {}),
    ...(parsed.data.browserSessionId
      ? { browserSessionId: parsed.data.browserSessionId }
      : {}),
    ...(parsed.data.nodeAssignment
      ? { nodeAssignment: parsed.data.nodeAssignment }
      : {}),
    capabilities: parsed.data.capabilities,
  };
}

export function verifyRemoteAgentToken(token: string) {
  const parsed = remoteAgentSchema.safeParse(
    verifyPrefixedToken(token, REMOTE_AGENT_TOKEN_PREFIX),
  );
  return parsed.success && parsed.data.exp > Math.floor(now() / 1000)
    ? parsed.data
    : null;
}

/** A first-party session delegates only device discovery, requests and
 * optionally dialing. No refresh, device administration or owner authority. */
export function issueRemoteAgentSession(
  owner: { userId: string; orgId: string },
  connect: boolean,
) {
  const iat = Math.floor(now() / 1000);
  const expiresAt = iat + 10 * 60;
  const capabilities: Capability[] = ["computer-use:write"];
  if (connect) {
    capabilities.push("computer-use:shell:write");
  }
  return {
    token:
      REMOTE_AGENT_TOKEN_PREFIX +
      signJwt({
        scope: "remote-agent",
        userId: owner.userId,
        orgId: owner.orgId,
        capabilities,
        browserSessionId: randomUUID(),
        iat,
        exp: expiresAt,
      }),
    expiresAt,
  };
}

export function verifyCliToken(token: string): CliAuth | null {
  const parsed = cliTokenPayloadSchema.safeParse(
    verifyPrefixedToken(token, PAT_TOKEN_PREFIX),
  );

  if (!parsed.success) {
    return null;
  }

  return {
    userId: parsed.data.userId,
    orgId: parsed.data.orgId,
    tokenId: parsed.data.tokenId,
  };
}

export function generateSandboxToken(
  userId: string,
  runId: string,
  orgId: string,
  claims: SandboxTokenClaims,
): string {
  const nowSeconds = Math.floor(now() / 1000);
  const payload: zInfer<typeof sandboxTokenPayloadSchema> = {
    scope: "sandbox",
    userId,
    runId,
    orgId,
    threadId: claims.threadId,
    threadHidden: claims.threadHidden,
    modelBillable: claims.modelBillable,
    modelUsageProvider: claims.modelUsageProvider,
    iat: nowSeconds,
    exp: nowSeconds + RUN_CONTROL_TOKEN_TTL_SECONDS,
  };

  return SANDBOX_TOKEN_PREFIX + signJwt(payload);
}

export function generateFirewallToken(
  userId: string,
  runId: string,
  orgId: string,
): string {
  const nowSeconds = Math.floor(now() / 1000);
  return (
    FIREWALL_TOKEN_PREFIX +
    signJwt({
      scope: "firewall",
      userId,
      runId,
      orgId,
      iat: nowSeconds,
      exp: nowSeconds + RUN_CONTROL_TOKEN_TTL_SECONDS,
    })
  );
}

export function generateOkouToken(
  userId: string,
  runId: string,
  orgId: string,
  featureEnabled: FeatureEnabled,
  options: OkouTokenOptions,
): string {
  const nowSeconds = Math.floor(now() / 1000);
  const payload: zInfer<typeof okouTokenPayloadSchema> = {
    scope: "okou",
    browserSessionId: randomUUID(),
    userId,
    runId,
    orgId,
    ...(options.chatThreadId ? { chatThreadId: options.chatThreadId } : {}),
    capabilities: runCapabilities(featureEnabled, options),
    iat: nowSeconds,
    exp: nowSeconds + 2 * 60 * 60,
  };
  return SANDBOX_TOKEN_PREFIX + signJwt(payload);
}

export function verifySkillImportToken(token: string): SkillImportAuth | null {
  const parsed = skillImportTokenPayloadSchema.safeParse(
    verifyPrefixedToken(token, SKILL_IMPORT_TOKEN_PREFIX),
  );

  if (!parsed.success) {
    return null;
  }

  return {
    userId: parsed.data.userId,
    orgId: parsed.data.orgId,
    provider: parsed.data.provider,
    sessionId: parsed.data.sessionId,
  };
}

export function generateSkillImportToken(
  userId: string,
  orgId: string,
  provider: WorkflowImportSource,
  sessionId: string,
): { readonly token: string; readonly expiresAt: Date } {
  const nowSeconds = Math.floor(now() / 1000);
  const expiresAtSeconds = nowSeconds + SKILL_IMPORT_SESSION_TTL_SECONDS;
  const payload: zInfer<typeof skillImportTokenPayloadSchema> = {
    scope: "skill-import",
    userId,
    orgId,
    provider,
    sessionId,
    iat: nowSeconds,
    exp: expiresAtSeconds,
  };

  return {
    token: SKILL_IMPORT_TOKEN_PREFIX + signJwt(payload),
    expiresAt: new Date(expiresAtSeconds * 1000),
  };
}

export function generateCliToken(
  userId: string,
  orgId: string,
  tokenId: string,
): string {
  const nowSeconds = Math.floor(now() / 1000);
  const payload: zInfer<typeof cliTokenPayloadSchema> = {
    scope: "cli",
    userId,
    orgId,
    tokenId,
    iat: nowSeconds,
    exp: nowSeconds + 90 * 24 * 60 * 60,
  };

  return PAT_TOKEN_PREFIX + signJwt(payload);
}
