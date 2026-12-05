import { describe, it, expect } from "vitest";
import { MODEL_PROVIDER_ENV_PLACEHOLDERS } from "@okouai/api-contracts/contracts/model-provider-env-placeholders";
import {
  getFrameworkForType,
  getModelProviderPresentationLabel,
} from "@okouai/api-contracts/contracts/model-providers";
import {
  findMatchingPermissions,
  matchFirewallRequestDecision,
} from "@okouai/connectors/firewall-rule-matcher";
import {
  MODEL_PROVIDER_TYPES,
  getCatalogRunModelRouteAccess,
  getModelProviderEnvBindings,
  getSecretNameForType,
  getSecretsForAuthMethod,
  normalizeRunModelId,
} from "../model-provider-config";
import {
  ANTIGRAVITY_FIREWALL_PLACEHOLDER,
  ANTIGRAVITY_FIREWALL_SECRET,
  MODEL_PROVIDER_FIREWALL_CONFIGS,
  getModelProviderFirewall,
} from "../model-provider-firewalls";
import { getModelProviderCodexCatalogForModel } from "../okou-codex-catalog";

describe("model provider backend configuration", () => {
  it("normalizes provider aliases without accepting unsupported models", () => {
    expect(normalizeRunModelId("anthropic/claude-sonnet-5")).toBe(
      "claude-sonnet-5",
    );
    expect(normalizeRunModelId("anthropic/claude-fable-5.1")).toBe(
      "claude-fable-5-1",
    );
    expect(normalizeRunModelId("anthropic/claude-fable-5")).toBe(
      "claude-fable-5",
    );
    expect(normalizeRunModelId("anthropic/claude-opus-5.5")).toBe(
      "claude-opus-5-5",
    );
    expect(normalizeRunModelId("anthropic/claude-opus-5")).toBe(
      "claude-opus-5",
    );
    expect(normalizeRunModelId("deepseek/deepseek-v4.1-flash")).toBe(
      "deepseek-v4.1-flash",
    );
    expect(normalizeRunModelId("custom/model")).toBe("custom/model");
  });

  it("decides restricted-plan access from the catalog model's policy", () => {
    const freeModel = { builtInOnRestrictedPlans: true };
    const paidModel = { builtInOnRestrictedPlans: false };
    expect(getCatalogRunModelRouteAccess(freeModel, "built-in", true)).toBe(
      "allowed",
    );
    expect(getCatalogRunModelRouteAccess(freeModel, null, true)).toBe(
      "allowed",
    );
    expect(
      getCatalogRunModelRouteAccess(freeModel, "codex-oauth-token", true),
    ).toBe("pro_required");
    expect(getCatalogRunModelRouteAccess(paidModel, "built-in", true)).toBe(
      "pro_required",
    );
    expect(getCatalogRunModelRouteAccess(paidModel, "built-in", false)).toBe(
      "allowed",
    );
    expect(
      getCatalogRunModelRouteAccess(paidModel, "codex-oauth-token", false),
    ).toBe("allowed");
  });

  it.each([
    {
      model: "okou-1.0",
      preset: "@preset/okou-1-0",
      displayName: "Auto",
      sourceModel: "GPT-6 Luna",
      sourceModelId: "openai/gpt-6-luna",
      reasoningEffort: "max",
    },
  ] as const)(
    "projects Codex metadata for Okou $model to its OpenRouter Preset",
    ({
      model,
      preset,
      displayName,
      sourceModel,
      sourceModelId,
      reasoningEffort,
    }) => {
      const catalog = getModelProviderCodexCatalogForModel(model, preset);

      expect(catalog?.models).toHaveLength(1);
      expect(catalog?.models).toStrictEqual([
        expect.objectContaining({
          slug: preset,
          display_name: displayName,
          description: expect.stringContaining(
            `${sourceModel} (${sourceModelId})`,
          ),
          default_reasoning_level: reasoningEffort,
          supported_reasoning_levels: [
            expect.objectContaining({ effort: reasoningEffort }),
          ],
          supports_reasoning_effort_updates: false,
          context_window: 1_050_000,
          max_context_window: 1_050_000,
          effective_context_window_percent: 87,
          input_modalities: ["text", "image"],
          truncation_policy: { mode: "tokens", limit: 10_000 },
          apply_patch_tool_type: "freeform",
          web_search_tool_type: "text_and_image",
          supports_search_tool: true,
          tool_mode: "code_mode_only",
          model_messages: expect.objectContaining({
            instructions_template: expect.stringContaining(
              "You are Codex, an agent based on GPT-6.",
            ),
          }),
        }),
      ]);
    },
  );
});

describe("model selection for Anthropic-native providers", () => {
  it("claude-code-oauth-token maps ANTHROPIC_MODEL via env bindings", () => {
    const envBindings = getModelProviderEnvBindings("claude-code-oauth-token");
    expect(envBindings).toBeDefined();
    expect(envBindings!["CLAUDE_CODE_OAUTH_TOKEN"]).toBe("$secret");
    expect(envBindings!["ANTHROPIC_MODEL"]).toBe("$model");
  });
});

describe("firewall base URL scoped to /v1/messages (#9560)", () => {
  it.each([
    ["claude-code-oauth-token", "https://api.anthropic.com/v1/messages"],
  ] as const)(
    "%s scopes firewall to /v1/messages path prefix",
    (type, expectedBase) => {
      const config = MODEL_PROVIDER_FIREWALL_CONFIGS[type];
      expect(config.apis[0]!.base).toBe(expectedBase);
      for (const api of config.apis) {
        expect(api.base).toMatch(/\/(v1\/messages|chat\/completions)$/);
      }
    },
  );

  it("keeps single-secret firewall base URLs aligned with provider env bindings", () => {
    for (const type of Object.keys(
      MODEL_PROVIDER_FIREWALL_CONFIGS,
    ) as (keyof typeof MODEL_PROVIDER_FIREWALL_CONFIGS)[]) {
      if (type === "antigravity" || getSecretNameForType(type) === undefined) {
        continue;
      }

      const envBindings = getModelProviderEnvBindings(type);
      const actualBase = MODEL_PROVIDER_FIREWALL_CONFIGS[type].apis[0]!.base;
      if (getFrameworkForType(type) === "codex") {
        const providerBase =
          envBindings?.OPENAI_BASE_URL?.replace(/\/+$/, "") ??
          "https://api.openai.com/v1";
        expect(actualBase).toBe(`${providerBase}/responses`);
        continue;
      }

      const expectedBase = "https://api.anthropic.com/v1/messages";
      expect(actualBase).toBe(expectedBase);
    }
  });
});

describe("model provider firewall placeholders", () => {
  it.each([
    [
      "claude-code-oauth-token",
      "CLAUDE_CODE_OAUTH_TOKEN",
      MODEL_PROVIDER_ENV_PLACEHOLDERS.CLAUDE_CODE_OAUTH_TOKEN,
    ],
    [
      "openrouter-codex",
      "OPENROUTER_API_KEY",
      MODEL_PROVIDER_ENV_PLACEHOLDERS.OPENAI_API_KEY,
    ],
  ] as const)(
    "%s uses the canonical placeholder for %s",
    (type, secretName, placeholder) => {
      const config = MODEL_PROVIDER_FIREWALL_CONFIGS[type];
      expect(config.placeholders).toMatchObject({
        [secretName]: placeholder,
      });
    },
  );

  it("keeps single-secret firewall placeholders aligned with provider secret names", () => {
    for (const type of Object.keys(
      MODEL_PROVIDER_FIREWALL_CONFIGS,
    ) as (keyof typeof MODEL_PROVIDER_FIREWALL_CONFIGS)[]) {
      const secretName = getSecretNameForType(type);
      if (type === "antigravity" || secretName === undefined) {
        continue;
      }
      expect(MODEL_PROVIDER_FIREWALL_CONFIGS[type].placeholders).toHaveProperty(
        secretName,
      );
    }
  });
});

describe("codex-oauth-token codex provider", () => {
  it("supports only the auth_json multi-auth shape with CHATGPT_* fields", () => {
    expect(
      getSecretsForAuthMethod("codex-oauth-token", "oauth"),
    ).toBeUndefined();
    const authJsonSecrets = getSecretsForAuthMethod(
      "codex-oauth-token",
      "auth_json",
    )!;
    expect(Object.keys(authJsonSecrets).sort()).toStrictEqual([
      "CHATGPT_ACCESS_TOKEN",
      "CHATGPT_ACCOUNT_ID",
      "CHATGPT_ID_TOKEN",
      "CHATGPT_REFRESH_TOKEN",
      "CODEX_AUTH_JSON",
    ]);
  });

  it("marks refresh and id tokens as serverOnly under auth_json", () => {
    const secrets = getSecretsForAuthMethod("codex-oauth-token", "auth_json")!;
    expect(secrets.CHATGPT_REFRESH_TOKEN!.serverOnly).toBeTruthy();
    expect(secrets.CHATGPT_ID_TOKEN!.serverOnly).toBeTruthy();
    expect(secrets.CHATGPT_ACCESS_TOKEN!.serverOnly).not.toBeTruthy();
    expect(secrets.CHATGPT_ACCOUNT_ID!.serverOnly).not.toBeTruthy();
  });

  it("marks CODEX_AUTH_JSON wire-shape secret as optional and serverOnly", () => {
    const secrets = getSecretsForAuthMethod("codex-oauth-token", "auth_json")!;
    expect(secrets.CODEX_AUTH_JSON!.serverOnly).toBeTruthy();
    expect(secrets.CODEX_AUTH_JSON!.required).toBeFalsy();
  });

  it("envBindings does NOT reference refresh or id tokens", () => {
    const envBindings = getModelProviderEnvBindings("codex-oauth-token")!;
    const values = Object.values(envBindings).join(" ");
    expect(values).not.toContain("CHATGPT_REFRESH_TOKEN");
    expect(values).not.toContain("CHATGPT_ID_TOKEN");
  });

  it("envBindings injects access token, account id, and model", () => {
    const envBindings = getModelProviderEnvBindings("codex-oauth-token")!;
    expect(envBindings.CHATGPT_ACCESS_TOKEN).toBe(
      "$secrets.CHATGPT_ACCESS_TOKEN",
    );
    expect(envBindings.CHATGPT_ACCOUNT_ID).toBe("$secrets.CHATGPT_ACCOUNT_ID");
    expect(envBindings.OPENAI_MODEL).toBe("$model");
  });

  it("firewall includes the ChatGPT backend API and auth denial APIs", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    expect(config.apis).toHaveLength(2);
    expect(config.apis[0]!.base).toBe("https://chatgpt.com/backend-api");
    expect(config.apis[1]!.base).toBe("https://auth.openai.com");
  });

  it("firewall injects Authorization and ChatGPT-Account-ID for the backend API", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    expect(config.apis[0]!.auth.headers).toStrictEqual({
      Authorization: `Bearer \${{ secrets.CHATGPT_ACCESS_TOKEN }}`,
      "ChatGPT-Account-ID": `\${{ secrets.CHATGPT_ACCOUNT_ID }}`,
    });
  });

  it("firewall allows the ChatGPT backend API subtree under GET/POST", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    expect(config.apis[0]!.permissions).toStrictEqual([
      {
        name: "codex:api",
        description:
          "Access the ChatGPT backend API with GET and POST requests.",
        rules: ["GET /{path*}", "POST /{path*}"],
      },
    ]);
  });

  it.each([
    ["GET", "/codex/models"],
    ["GET", "/codex/responses"],
    ["POST", "/codex/responses"],
    ["POST", "/codex/responses/compact"],
    ["GET", "/codex/responses/abc123"],
    ["POST", "/codex/analytics-events/events"],
    ["GET", "/wham/accounts/check"],
    ["GET", "/wham/settings/user"],
    ["GET", "/wham/usage"],
    ["POST", "/wham/rate-limit-reset-credits/consume"],
    ["GET", "/future/backend-route"],
  ] as const)("codex:api permission matches %s %s", (method, path) => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    const fwConfig = { name: config.name, apis: [config.apis[0]!] };
    expect(findMatchingPermissions(method, path, fwConfig)).toStrictEqual([
      "codex:api",
    ]);
  });

  it.each([
    ["DELETE", "/codex/responses/abc123"],
    ["PUT", "/codex/responses/abc123"],
    ["PATCH", "/wham/settings/user"],
  ] as const)(
    "codex:api permission rejects %s %s (method narrowing)",
    (method, path) => {
      const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
      const fwConfig = { name: config.name, apis: [config.apis[0]!] };
      expect(findMatchingPermissions(method, path, fwConfig)).toStrictEqual([]);
    },
  );

  it("authenticates GET and POST throughout the ChatGPT backend API", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    const policies = {
      [config.name]: {
        allow: ["codex:api"],
        deny: [],
        ask: [],
        unknownPolicy: "deny",
      },
    };
    const decide = (method: string, path: string) => {
      return matchFirewallRequestDecision(
        [config],
        method,
        `https://chatgpt.com${path}`,
        policies,
      );
    };

    expect(decide("GET", "/backend-api/wham/accounts/check")).toMatchObject({
      kind: "allow",
      firewallName: config.name,
      permission: "codex:api",
    });
    expect(decide("POST", "/backend-api/wham/accounts/check")).toMatchObject({
      kind: "allow",
      permission: "codex:api",
    });
    expect(decide("GET", "/backend-api/wham/settings/user")).toMatchObject({
      kind: "allow",
      permission: "codex:api",
    });
    expect(decide("DELETE", "/backend-api/wham/accounts/check")).toMatchObject({
      kind: "block",
      reason: "unknown_endpoint",
    });
    expect(
      decide("GET", "/backend-api-other/wham/accounts/check"),
    ).toStrictEqual({
      kind: "no_match",
    });
  });

  it("firewall denies auth.openai.com via unknown endpoint policy", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    expect(config.defaultPolicies).toStrictEqual({
      unknownPolicy: "deny",
    });
    expect(config.apis[1]!.permissions).toStrictEqual([]);
  });

  it.each([
    ["GET", "/"],
    ["POST", "/oauth/token"],
    ["DELETE", "/sessions/abc"],
  ] as const)(
    "auth.openai.com matches no allow permission for %s %s",
    (method, path) => {
      const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
      const fwConfig = { name: config.name, apis: [config.apis[1]!] };
      expect(findMatchingPermissions(method, path, fwConfig)).toStrictEqual([]);
    },
  );

  it("firewall placeholders expose the Codex OAuth fake marker bytes", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    expect(config.placeholders).toStrictEqual({
      CHATGPT_ACCESS_TOKEN:
        MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_ACCESS_TOKEN,
      CHATGPT_ACCOUNT_ID: MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_ACCOUNT_ID,
      CHATGPT_REFRESH_TOKEN:
        MODEL_PROVIDER_ENV_PLACEHOLDERS.CHATGPT_REFRESH_TOKEN,
    });
  });
});

describe("antigravity cloud code firewall", () => {
  const antigravityPolicies = {
    [MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity.name]: {
      allow: ["antigravity:cloud-code", "antigravity:userinfo"],
      deny: [],
      ask: [],
      unknownPolicy: "deny" as const,
    },
  };

  function decideAntigravity(method: string, url: string) {
    return matchFirewallRequestDecision(
      [MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity],
      method,
      url,
      antigravityPolicies,
    );
  }

  it("declares Cloud Code, userinfo, OAuth denial, and AI Code shadow APIs with placeholder auth", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity;
    const expectedAuthHeader = `Bearer \${{ secrets.${ANTIGRAVITY_FIREWALL_SECRET} }}`;

    expect(
      config.apis.map((api) => {
        return api.base;
      }),
    ).toStrictEqual([
      "https://daily-cloudcode-pa.googleapis.com",
      "https://www.googleapis.com/oauth2/v2/userinfo",
      "https://oauth2.googleapis.com/token",
      "https://aicode.googleapis.com",
    ]);
    expect(config.apis[0]!.auth.headers).toStrictEqual({
      Authorization: expectedAuthHeader,
    });
    expect(config.apis[1]!.auth.headers).toStrictEqual({
      Authorization: expectedAuthHeader,
    });
    expect(config.apis[2]!.auth.headers).toStrictEqual({});
    expect(config.apis[2]!.permissions).toStrictEqual([]);
    expect(config.apis[3]!.auth.headers).toStrictEqual({
      Authorization: expectedAuthHeader,
    });
    expect(config.defaultPolicies).toStrictEqual({ unknownPolicy: "deny" });
    expect(config.placeholders).toStrictEqual({
      [ANTIGRAVITY_FIREWALL_SECRET]: ANTIGRAVITY_FIREWALL_PLACEHOLDER,
    });
  });

  it.each([
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAdminControls",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchUserInfo",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:listExperiments",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:writeTrajectoryAcls",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:generateContent",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse",
      "antigravity:cloud-code",
    ],
    [
      "GET",
      "https://www.googleapis.com/oauth2/v2/userinfo",
      "antigravity:userinfo",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha:fetchConfig",
      "antigravity:cloud-code",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha:fetchLicenses",
      "antigravity:cloud-code",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha/remote:listAvailableModels",
      "antigravity:cloud-code",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha/remote:getUserAccountSettings",
      "antigravity:cloud-code",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha/remote:getUserQuotaSummary",
      "antigravity:cloud-code",
    ],
  ] as const)("allows %s %s under %s", (method, url, permission) => {
    expect(decideAntigravity(method, url)).toMatchObject({
      kind: "allow",
      firewallName: MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity.name,
      permission,
    });
  });

  it.each([
    [
      "GET",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:generateContent",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateChat",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:recordClientEvent",
    ],
    ["POST", "https://www.googleapis.com/oauth2/v2/userinfo"],
    ["POST", "https://oauth2.googleapis.com/token"],
    ["POST", "https://aicode.googleapis.com/v1alpha:fetchConfig"],
    ["GET", "https://aicode.googleapis.com/v1alpha:unknown"],
  ] as const)("fails closed with unknown_endpoint for %s %s", (method, url) => {
    expect(decideAntigravity(method, url)).toMatchObject({
      kind: "block",
      firewallName: MODEL_PROVIDER_FIREWALL_CONFIGS.antigravity.name,
      reason: "unknown_endpoint",
    });
  });
});

describe("model provider primary firewall bases", () => {
  it.each([
    ["claude-code-oauth-token", "https://api.anthropic.com/v1/messages"],
    ["codex-oauth-token", "https://chatgpt.com/backend-api"],
    ["openrouter-codex", "https://openrouter.ai/api/v1/responses"],
  ] as const)("%s firewall base URL is %s", (type, expected) => {
    expect(MODEL_PROVIDER_FIREWALL_CONFIGS[type]!.apis[0]!.base).toBe(expected);
  });
});

describe("Auto concrete provider (openrouter-codex)", () => {
  it.each(["openrouter-codex"] as const)(
    "%s maps OPENAI_API_KEY, OPENAI_BASE_URL, OPENAI_MODEL",
    (type) => {
      const envBindings = getModelProviderEnvBindings(type);
      expect(envBindings).toBeDefined();
      expect(envBindings!["OPENAI_API_KEY"]).toBe("$secret");
      expect(envBindings!["OPENAI_BASE_URL"]).toMatch(/^https:\/\//);
      expect(envBindings!["OPENAI_MODEL"]).toBe("$model");
    },
  );

  it.each(["openrouter-codex"] as const)(
    "%s injects Authorization only on exact OpenAI inference paths",
    (type) => {
      const config = MODEL_PROVIDER_FIREWALL_CONFIGS[type];
      const providerBase = getModelProviderEnvBindings(type)?.OPENAI_BASE_URL;
      expect(providerBase).toBeDefined();
      expect(
        config.apis.map((api) => {
          return api.base;
        }),
      ).toStrictEqual([
        `${providerBase}/responses`,
        `${providerBase}/chat/completions`,
      ]);
      for (const api of config.apis) {
        expect(api.auth.headers).toMatchObject({
          Authorization: expect.stringMatching(
            /^Bearer \$\{\{ secrets\.[A-Z_]+ \}\}$/,
          ),
        });
      }
    },
  );
});

describe("built-in provider backend configuration", () => {
  it("exposes built-in without a firewall or direct secret", () => {
    expect(MODEL_PROVIDER_TYPES).toHaveProperty("built-in");
    expect(getFrameworkForType("built-in")).toBe("codex");
    expect(getModelProviderPresentationLabel("built-in")).toBe(
      "Built-in model",
    );
    expect(getSecretNameForType("built-in")).toBeUndefined();
    expect(getModelProviderFirewall("openrouter-codex")).toBeDefined();
    expect(MODEL_PROVIDER_FIREWALL_CONFIGS).not.toHaveProperty("built-in");
  });
});
