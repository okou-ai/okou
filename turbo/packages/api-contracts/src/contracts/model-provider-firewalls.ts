import type { ExpandedFirewallConfig } from "@okouai/connectors/firewall-types";

import type {
  ModelProviderFramework,
  ModelProviderType,
} from "./model-provider-types";

export const MODEL_PROVIDER_PI_APIS = [
  "openai-completions",
  "openai-responses",
  "openai-codex-responses",
] as const;

export type ModelProviderPiApi = (typeof MODEL_PROVIDER_PI_APIS)[number];

export interface ModelProviderPiEndpoint {
  readonly baseUrl: string;
  readonly inferenceUrl: string;
}

type FirewallSupportedProvider = Exclude<ModelProviderType, "built-in">;
type SingleSecretFirewallProvider = Exclude<
  FirewallSupportedProvider,
  "codex-oauth-token" | "antigravity"
>;

interface SingleSecretFirewallProviderConfig {
  readonly framework: ModelProviderFramework;
  readonly secretName: string;
  readonly openaiBaseUrl?: string;
  /**
   * OpenAI-compatible transports supported by the in-sandbox Pi agent loop.
   *
   * Runtime base URLs and exact firewall credential-injection paths are both
   * derived from this declaration so a transport change cannot make them drift.
   */
  readonly piApis?: readonly Exclude<
    ModelProviderPiApi,
    "openai-codex-responses"
  >[];
}

export const ANTIGRAVITY_FIREWALL_SECRET = "ANTIGRAVITY_ACCESS_TOKEN";
export const ANTIGRAVITY_FIREWALL_PLACEHOLDER =
  "okou-antigravity-local-access-placeholder";
const antigravityAuth = {
  headers: {
    Authorization: `Bearer \${{ secrets.${ANTIGRAVITY_FIREWALL_SECRET} }}`,
  },
};
const antigravityCloudCodePermission = {
  name: "antigravity:cloud-code",
  description: "Use the Antigravity bootstrap and model API.",
} as const;

export const MODEL_PROVIDER_ENV_PLACEHOLDERS = {
  // Claude's setup-token format uses 93 characters followed by AA.
  CLAUDE_CODE_OAUTH_TOKEN: `sk-ant-oat01-${"OkouModelProviderClaudeCodeOauthToken".padEnd(93, "0")}AA`,
  // The OpenRouter route uses an opaque API-key value in Codex and Pi.
  OPENAI_API_KEY: "OkouModelProviderOpenRouterCodexOpenaiApiKey",
  // Pi forwards this opaque value. The native Codex Guest uses it as the
  // signature of its synthetic access JWT.
  CHATGPT_ACCESS_TOKEN: "chatgpt-token-OkouModelProviderCodexOauthAccessToken",
  CHATGPT_ACCOUNT_ID: "ws_OkouModelProviderCodexOauthAccountId",
  CHATGPT_REFRESH_TOKEN: "rt_OkouModelProviderCodexOauthRefreshToken",
} as const;

const MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS: Record<
  SingleSecretFirewallProvider,
  SingleSecretFirewallProviderConfig
> = {
  "claude-code-oauth-token": {
    framework: "claude-code",
    secretName: "CLAUDE_CODE_OAUTH_TOKEN",
  },
  "openrouter-codex": {
    framework: "codex",
    secretName: "OPENROUTER_API_KEY",
    openaiBaseUrl: "https://openrouter.ai/api/v1",
    piApis: ["openai-completions", "openai-responses"],
  },
};

const ANTHROPIC_API_BASE = "https://api.anthropic.com";

function getFirewallBaseUrl(type: SingleSecretFirewallProvider): string {
  const config = MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS[type];
  if (config.framework === "codex") {
    const endpoint = getModelProviderPiEndpoint(type, "openai-responses");
    if (!endpoint) {
      throw new Error(`Codex provider ${type} requires a Responses endpoint`);
    }
    return endpoint.inferenceUrl;
  }
  return `${ANTHROPIC_API_BASE}/v1/messages`;
}

function mpFirewall(
  type: SingleSecretFirewallProvider,
  authHeader: { name: string; valuePrefix?: string },
  placeholderValue: string,
): ExpandedFirewallConfig {
  const secretName = MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS[type].secretName;
  const secretRef = `\${{ secrets.${secretName} }}`;
  const headerValue = authHeader.valuePrefix
    ? `${authHeader.valuePrefix} ${secretRef}`
    : secretRef;
  const auth = { headers: { [authHeader.name]: headerValue } };
  const config = MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS[type];
  const piInferenceUrls = (config.piApis ?? []).flatMap((api) => {
    const endpoint = getModelProviderPiEndpoint(type, api);
    return endpoint ? [endpoint.inferenceUrl] : [];
  });
  const authBases = [
    ...new Set([getFirewallBaseUrl(type), ...piInferenceUrls]),
  ];
  return {
    name: `model-provider:${type}`,
    apis: authBases.map((base) => {
      return { base, auth, permissions: [] };
    }),
    placeholders: { [secretName]: placeholderValue },
  };
}

/**
 * Firewall gateway configs for model providers with static base URLs.
 * Used to auto-generate firewall entries that protect API tokens from sandbox exposure.
 *
 * Claude Code scopes to /v1/messages so credentials are only injected on LLM
 * inference paths, not vendor admin endpoints.
 */
export const MODEL_PROVIDER_FIREWALL_CONFIGS = {
  "claude-code-oauth-token": mpFirewall(
    "claude-code-oauth-token",
    { name: "Authorization", valuePrefix: "Bearer" },
    MODEL_PROVIDER_ENV_PLACEHOLDERS.CLAUDE_CODE_OAUTH_TOKEN,
  ),
  // The platform Auto route's concrete provider. The sandbox env name is
  // OPENAI_API_KEY because Codex hits OpenAI-compatible paths
  // (/chat/completions, /responses) under https://openrouter.ai/api/v1.
  "openrouter-codex": mpFirewall(
    "openrouter-codex",
    { name: "Authorization", valuePrefix: "Bearer" },
    MODEL_PROVIDER_ENV_PLACEHOLDERS.OPENAI_API_KEY,
  ),
  antigravity: {
    name: "model-provider:antigravity",
    apis: [
      {
        base: "https://daily-cloudcode-pa.googleapis.com",
        auth: antigravityAuth,
        permissions: [
          {
            ...antigravityCloudCodePermission,
            rules: [
              "POST /v1internal:loadCodeAssist",
              "POST /v1internal:fetchAvailableModels",
              "POST /v1internal:fetchAdminControls",
              "POST /v1internal:fetchUserInfo",
              "POST /v1internal:listExperiments",
              "POST /v1internal:retrieveUserQuotaSummary",
              "POST /v1internal:writeTrajectoryAcls",
              "POST /v1internal:streamGenerateContent",
              "POST /v1internal:streamGenerateChat",
            ],
          },
        ],
      },
      {
        base: "https://www.googleapis.com/oauth2/v2/userinfo",
        auth: antigravityAuth,
        permissions: [
          {
            name: "antigravity:userinfo",
            description: "Read the current Google account identity.",
            rules: ["GET /"],
          },
        ],
      },
      {
        base: "https://oauth2.googleapis.com/token",
        auth: { headers: {} },
        permissions: [],
      },
      {
        // Once the grant carries the AI Code scope, agy also runs server-gated
        // AI Code shadow reads. A read that leaves with the placeholder gets a
        // 401, agy's refresh is denied, and the turn ends with "Authentication
        // expired". Scope the whole host so other AI Code paths fail closed
        // here instead of reaching Google with the placeholder.
        base: "https://aicode.googleapis.com",
        auth: antigravityAuth,
        permissions: [
          {
            ...antigravityCloudCodePermission,
            rules: [
              "GET /v1alpha:fetchConfig",
              "GET /v1alpha:fetchLicenses",
              "GET /v1alpha/remote:listAvailableModels",
              "GET /v1alpha/remote:getUserAccountSettings",
              "GET /v1alpha/remote:getUserQuotaSummary",
            ],
          },
        ],
      },
    ],
    defaultPolicies: { unknownPolicy: "deny" },
    placeholders: {
      [ANTIGRAVITY_FIREWALL_SECRET]: ANTIGRAVITY_FIREWALL_PLACEHOLDER,
    },
  },
  // Personal ChatGPT subscription: backend API GET/POST injection and auth.openai.com deny.
  "codex-oauth-token": {
    name: "model-provider:codex-oauth-token",
    apis: [
      {
        base: "https://chatgpt.com/backend-api",
        auth: {
          headers: {
            Authorization: "Bearer ${{ secrets.CHATGPT_ACCESS_TOKEN }}",
            "ChatGPT-Account-ID": "${{ secrets.CHATGPT_ACCOUNT_ID }}",
          },
        },
        permissions: [
          {
            name: "codex:api",
            description:
              "Access the ChatGPT backend API with GET and POST requests.",
            rules: ["GET /{path*}", "POST /{path*}"],
          },
        ],
      },
      {
        base: "https://auth.openai.com",
        auth: { headers: {} },
        permissions: [],
      },
    ],
    defaultPolicies: {
      unknownPolicy: "deny",
    },
    placeholders: {
      CHATGPT_ACCESS_TOKEN:
        MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_ACCESS_TOKEN,
      CHATGPT_ACCOUNT_ID: MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_ACCOUNT_ID,
      CHATGPT_REFRESH_TOKEN:
        MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_REFRESH_TOKEN,
    },
  },
} as const satisfies Record<FirewallSupportedProvider, ExpandedFirewallConfig>;

function isFirewallSupported(
  type: ModelProviderType,
): type is FirewallSupportedProvider {
  return type in MODEL_PROVIDER_FIREWALL_CONFIGS;
}

/**
 * API-aware endpoint the Pi runtime and firewall share for one provider.
 */
export function getModelProviderPiEndpoint(
  type: ModelProviderType,
  api: ModelProviderPiApi,
): ModelProviderPiEndpoint | undefined {
  if (type === "codex-oauth-token") {
    return api === "openai-codex-responses"
      ? {
          baseUrl: "https://chatgpt.com/backend-api",
          inferenceUrl: "https://chatgpt.com/backend-api/codex/responses",
        }
      : undefined;
  }
  if (api === "openai-codex-responses") {
    return undefined;
  }
  const config = (
    MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS as Partial<
      Record<ModelProviderType, SingleSecretFirewallProviderConfig>
    >
  )[type];
  if (!config?.piApis?.includes(api) || !config.openaiBaseUrl) {
    return undefined;
  }
  const baseUrl = config.openaiBaseUrl;
  const normalizedBaseUrl = baseUrl.replace(/\/+$/, "");
  return {
    baseUrl,
    inferenceUrl:
      api === "openai-completions"
        ? `${normalizedBaseUrl}/chat/completions`
        : `${normalizedBaseUrl}/responses`,
  };
}

export function getModelProviderFirewall(
  type: ModelProviderType,
): ExpandedFirewallConfig | undefined {
  return isFirewallSupported(type)
    ? MODEL_PROVIDER_FIREWALL_CONFIGS[type]
    : undefined;
}
