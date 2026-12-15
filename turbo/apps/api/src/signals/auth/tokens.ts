import { createHmac, hkdfSync } from "node:crypto";

import {
  CAPABILITIES,
  Capability,
} from "@okouai/api-contracts/contracts/capabilities";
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
  record,
  string,
  uuid,
  type input,
  type infer as zInfer,
} from "zod";

import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";

import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { safeJsonParse } from "../utils";
import {
  AgentAuth,
  CliAuth,
  EphemeralSubscriptionUsageAuth,
  FirewallAuth,
  SandboxAuth,
  SkillImportAuth,
} from "../../types/auth";
import { singleton } from "../../lib/singleton";

const SKILL_IMPORT_SESSION_TTL_SECONDS = 24 * 60 * 60;
const EPHEMERAL_SUBSCRIPTION_USAGE_TOKEN_TTL_SECONDS = 90;

const SANDBOX_TOKEN_PREFIX = "vm0_sandbox_";
const FIREWALL_TOKEN_PREFIX = "vm0_firewall_";
const PAT_TOKEN_PREFIX = "vm0_pat_";
// Skill import sessions carry their own prefix so the upload handler is the
// only code that can accept them. They are never registered as a general auth
// token type, so no other route can be reached with one.
const SKILL_IMPORT_TOKEN_PREFIX = "vm0_skillimport_v2_";
const EPHEMERAL_SUBSCRIPTION_USAGE_TOKEN_PREFIX = "vm0_sub_usage_";
// Covers the runner's two-hour execution budget plus claim, startup,
// finalization, and terminal report time.
const RUN_CONTROL_TOKEN_TTL_SECONDS = 3 * 60 * 60;

const CONDITIONAL_CAPABILITIES = [
  ["phone-use:read", FeatureSwitchKey.PhoneUse],
  ["phone-use:write", FeatureSwitchKey.PhoneUse],
  ["banking:read", FeatureSwitchKey.Banking],
  ["lark:write", FeatureSwitchKey.LarkIntegration],
  ["lark:read", FeatureSwitchKey.LarkOfficialBot],
  ["wechat:read", FeatureSwitchKey.WechatIntegration],
  ["wechat:write", FeatureSwitchKey.WechatIntegration],
  ["whatsapp:write", FeatureSwitchKey.WhatsappIntegration],
] as const satisfies readonly (readonly [Capability, FeatureSwitchKey])[];

const AGENT_EXCLUDED_CAPABILITIES = [
  "agent:delete",
] as const satisfies readonly Capability[];

interface OkouTokenOptions {
  readonly chatThreadId?: string;
  readonly personalExecution?: boolean;
  readonly dataSearchEnabled?: boolean;
  readonly customConnectorSourceIds?: Readonly<Record<string, string>>;
  readonly builtinConnectorSourceIds?: Readonly<Record<string, string>>;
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
  modelBillable: boolean(),
  modelUsageProvider: string().min(1).nullable(),
});

export interface SandboxTokenBillingClaims {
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
  capabilities: agentCapabilitiesSchema,
  cloudBrowserEnabled: literal(true).optional(),
  customConnectorSourceIds: record(uuid(), uuid()).optional(),
  builtinConnectorSourceIds: record(connectorSlugSchema, uuid()).optional(),
});

type OkouTokenClaims = Omit<zInfer<typeof okouTokenPayloadSchema>, "scope">;

const cliTokenPayloadSchema = jwtBaseSchema.extend({
  scope: literal("cli"),
  orgId: string().min(1),
  tokenId: string().min(1),
});

const composeJobTokenPayloadSchema = jwtBaseSchema.extend({
  scope: literal("compose-job"),
  jobId: string().min(1),
});

const skillImportTokenPayloadSchema = jwtBaseSchema.extend({
  scope: literal("skill-import"),
  orgId: string().min(1),
  provider: workflowImportSourceSchema,
  sessionId: uuid(),
});

const ephemeralSubscriptionUsageTokenPayloadSchema = jwtBaseSchema.extend({
  scope: literal("ephemeral-subscription-usage"),
  orgId: string().min(1),
  accountId: uuid(),
  readId: uuid(),
  allowDetails: boolean(),
});

type JwtPayloadInput =
  | input<typeof sandboxTokenPayloadSchema>
  | input<typeof firewallTokenPayloadSchema>
  | input<typeof okouTokenPayloadSchema>
  | input<typeof cliTokenPayloadSchema>
  | input<typeof composeJobTokenPayloadSchema>
  | input<typeof skillImportTokenPayloadSchema>
  | input<typeof ephemeralSubscriptionUsageTokenPayloadSchema>;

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

function featureSwitchForCapability(
  capabilitySwitches: readonly (readonly [Capability, FeatureSwitchKey])[],
  capability: Capability,
): FeatureSwitchKey | undefined {
  return capabilitySwitches.find(([entryCapability]) => {
    return entryCapability === capability;
  })?.[1];
}

/**
 * Answers whether a feature switch is enabled for the token's user. The
 * caller evaluates switches; this module only maps capabilities to keys.
 */
type FeatureEnabled = (key: FeatureSwitchKey) => boolean;

function isAgentCapabilityEnabled(
  capability: Capability,
  featureEnabled: FeatureEnabled,
): boolean {
  if (
    capability === "lark:write" &&
    featureEnabled(FeatureSwitchKey.LarkOfficialBot)
  ) {
    return true;
  }
  const featureSwitch = featureSwitchForCapability(
    CONDITIONAL_CAPABILITIES,
    capability,
  );
  if (featureSwitch === undefined) {
    return true;
  }

  return featureEnabled(featureSwitch);
}

function isCapabilityAvailableToAgent(
  capability: Capability,
  options: OkouTokenOptions | undefined,
): boolean {
  if (
    capability === "instructions:read" ||
    capability === "instructions:write" ||
    capability === "project:read" ||
    capability === "project:write" ||
    capability === "suggestion:read" ||
    capability === "suggestion:write"
  ) {
    return options?.personalExecution === true;
  }
  if (
    AGENT_EXCLUDED_CAPABILITIES.some((excludedCapability) => {
      return excludedCapability === capability;
    })
  ) {
    return false;
  }
  if (capability === "data-search:read") {
    return options?.dataSearchEnabled !== false;
  }
  if (capability === "browser:read" || capability === "browser:write") {
    return true;
  }
  return true;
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

export function verifyOkouToken(token: string): AgentAuth | null {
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
    capabilities: parsed.data.capabilities,
    ...(parsed.data.cloudBrowserEnabled
      ? { cloudBrowserEnabled: parsed.data.cloudBrowserEnabled }
      : {}),
    ...(parsed.data.customConnectorSourceIds
      ? { customConnectorSourceIds: parsed.data.customConnectorSourceIds }
      : {}),
    ...(parsed.data.builtinConnectorSourceIds
      ? { builtinConnectorSourceIds: parsed.data.builtinConnectorSourceIds }
      : {}),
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
  billing: SandboxTokenBillingClaims,
): string {
  const nowSeconds = Math.floor(now() / 1000);
  const payload: zInfer<typeof sandboxTokenPayloadSchema> = {
    scope: "sandbox",
    userId,
    runId,
    orgId,
    threadId: billing.threadId,
    modelBillable: billing.modelBillable,
    modelUsageProvider: billing.modelUsageProvider,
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
  options?: OkouTokenOptions,
): string {
  return signOkouToken(
    buildOkouTokenClaims(userId, runId, orgId, featureEnabled, options),
  );
}

function buildOkouTokenClaims(
  userId: string,
  runId: string,
  orgId: string,
  featureEnabled: FeatureEnabled,
  options: OkouTokenOptions | undefined,
): OkouTokenClaims {
  const nowSeconds = Math.floor(now() / 1000);
  const capabilities: Capability[] = [];
  for (const capability of CAPABILITIES) {
    if (!isCapabilityAvailableToAgent(capability, options)) {
      continue;
    }
    if (isAgentCapabilityEnabled(capability, featureEnabled)) {
      capabilities.push(capability);
    }
  }
  return {
    userId,
    runId,
    orgId,
    ...(options?.chatThreadId ? { chatThreadId: options.chatThreadId } : {}),
    capabilities,
    ...(capabilities.includes("browser:write")
      ? { cloudBrowserEnabled: true as const }
      : {}),
    ...(options?.customConnectorSourceIds
      ? { customConnectorSourceIds: options.customConnectorSourceIds }
      : {}),
    ...(options?.builtinConnectorSourceIds
      ? { builtinConnectorSourceIds: options.builtinConnectorSourceIds }
      : {}),
    iat: nowSeconds,
    exp: nowSeconds + 2 * 60 * 60,
  };
}

function signOkouToken(claims: OkouTokenClaims): string {
  const payload: zInfer<typeof okouTokenPayloadSchema> = {
    scope: "okou",
    ...claims,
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

export function verifyEphemeralSubscriptionUsageToken(
  token: string,
): EphemeralSubscriptionUsageAuth | null {
  const parsed = ephemeralSubscriptionUsageTokenPayloadSchema.safeParse(
    verifyPrefixedToken(token, EPHEMERAL_SUBSCRIPTION_USAGE_TOKEN_PREFIX),
  );
  if (!parsed.success) {
    return null;
  }
  return {
    userId: parsed.data.userId,
    orgId: parsed.data.orgId,
    accountId: parsed.data.accountId,
    readId: parsed.data.readId,
    allowDetails: parsed.data.allowDetails,
  };
}

export function generateEphemeralSubscriptionUsageToken(args: {
  readonly userId: string;
  readonly orgId: string;
  readonly accountId: string;
  readonly readId: string;
  readonly allowDetails: boolean;
}): string {
  const nowSeconds = Math.floor(now() / 1000);
  const payload: zInfer<typeof ephemeralSubscriptionUsageTokenPayloadSchema> = {
    scope: "ephemeral-subscription-usage",
    userId: args.userId,
    orgId: args.orgId,
    accountId: args.accountId,
    readId: args.readId,
    allowDetails: args.allowDetails,
    iat: nowSeconds,
    exp: nowSeconds + EPHEMERAL_SUBSCRIPTION_USAGE_TOKEN_TTL_SECONDS,
  };

  return EPHEMERAL_SUBSCRIPTION_USAGE_TOKEN_PREFIX + signJwt(payload);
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
