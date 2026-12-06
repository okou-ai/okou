import {
  MODEL_PROVIDER_TYPE_IDS,
  isBuiltInModelProviderType,
  type ModelProviderType,
} from "@okouai/api-contracts/contracts/model-provider-types";
import {
  MODEL_PROVIDER_LABELS,
  type ModelProviderCodexRuntimeConfig,
} from "@okouai/api-contracts/contracts/model-providers";

/**
 * Secret field configuration for multi-secret providers
 */
interface SecretFieldConfig {
  required: boolean;
  /**
   * When true, this secret is persisted server-side and MUST NOT flow to the
   * runner/sandbox. Used for OAuth refresh tokens and ID tokens that the
   * server holds for refresh + plan-type validation but the sandbox must
   * never see (per #7365). Honored by `resolveMultiAuthProviderSecrets`.
   */
  serverOnly?: boolean;
}

/**
 * Auth method configuration for providers with multiple auth options
 */
interface AuthMethodConfig {
  secrets: Record<string, SecretFieldConfig>;
}

export type ModelProviderEnvBindings = Record<string, string>;

export type ModelProviderCodexRuntimeCapabilities = Pick<
  ModelProviderCodexRuntimeConfig,
  "supportsWebsockets"
>;

const MODEL_PROVIDER_CODEX_RUNTIME_CAPABILITIES = {
  "openrouter-codex": {
    supportsWebsockets: false,
  },
} as const satisfies Partial<
  Record<ModelProviderType, ModelProviderCodexRuntimeCapabilities>
>;

// Retirement and replacement are owned by the global model catalog
// (`run_model_catalog.replaced_by`).
export const RETIRED_RUN_MODEL_MESSAGE =
  "This model has been retired. Select another available model.";

/**
 * Plan policy of one catalog model (`run_model_catalog`) for organizations
 * whose plan restricts Built-in models.
 */
export interface RestrictedPlanModelAccess {
  readonly builtInOnRestrictedPlans: boolean;
}

/**
 * Plan access of a catalog model on a route. A restricted plan runs only
 * catalog models flagged `builtInOnRestrictedPlans`, and only on Built-in
 * routes (a missing or unknown provider type is treated as Built-in). A
 * member's personal subscription route is not a plan entitlement; when the
 * subscription is verified the API decides access before it calls this (it
 * passes an unrestricted plan). A model outside the catalog (`access` undefined) is
 * never allowed on a restricted plan.
 */
export function getCatalogRunModelRouteAccess(
  access: RestrictedPlanModelAccess | undefined,
  providerType: string | null | undefined,
  restrictedBuiltInModels = false,
): "allowed" | "pro_required" {
  if (!restrictedBuiltInModels) {
    return "allowed";
  }
  const ownRoute = MODEL_PROVIDER_TYPE_IDS.some((type) => {
    return type === providerType && !isBuiltInModelProviderType(type);
  });
  return !ownRoute && access?.builtInOnRestrictedPlans === true
    ? "allowed"
    : "pro_required";
}

/**
 * Backend Model Provider type configuration: maps type to framework, secret
 * names, multi-auth definitions, and sandbox environment bindings.
 *
 * For providers with `envBindings`, the secret is mapped to framework variables:
 * - `$secret` → the stored single secret (`secretName`)
 * - `$secrets.X` → lookup secret X from the `authMethods` secrets map
 * - `$model` → the selected model
 * - Other values are passed through as literals
 */
const BUILT_IN_MODEL_PROVIDER_CONFIG = {
  // Auto's protocol provider is `openrouter-codex`.
  framework: "codex",
  label: MODEL_PROVIDER_LABELS["built-in"],
} as const;

export const MODEL_PROVIDER_TYPES = {
  "claude-code-oauth-token": {
    framework: "claude-code" as const,
    secretName: "CLAUDE_CODE_OAUTH_TOKEN",
    label: MODEL_PROVIDER_LABELS["claude-code-oauth-token"],
    envBindings: {
      CLAUDE_CODE_OAUTH_TOKEN: "$secret",
      ANTHROPIC_MODEL: "$model",
    } satisfies ModelProviderEnvBindings,
  },
  // Concrete provider behind the platform Auto route (OpenAI Responses via
  // OpenRouter).
  "openrouter-codex": {
    framework: "codex" as const,
    secretName: "OPENROUTER_API_KEY",
    label: MODEL_PROVIDER_LABELS["openrouter-codex"],
    envBindings: {
      OPENAI_API_KEY: "$secret",
      OPENAI_BASE_URL: "https://openrouter.ai/api/v1",
      OPENAI_MODEL: "$model",
    } satisfies ModelProviderEnvBindings,
  },
  "codex-oauth-token": {
    framework: "codex" as const,
    label: MODEL_PROVIDER_LABELS["codex-oauth-token"],
    authMethods: {
      // Paste-based auth: client posts CODEX_AUTH_JSON, server parses it via
      // codex-auth-json-parser.ts and persists the four derived CHATGPT_*
      // fields. The raw blob is NEVER stored. The wire-shape secret
      // (CODEX_AUTH_JSON) is declared optional+serverOnly so the contract
      // accepts it on POST without persisting; the four CHATGPT_* fields are
      // the canonical stored secrets and the firewall layer reads from those.
      auth_json: {
        secrets: {
          CODEX_AUTH_JSON: {
            required: false,
            serverOnly: true,
          },
          // CHATGPT_ACCESS_TOKEN and CHATGPT_ACCOUNT_ID reach the sandbox env
          // as placeholder values (substituted by the firewall token-replacement
          // layer at egress) — keeping them non-serverOnly preserves the
          // placeholder injection path. CHATGPT_REFRESH_TOKEN and
          // CHATGPT_ID_TOKEN stay serverOnly per the #7365 invariant. The
          // server-side parser populates all four from CODEX_AUTH_JSON.
          CHATGPT_ACCESS_TOKEN: {
            required: true,
          },
          CHATGPT_REFRESH_TOKEN: {
            required: true,
            serverOnly: true,
          },
          CHATGPT_ACCOUNT_ID: {
            required: true,
          },
          CHATGPT_ID_TOKEN: {
            required: true,
            serverOnly: true,
          },
        },
      },
    } satisfies Record<string, AuthMethodConfig>,
    envBindings: {
      CHATGPT_ACCESS_TOKEN: "$secrets.CHATGPT_ACCESS_TOKEN",
      CHATGPT_ACCOUNT_ID: "$secrets.CHATGPT_ACCOUNT_ID",
      OPENAI_MODEL: "$model",
    } satisfies ModelProviderEnvBindings,
  },
  // Internal staff pilot: stores the member's Google refresh token and optional
  // cached access token. It has no launch framework until runs can be admitted
  // for this provider.
  antigravity: {
    secretName: "ANTIGRAVITY_REFRESH_TOKEN",
    optionalSecretNames: ["ANTIGRAVITY_ACCESS_TOKEN"] as const,
    label: MODEL_PROVIDER_LABELS.antigravity,
  },
  "built-in": BUILT_IN_MODEL_PROVIDER_CONFIG,
} as const satisfies Record<ModelProviderType, unknown>;

const CANONICAL_RUN_MODEL_ALIASES: Readonly<Record<string, string>> = {
  "deepseek/deepseek-v4.1-flash": "deepseek-v4.1-flash",
  "deepseek/deepseek-v4-flash": "deepseek-v4-flash",
  "deepseek/deepseek-v4-pro": "deepseek-v4-pro",
  "anthropic/claude-fable-5.1": "claude-fable-5-1",
  "anthropic/claude-fable-5": "claude-fable-5",
  "anthropic/claude-opus-5.5": "claude-opus-5-5",
  "anthropic/claude-opus-5": "claude-opus-5",
  "anthropic/claude-opus-4.8": "claude-opus-4-8",
  "anthropic/claude-sonnet-5-5": "claude-sonnet-5-5",
  "anthropic/claude-sonnet-5": "claude-sonnet-5",
  "anthropic/claude-sonnet-4.6": "claude-sonnet-4-6",
};

export function normalizeRunModelId(model: string): string {
  return CANONICAL_RUN_MODEL_ALIASES[model] ?? model;
}

/**
 * Get secret name for a single-secret model provider type
 * Returns undefined for multi-auth providers
 */
export function getSecretNameForType(
  type: ModelProviderType,
): string | undefined {
  const config = MODEL_PROVIDER_TYPES[type];
  if (!config) {
    return undefined;
  }
  return "secretName" in config ? config.secretName : undefined;
}

/**
 * Get all allowed stored secret names for a single-secret model provider type,
 * including optional server-managed cached access tokens.
 */
export function getAllowedSecretNamesForType(
  type: ModelProviderType,
): readonly string[] {
  const config = MODEL_PROVIDER_TYPES[type];
  if (!config || !("secretName" in config)) {
    return [];
  }
  const optional =
    "optionalSecretNames" in config ? config.optionalSecretNames : [];
  return [config.secretName, ...optional];
}

/**
 * Check if a model provider type has multiple auth methods
 */
export function hasAuthMethods(type: ModelProviderType): boolean {
  const config = MODEL_PROVIDER_TYPES[type];
  if (!config) {
    return false;
  }
  return "authMethods" in config;
}

/**
 * Get secrets config for a specific auth method
 * Returns undefined if provider doesn't have auth methods or auth method doesn't exist
 */
export function getSecretsForAuthMethod(
  type: ModelProviderType,
  authMethod: string,
): Record<string, SecretFieldConfig> | undefined {
  const config = MODEL_PROVIDER_TYPES[type];
  const authMethods: Record<string, AuthMethodConfig> | undefined =
    "authMethods" in config ? config.authMethods : undefined;
  if (!authMethods || !(authMethod in authMethods)) {
    return undefined;
  }
  const method = authMethods[authMethod];
  return method?.secrets;
}

/**
 * Get secret names for a specific auth method
 * Returns array of secret names required for the auth method
 */
export function getSecretNamesForAuthMethod(
  type: ModelProviderType,
  authMethod: string,
): string[] | undefined {
  const secrets = getSecretsForAuthMethod(type, authMethod);
  if (!secrets) {
    return undefined;
  }
  return Object.keys(secrets);
}

/**
 * Get runtime environment bindings for a model provider type.
 * Returns undefined for providers without env bindings (use secret directly).
 */
export function getModelProviderEnvBindings(
  type: ModelProviderType,
): ModelProviderEnvBindings | undefined {
  const config = MODEL_PROVIDER_TYPES[type];
  return "envBindings" in config ? config.envBindings : undefined;
}

/**
 * Get Codex runtime capabilities that apply independently from model metadata.
 */
export function getModelProviderCodexRuntimeCapabilities(
  type: ModelProviderType,
): ModelProviderCodexRuntimeCapabilities | undefined {
  return type === "openrouter-codex"
    ? MODEL_PROVIDER_CODEX_RUNTIME_CAPABILITIES[type]
    : undefined;
}
