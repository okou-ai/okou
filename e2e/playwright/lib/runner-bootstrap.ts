import { randomUUID } from "node:crypto";

import {
  isObject,
  previewHeaders,
  requestJson,
  RunnerApiError,
} from "./api-response";

const MOCK_CLAUDE_PROVIDER_TYPE = "claude-code-oauth-token";
const MOCK_CODEX_PROVIDER_TYPE = "codex-oauth-token";
const MOCK_CLAUDE_SECRET = "mock-oauth-token-for-e2e";
const MOCK_CODEX_ACCOUNT_ID = "e2e-mock-codex";
const MOCK_CODEX_EMAIL = "mock-codex@vm0-e2e.ai";
const MOCK_CODEX_PLAN_TYPE = "plus";
const MOCK_CODEX_REFRESH_TOKEN = "e2e-mock-codex-refresh-token";

type MockPersonalProviderType =
  | typeof MOCK_CLAUDE_PROVIDER_TYPE
  | typeof MOCK_CODEX_PROVIDER_TYPE;

const EMPTY_PERSONAL_TYPES: ReadonlySet<MockPersonalProviderType> = new Set();
const ALL_MOCK_PERSONAL_TYPES: ReadonlySet<MockPersonalProviderType> = new Set([
  MOCK_CLAUDE_PROVIDER_TYPE,
  MOCK_CODEX_PROVIDER_TYPE,
]);

export const RUNNER_BOOTSTRAP_ROLES = [
  {
    role: "runner-mock-claude",
    realAgent: false,
    mockSubscriptions: true,
  },
  {
    role: "runner-real-codex",
    realAgent: true,
    mockSubscriptions: false,
  },
  {
    role: "runner-real-codex-built-in",
    realAgent: true,
    mockSubscriptions: false,
  },
] as const;

export type RunnerBootstrapRoleConfig = (typeof RUNNER_BOOTSTRAP_ROLES)[number];
export type RunnerBootstrapRole = RunnerBootstrapRoleConfig["role"];

export interface RunnerBootstrapCredential {
  readonly token: string;
  readonly apiUrl: string;
}

export type RunnerBootstrapTarget = RunnerBootstrapRoleConfig & {
  readonly credential: RunnerBootstrapCredential;
};

export interface RunnerBootstrapOptions {
  readonly vercelAutomationBypassSecret?: string;
  readonly onRoleStart?: (role: RunnerBootstrapRole) => void;
  readonly onRoleFinish?: (role: RunnerBootstrapRole) => void;
}

export function bootstrapFailureMessage(error: unknown): string {
  if (error instanceof RunnerApiError) {
    return error.message;
  }
  return "Unexpected runner bootstrap failure";
}

export function parseRunnerBootstrapCredential(
  raw: unknown,
  role: RunnerBootstrapRole,
): RunnerBootstrapCredential {
  if (!isObject(raw)) {
    throw new RunnerApiError(
      `${role}: credentials file must contain a JSON object`,
    );
  }
  const { token, apiUrl } = raw;
  if (typeof token !== "string" || token.length === 0) {
    throw new RunnerApiError(`${role}: credentials file is missing token`);
  }
  if (typeof apiUrl !== "string" || apiUrl.length === 0) {
    throw new RunnerApiError(`${role}: credentials file is missing apiUrl`);
  }
  const parsed = URL.parse(apiUrl);
  if (
    !parsed ||
    (parsed.protocol !== "https:" && parsed.protocol !== "http:") ||
    parsed.username ||
    parsed.password ||
    parsed.pathname !== "/" ||
    parsed.search ||
    parsed.hash
  ) {
    throw new RunnerApiError(
      `${role}: credentials file contains an invalid apiUrl`,
    );
  }
  return { token, apiUrl: parsed.origin };
}

export async function bootstrapRunnerAccounts(
  targets: readonly RunnerBootstrapTarget[],
  options: RunnerBootstrapOptions = {},
): Promise<void> {
  validateBootstrapTargets(targets);
  const results = await Promise.allSettled(
    targets.map(async (target) => {
      options.onRoleStart?.(target.role);
      await bootstrapRunnerRole(target, options);
      options.onRoleFinish?.(target.role);
    }),
  );
  const failures = results.flatMap((result, index) =>
    result.status === "rejected"
      ? [`${targets[index].role}: ${bootstrapFailureMessage(result.reason)}`]
      : [],
  );
  if (failures.length > 0) {
    throw new RunnerApiError(failures.join("\n"));
  }
}

function validateBootstrapTargets(
  targets: readonly RunnerBootstrapTarget[],
): void {
  if (targets.length !== RUNNER_BOOTSTRAP_ROLES.length) {
    throw new RunnerApiError("Expected all three runner bootstrap targets");
  }
  const roles = new Set(targets.map((target) => target.role));
  if (roles.size !== RUNNER_BOOTSTRAP_ROLES.length) {
    throw new RunnerApiError("Expected three distinct runner bootstrap roles");
  }
  const tokens = new Set(targets.map((target) => target.credential.token));
  if (tokens.size !== targets.length) {
    throw new RunnerApiError(
      "Expected three distinct runner credentials for isolated accounts",
    );
  }
  const origins = new Set(targets.map((target) => target.credential.apiUrl));
  if (origins.size !== 1) {
    throw new RunnerApiError(
      "Expected all runner credentials to target the same preview API origin",
    );
  }
}

async function bootstrapRunnerRole(
  target: RunnerBootstrapTarget,
  options: RunnerBootstrapOptions,
): Promise<void> {
  if (!target.mockSubscriptions) {
    const models = await requestBootstrapJson(
      target.credential,
      "GET",
      "/api/run-models",
      options,
    );
    assertRunModels(models, EMPTY_PERSONAL_TYPES);
    await configureAutoAndRuntime(target.credential, target.realAgent, options);
    return;
  }

  const providers = await requestBootstrapJson(
    target.credential,
    "GET",
    "/api/me/model-providers",
    options,
  );
  const connected = inspectMockPersonalProviders(providers);
  const initialModels = await requestBootstrapJson(
    target.credential,
    "GET",
    "/api/run-models",
    options,
  );
  assertRunModels(initialModels, connected);

  // Pin the mocked runtime before provisioning synthetic subscription accounts.
  await configureAutoAndRuntime(target.credential, false, options);

  let provisioned = false;
  if (!connected.has(MOCK_CLAUDE_PROVIDER_TYPE)) {
    const response = await requestBootstrapJson(
      target.credential,
      "POST",
      "/api/me/model-providers",
      {
        ...options,
        body: {
          type: MOCK_CLAUDE_PROVIDER_TYPE,
          secret: MOCK_CLAUDE_SECRET,
        },
      },
    );
    assertProviderType(response, MOCK_CLAUDE_PROVIDER_TYPE);
    provisioned = true;
  }
  if (!connected.has(MOCK_CODEX_PROVIDER_TYPE)) {
    const response = await requestBootstrapJson(
      target.credential,
      "POST",
      "/api/me/model-providers",
      {
        ...options,
        body: buildMockCodexProviderPayload(),
      },
    );
    assertProviderType(response, MOCK_CODEX_PROVIDER_TYPE);
    provisioned = true;
  }
  if (provisioned) {
    const finalModels = await requestBootstrapJson(
      target.credential,
      "GET",
      "/api/run-models",
      options,
    );
    assertRunModels(finalModels, ALL_MOCK_PERSONAL_TYPES);
  }
}

async function configureAutoAndRuntime(
  credential: RunnerBootstrapCredential,
  realAgent: boolean,
  options: RunnerBootstrapOptions,
): Promise<void> {
  await requestBootstrapJson(credential, "PUT", "/api/user-model-preference", {
    ...options,
    body: { selectedModel: null, serviceTier: null },
  });
  const switches = await requestBootstrapJson(
    credential,
    "POST",
    "/api/feature-switches",
    {
      ...options,
      body: { switches: { _realAgentInPreview: realAgent } },
    },
  );
  if (
    !isObject(switches) ||
    !isObject(switches.effectiveSwitches) ||
    switches.effectiveSwitches._realAgentInPreview !== realAgent
  ) {
    throw new RunnerApiError(
      `POST /api/feature-switches did not confirm _realAgentInPreview=${String(realAgent)}`,
    );
  }
}

async function requestBootstrapJson(
  credential: RunnerBootstrapCredential,
  method: "GET" | "POST" | "PUT",
  path: string,
  options: {
    readonly vercelAutomationBypassSecret?: string;
    readonly body?: unknown;
  },
): Promise<unknown> {
  const headers = previewHeaders(options.vercelAutomationBypassSecret);
  headers.set("Authorization", `Bearer ${credential.token}`);
  headers.set("x-client-request-id", randomUUID());
  return await requestJson(
    `${method} ${path}`,
    new URL(path, credential.apiUrl),
    {
      method,
      retryPreview404: true,
      headers,
      body:
        options.body === undefined ? undefined : JSON.stringify(options.body),
    },
  );
}

function inspectMockPersonalProviders(
  body: unknown,
): ReadonlySet<MockPersonalProviderType> {
  if (!isObject(body) || !Array.isArray(body.modelProviders)) {
    throw new RunnerApiError(
      "GET /api/me/model-providers returned an invalid payload",
    );
  }
  const connected = new Set<MockPersonalProviderType>();
  for (const entry of body.modelProviders) {
    if (!isObject(entry)) {
      throw new RunnerApiError(
        "GET /api/me/model-providers returned a non-object provider",
      );
    }
    const { type, isActive, needsReconnect, accountEmail, planType } = entry;
    if (
      type !== MOCK_CLAUDE_PROVIDER_TYPE &&
      type !== MOCK_CODEX_PROVIDER_TYPE
    ) {
      throw new RunnerApiError(
        "GET /api/me/model-providers returned an unexpected provider type",
      );
    }
    if (connected.has(type)) {
      throw new RunnerApiError(
        `GET /api/me/model-providers returned duplicate ${type} providers`,
      );
    }
    if (isActive !== true || needsReconnect !== false) {
      throw new RunnerApiError(
        `GET /api/me/model-providers returned an unhealthy ${type} provider`,
      );
    }
    if (
      type === MOCK_CODEX_PROVIDER_TYPE &&
      (accountEmail !== MOCK_CODEX_EMAIL || planType !== MOCK_CODEX_PLAN_TYPE)
    ) {
      throw new RunnerApiError(
        "GET /api/me/model-providers returned an unexpected Codex mock identity",
      );
    }
    connected.add(type);
  }
  return connected;
}

function isCanonicalAutoModel(entry: unknown): boolean {
  return (
    isObject(entry) &&
    entry.model === "auto" &&
    entry.modelProviderId === null &&
    isObject(entry.memberEffective) &&
    entry.memberEffective.providerType === "built-in" &&
    entry.memberEffective.credentialScope === "org"
  );
}

function assertRunModels(
  body: unknown,
  expectedPersonalTypes: ReadonlySet<MockPersonalProviderType>,
): void {
  if (
    !isObject(body) ||
    "defaultModel" in body ||
    !Array.isArray(body.models) ||
    body.models.length === 0 ||
    !isCanonicalAutoModel(body.models[0])
  ) {
    throw new RunnerApiError(
      "GET /api/run-models did not return a canonical Auto entry",
    );
  }
  const extras = body.models.slice(1);
  if (expectedPersonalTypes.size === 0) {
    if (extras.length !== 0) {
      throw new RunnerApiError(
        "GET /api/run-models returned unexpected models for a fresh account",
      );
    }
    return;
  }
  let hasClaudeModel = false;
  let hasCodexModel = false;
  for (const entry of extras) {
    if (
      !isObject(entry) ||
      typeof entry.model !== "string" ||
      !isObject(entry.memberEffective) ||
      entry.memberEffective.credentialScope !== "member" ||
      (entry.memberEffective.providerType !== MOCK_CLAUDE_PROVIDER_TYPE &&
        entry.memberEffective.providerType !== MOCK_CODEX_PROVIDER_TYPE) ||
      !expectedPersonalTypes.has(entry.memberEffective.providerType)
    ) {
      throw new RunnerApiError(
        "GET /api/run-models returned a model outside the connected personal providers",
      );
    }
    if (
      entry.model === "claude-sonnet-5-5" &&
      entry.memberEffective.providerType === MOCK_CLAUDE_PROVIDER_TYPE
    ) {
      hasClaudeModel = true;
    }
    if (
      entry.model === "gpt-6-astra" &&
      entry.memberEffective.providerType === MOCK_CODEX_PROVIDER_TYPE
    ) {
      hasCodexModel = true;
    }
  }
  if (expectedPersonalTypes.has(MOCK_CLAUDE_PROVIDER_TYPE) && !hasClaudeModel) {
    throw new RunnerApiError(
      "GET /api/run-models did not include claude-sonnet-5-5 for connected Claude provider",
    );
  }
  if (expectedPersonalTypes.has(MOCK_CODEX_PROVIDER_TYPE) && !hasCodexModel) {
    throw new RunnerApiError(
      "GET /api/run-models did not include gpt-6-astra for connected Codex provider",
    );
  }
}

function assertProviderType(
  body: unknown,
  expectedType: MockPersonalProviderType,
): void {
  if (
    !isObject(body) ||
    !isObject(body.provider) ||
    body.provider.type !== expectedType
  ) {
    throw new RunnerApiError(
      `POST /api/me/model-providers did not confirm ${expectedType}`,
    );
  }
}

function base64UrlJson(value: unknown): string {
  return Buffer.from(JSON.stringify(value), "utf8").toString("base64url");
}

// The native Codex behavioral suite selects a personal subscription. These
// credentials are synthetic and the preview runtime stays mocked; no real
// subscription credential enters CI.
function buildMockCodexProviderPayload() {
  const exp = Math.floor(Date.now() / 1000) + 86_400;
  const header = base64UrlJson({ alg: "none", typ: "JWT" });
  const accessToken = `${header}.${base64UrlJson({ exp })}.mock-signature`;
  const idToken = `${header}.${base64UrlJson({
    exp,
    email: MOCK_CODEX_EMAIL,
    "https://api.openai.com/auth": {
      chatgpt_account_id: MOCK_CODEX_ACCOUNT_ID,
      chatgpt_plan_type: MOCK_CODEX_PLAN_TYPE,
    },
  })}.mock-signature`;
  const authJson = JSON.stringify({
    OPENAI_API_KEY: null,
    tokens: {
      access_token: accessToken,
      refresh_token: MOCK_CODEX_REFRESH_TOKEN,
      id_token: idToken,
      account_id: MOCK_CODEX_ACCOUNT_ID,
    },
  });
  return {
    type: MOCK_CODEX_PROVIDER_TYPE,
    authMethod: "auth_json",
    secrets: { CODEX_AUTH_JSON: authJson },
  };
}
