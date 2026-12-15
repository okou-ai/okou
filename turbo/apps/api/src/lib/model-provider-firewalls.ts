import type { ExpandedFirewallConfig } from "@okouai/connectors/firewall-types";
import { MODEL_PROVIDER_ENV_PLACEHOLDERS } from "@okouai/api-contracts/contracts/model-provider-env-placeholders";
import type {
  ModelProviderFramework,
  ModelProviderType,
} from "@okouai/api-contracts/contracts/model-provider-types";

export const MODEL_PROVIDER_PI_APIS = [
  "openai-completions",
  "openai-responses",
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
  readonly piApis?: readonly ModelProviderPiApi[];
}

export const ANTIGRAVITY_FIREWALL_SECRET = "ANTIGRAVITY_ACCESS_TOKEN";
export const ANTIGRAVITY_QUOTA_SUMMARY_PERMISSION = "antigravity:quota-summary";
const antigravityAuth = {
  headers: {
    Authorization: `Bearer \${{ secrets.${ANTIGRAVITY_FIREWALL_SECRET} }}`,
  },
} as const;
const antigravityCloudCodePermission = {
  name: "antigravity:cloud-code",
  description: "Use the Antigravity bootstrap and model API.",
} as const;
const antigravityQuotaSummaryPermission = {
  name: ANTIGRAVITY_QUOTA_SUMMARY_PERMISSION,
  description: "Read the Antigravity account's subscription quota summary.",
} as const;
const antigravityCloudCodeExtendedPermission = {
  name: "antigravity:cloud-code-extended",
  description:
    "Use non-essential Antigravity Cloud Code metadata and telemetry endpoints.",
} as const;
const antigravityAiCodeShadowPermission = {
  name: "antigravity:aicode-shadow",
  description: "Use Antigravity AI Code shadow read endpoints.",
} as const;

const MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS = {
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
} as const satisfies Record<
  SingleSecretFirewallProvider,
  SingleSecretFirewallProviderConfig
>;

const ANTHROPIC_API_BASE = "https://api.anthropic.com";

function getFirewallBaseUrl(type: SingleSecretFirewallProvider): string {
  const config: SingleSecretFirewallProviderConfig =
    MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS[type];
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
  const config: SingleSecretFirewallProviderConfig =
    MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS[type];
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
              // Required by agy getUserStatus() startup eligibility check.
              "POST /v1internal:loadCodeAssist",
              "POST /v1internal:fetchAvailableModels",
              "POST /v1internal:fetchUserInfo",
              // Pure inference endpoints.
              "POST /v1internal:generateContent",
              "POST /v1internal:streamGenerateContent",
            ],
          },
          {
            ...antigravityQuotaSummaryPermission,
            rules: ["POST /v1internal:retrieveUserQuotaSummary"],
          },
          {
            ...antigravityCloudCodeExtendedPermission,
            rules: [
              "POST /v1internal:fetchAdminControls",
              "POST /v1internal:listExperiments",
              "POST /v1internal:writeTrajectoryAcls",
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
        // AI Code shadow reads. Scope the whole host so disallowed paths fail
        // closed with 403 here instead of reaching Google with the placeholder
        // (which would return 401 and trigger "Authentication expired").
        base: "https://aicode.googleapis.com",
        auth: antigravityAuth,
        permissions: [
          {
            ...antigravityAiCodeShadowPermission,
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
    defaultPolicies: {
      unknownPolicy: "deny",
      deny: [
        antigravityQuotaSummaryPermission.name,
        antigravityCloudCodeExtendedPermission.name,
        antigravityAiCodeShadowPermission.name,
      ],
    },
    placeholders: {
      [ANTIGRAVITY_FIREWALL_SECRET]:
        MODEL_PROVIDER_ENV_PLACEHOLDERS.ANTIGRAVITY_ACCESS_TOKEN,
    },
  },
  // Only minimal runtime requests are allowed. Explicit denials also cover older Runner catalogs.
  "codex-oauth-token": {
    name: "model-provider:codex-oauth-token",
    apis: [
      {
        base: "https://chatgpt.com/backend-api",
        auth: {
          headers: {
            Authorization: `Bearer \${{ secrets.CHATGPT_ACCESS_TOKEN }}`,
            "ChatGPT-Account-ID": `\${{ secrets.CHATGPT_ACCOUNT_ID }}`,
          },
        },
        permissions: [
          {
            name: "codex:api",
            description:
              "Run Codex inference and read its routing, model, and quota metadata.",
            rules: [
              // Responses uses GET for WebSocket and POST for HTTP streaming.
              "GET /codex/responses",
              "POST /codex/responses",
              "GET /codex/models",
              // Codex resolves the selected workspace before opening a turn.
              "GET /wham/accounts/check",
              // Codex checks remaining quota before updating local memories.
              "GET /wham/usage",
            ],
          },
          {
            name: "codex:api-broad",
            description:
              "Legacy broad GET/POST access to the ChatGPT backend API.",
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
    defaultPolicies: { deny: ["codex:api-broad"], unknownPolicy: "deny" },
    placeholders: {
      CHATGPT_ACCESS_TOKEN:
        MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_ACCESS_TOKEN,
      CHATGPT_ACCOUNT_ID: MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_ACCOUNT_ID,
      CHATGPT_REFRESH_TOKEN:
        MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_REFRESH_TOKEN,
    },
  },
} as const satisfies Record<FirewallSupportedProvider, ExpandedFirewallConfig>;

export const CLAUDE_CODE_OAUTH_USAGE_FIREWALL_NAME =
  "model-provider:claude-code-oauth-usage";
export const CLAUDE_CODE_OAUTH_USAGE_PERMISSION = "claude-code:oauth-usage";
export const CLAUDE_CODE_OAUTH_USAGE_FIREWALL_CONFIG = {
  name: CLAUDE_CODE_OAUTH_USAGE_FIREWALL_NAME,
  apis: [
    {
      base: `${ANTHROPIC_API_BASE}/api/oauth/usage`,
      auth: {
        headers: {
          Authorization: `Bearer \${{ secrets.${MODEL_PROVIDER_FIREWALL_PROVIDER_CONFIGS["claude-code-oauth-token"].secretName} }}`,
        },
      },
      permissions: [
        {
          name: CLAUDE_CODE_OAUTH_USAGE_PERMISSION,
          description:
            "Read the Claude Code account's subscription usage snapshot.",
          rules: ["GET /"],
        },
      ],
    },
  ],
  defaultPolicies: {
    unknownPolicy: "deny",
    deny: [CLAUDE_CODE_OAUTH_USAGE_PERMISSION],
  },
  placeholders: {
    CLAUDE_CODE_OAUTH_TOKEN:
      MODEL_PROVIDER_ENV_PLACEHOLDERS.CLAUDE_CODE_OAUTH_TOKEN,
  },
} as const satisfies ExpandedFirewallConfig;

export function getRunnerModelProviderFirewalls(): readonly ExpandedFirewallConfig[] {
  return [
    ...Object.values(MODEL_PROVIDER_FIREWALL_CONFIGS),
    CLAUDE_CODE_OAUTH_USAGE_FIREWALL_CONFIG,
  ];
}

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
