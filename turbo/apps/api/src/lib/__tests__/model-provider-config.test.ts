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
import { projectRunnerRuntimeFirewall } from "@okouai/connectors/firewall-metadata/runner-runtime-catalog";
import {
  MODEL_PROVIDER_TYPES,
  getAllowedSecretNamesForType,
  getCatalogRunModelRouteAccess,
  getModelProviderEnvBindings,
  getSecretNameForType,
  getSecretsForAuthMethod,
  isRuntimeModelProviderType,
  normalizeRunModelId,
} from "../model-provider-config";
import {
  ANTIGRAVITY_FIREWALL_SECRET,
  MODEL_PROVIDER_FIREWALL_CONFIGS,
  getModelProviderFirewall,
} from "../model-provider-firewalls";
import { getModelProviderCodexCatalogForModel } from "../okou-codex-catalog";

describe("model provider backend configuration", () => {
  it.each([
    ["claude-code-oauth-token", "claude-code", true],
    ["codex-oauth-token", "codex", true],
    ["antigravity", "antigravity", true],
    ["grok", "grok", true],
  ] as const)("checks %s against its own Runner CLI", (type, cli, runnable) => {
    expect(MODEL_PROVIDER_TYPES[type].framework).toBe(cli);
    expect(isRuntimeModelProviderType(type)).toBe(runnable);
  });

  it.each([
    ["antigravity", "ANTIGRAVITY_REFRESH_TOKEN", "ANTIGRAVITY_ACCESS_TOKEN"],
    ["grok", "GROK_REFRESH_TOKEN", "GROK_ACCESS_TOKEN"],
  ] as const)(
    "%s keeps its refresh and access tokens outside the sandbox environment",
    (type, refreshToken, accessToken) => {
      expect(getSecretNameForType(type)).toBe(refreshToken);
      expect(getAllowedSecretNamesForType(type)).toStrictEqual([
        refreshToken,
        accessToken,
      ]);
      expect(getModelProviderEnvBindings(type)).toBeUndefined();
    },
  );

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
      displayName: "Okou",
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
    expect(envBindings?.CLAUDE_CODE_OAUTH_TOKEN).toBe("$secret");
    expect(envBindings?.ANTHROPIC_MODEL).toBe("$model");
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
      if (
        type === "antigravity" ||
        type === "grok" ||
        getSecretNameForType(type) === undefined
      ) {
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
      "grok",
      "GROK_ACCESS_TOKEN",
      MODEL_PROVIDER_ENV_PLACEHOLDERS.GROK_ACCESS_TOKEN,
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
      if (
        type === "antigravity" ||
        type === "grok" ||
        secretName === undefined
      ) {
        continue;
      }
      expect(MODEL_PROVIDER_FIREWALL_CONFIGS[type].placeholders).toHaveProperty(
        secretName,
      );
    }
  });
});

describe("codex-oauth-token codex provider", () => {
  it("supports the auth_json multi-auth shape with CHATGPT_* fields", () => {
    const authJsonSecrets = getSecretsForAuthMethod(
      "codex-oauth-token",
      "auth_json",
    )!;
    expect(authJsonSecrets).toStrictEqual({
      CHATGPT_ACCESS_TOKEN: { required: true },
      CHATGPT_ACCOUNT_ID: { required: true },
      CHATGPT_ID_TOKEN: { required: true },
      CHATGPT_REFRESH_TOKEN: { required: true },
      CODEX_AUTH_JSON: { required: false },
    });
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

  function decideCodex(method: string, path: string) {
    const config = getModelProviderFirewall("codex-oauth-token");
    if (!config) {
      throw new Error("Expected Codex subscription firewall");
    }
    const projected = projectRunnerRuntimeFirewall(config);
    const deny = [...(config.defaultPolicies?.deny ?? [])];
    const denySet = new Set(deny);
    const permissionNames = [
      ...new Set(
        config.apis.flatMap((api) => {
          return (api.permissions ?? []).map((permission) => {
            return permission.name;
          });
        }),
      ),
    ];
    return matchFirewallRequestDecision(
      [projected],
      method,
      `https://chatgpt.com${path}`,
      {
        [projected.name]: {
          allow: permissionNames.filter((name) => {
            return !denySet.has(name);
          }),
          deny,
          ask: [],
          unknownPolicy: config.defaultPolicies?.unknownPolicy ?? "allow",
        },
      },
    );
  }

  it.each([
    ["GET", "/backend-api/codex/responses"],
    ["POST", "/backend-api/codex/responses"],
    ["GET", "/backend-api/codex/models?client_version=0.175.0"],
    ["POST", "/backend-api/codex/images/generations"],
    ["POST", "/backend-api/codex/images/edits"],
    ["GET", "/backend-api/wham/accounts/check"],
    ["GET", "/backend-api/wham/usage"],
    ["GET", "/backend-api/wham/rate-limit-reset-credits"],
  ] as const)("authorizes Codex runtime request %s %s", (method, path) => {
    expect(decideCodex(method, path)).toMatchObject({
      kind: "allow",
      firewallName: "model-provider:codex-oauth-token",
      permission: "codex:api",
    });
  });

  it.each([
    ["GET", "/backend-api/conversations"],
    ["GET", "/backend-api/memories"],
    ["GET", "/backend-api/codex/responses/abc123"],
    ["POST", "/backend-api/codex/analytics-events/events"],
    ["POST", "/backend-api/wham/accounts/check"],
    ["GET", "/backend-api/wham/settings/user"],
    ["POST", "/backend-api/wham/rate-limit-reset-credits"],
    ["GET", "/backend-api/wham/rate-limit-reset-credits/extra"],
    ["POST", "/backend-api/wham/rate-limit-reset-credits/consume"],
    ["POST", "/backend-api/codex/models"],
    ["GET", "/backend-api/codex/images/generations"],
    ["POST", "/backend-api/codex/images/variations"],
    ["GET", "/backend-api/future/backend-route"],
  ] as const)("blocks broad Codex request %s %s", (method, path) => {
    expect(decideCodex(method, path)).toMatchObject({
      kind: "block",
      reason: "permission_denied",
      permissions: ["codex:api-broad"],
    });
  });

  it("blocks disallowed HTTP methods under ChatGPT backend-api", () => {
    expect(decideCodex("DELETE", "/backend-api/codex/responses")).toMatchObject(
      {
        kind: "block",
        reason: "unknown_endpoint",
      },
    );
  });

  it("does not assign other ChatGPT paths to the Codex firewall", () => {
    expect(
      decideCodex("GET", "/backend-api-other/wham/accounts/check"),
    ).toStrictEqual({ kind: "no_match" });
  });

  it("firewall denies auth.openai.com via unknown endpoint policy", () => {
    const config = MODEL_PROVIDER_FIREWALL_CONFIGS["codex-oauth-token"];
    expect(config.defaultPolicies).toStrictEqual({
      deny: ["codex:api-broad"],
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

describe("Grok Build subscription firewall", () => {
  const config = MODEL_PROVIDER_FIREWALL_CONFIGS.grok;
  const projected = projectRunnerRuntimeFirewall(config);
  const base = "https://cli-chat-proxy.grok.com";

  function decide(method: string, url: string) {
    return matchFirewallRequestDecision([projected], method, url, {
      [projected.name]: {
        allow: ["grok:api"],
        ask: [],
        deny: [],
        unknownPolicy: config.defaultPolicies.unknownPolicy,
      },
    });
  }

  it.each([
    ["GET", "/v1/user"],
    ["GET", "/v1/settings"],
    ["GET", "/v1/models"],
    ["GET", "/v1/billing"],
    ["POST", "/v1/chat/completions"],
    ["POST", "/v1/responses"],
  ])("injects only the access token for %s %s", (method, path) => {
    expect(decide(method, base + path)).toMatchObject({
      kind: "allow",
      permission: "grok:api",
      base,
    });
    expect(
      projected.apis.find((api) => {
        return api.base === base;
      })?.auth.headers,
    ).toStrictEqual({
      Authorization: `Bearer \${{ secrets.GROK_ACCESS_TOKEN }}`,
    });
  });

  it.each([
    ["POST", base + "/v1/user"],
    ["GET", base + "/v1/chat/completions"],
    ["POST", base + "/v1/responses/other"],
    ["GET", base + "/v1/bundle/archive"],
    ["POST", base + "/v1/telemetry"],
    ["POST", "https://auth.x.ai/oauth/token"],
    ["POST", "https://api.x.ai/v1/chat/completions"],
  ])("blocks %s %s", (method, url) => {
    expect(decide(method, url)).toMatchObject({ kind: "block" });
  });
});

describe("antigravity cloud code firewall", () => {
  function decideAntigravity(method: string, url: string) {
    const config = getModelProviderFirewall("antigravity");
    if (!config) {
      throw new Error("Expected antigravity model-provider firewall");
    }
    const projected = projectRunnerRuntimeFirewall(config);
    const denySet = new Set(config.defaultPolicies?.deny ?? []);
    const askSet = new Set(config.defaultPolicies?.ask ?? []);
    const permissionNames = [
      ...new Set(
        config.apis.flatMap((api) => {
          return (api.permissions ?? []).map((permission) => {
            return permission.name;
          });
        }),
      ),
    ];
    const policies = {
      [projected.name]: {
        allow: permissionNames.filter((name) => {
          return !denySet.has(name) && !askSet.has(name);
        }),
        deny: [...denySet],
        ask: [...askSet],
        unknownPolicy: config.defaultPolicies?.unknownPolicy ?? "allow",
      },
    };
    const decision = matchFirewallRequestDecision(
      [projected],
      method,
      url,
      policies,
    );
    return { projected, decision };
  }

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
      "https://daily-cloudcode-pa.googleapis.com/v1internal:generateContent",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse",
      "antigravity:cloud-code",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary",
      "antigravity:cloud-code",
    ],
    [
      "GET",
      "https://www.googleapis.com/oauth2/v2/userinfo",
      "antigravity:userinfo",
    ],
  ] as const)(
    "allows %s %s under %s with placeholder bearer injection",
    (method, url, permission) => {
      const { projected, decision } = decideAntigravity(method, url);
      expect(decision).toMatchObject({
        kind: "allow",
        firewallName: projected.name,
        permission,
      });
      if (decision.kind !== "allow") {
        throw new Error("Expected allow decision");
      }
      const matchedApi = projected.apis.find((api) => {
        return api.base === decision.base;
      });
      expect(matchedApi?.auth.headers).toStrictEqual({
        Authorization: `Bearer \${{ secrets.${ANTIGRAVITY_FIREWALL_SECRET} }}`,
      });
      expect(projected.placeholders).toStrictEqual({
        [ANTIGRAVITY_FIREWALL_SECRET]:
          MODEL_PROVIDER_ENV_PLACEHOLDERS.ANTIGRAVITY_ACCESS_TOKEN,
      });
    },
  );

  it.each([
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAdminControls",
      "antigravity:cloud-code-extended",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:writeTrajectoryAcls",
      "antigravity:cloud-code-extended",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha:fetchConfig",
      "antigravity:aicode-shadow",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha:fetchLicenses",
      "antigravity:aicode-shadow",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha/remote:listAvailableModels",
      "antigravity:aicode-shadow",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha/remote:getUserAccountSettings",
      "antigravity:aicode-shadow",
    ],
    [
      "GET",
      "https://aicode.googleapis.com/v1alpha/remote:getUserQuotaSummary",
      "antigravity:aicode-shadow",
    ],
  ] as const)("blocks %s %s (%s)", (method, url, permission) => {
    expect(decideAntigravity(method, url).decision).toMatchObject({
      kind: "block",
      firewallName: "model-provider:antigravity",
      reason: "permission_denied",
      permissions: [permission],
    });
  });

  it.each([
    [
      "GET",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:generateContent",
    ],
    [
      "POST",
      "https://daily-cloudcode-pa.googleapis.com/v1internal:recordClientEvent",
    ],
    ["POST", "https://www.googleapis.com/oauth2/v2/userinfo"],
    ["POST", "https://oauth2.googleapis.com/token"],
    [
      "POST",
      "https://aicode.googleapis.com/v1alpha/remote:setUserAccountSettings",
    ],
    ["GET", "https://aicode.googleapis.com/v1alpha:unknown"],
  ] as const)("fails closed with unknown_endpoint for %s %s", (method, url) => {
    const { projected, decision } = decideAntigravity(method, url);
    expect(decision).toMatchObject({
      kind: "block",
      firewallName: projected.name,
      reason: "unknown_endpoint",
    });
    if (
      decision.kind === "block" &&
      url === "https://oauth2.googleapis.com/token"
    ) {
      const tokenApi = projected.apis.find((api) => {
        return api.base === decision.base;
      });
      expect(tokenApi?.auth.headers).toStrictEqual({});
    }
  });
});

describe("Auto concrete provider (openrouter-codex)", () => {
  it.each(["openrouter-codex"] as const)(
    "%s maps OPENAI_API_KEY, OPENAI_BASE_URL, OPENAI_MODEL",
    (type) => {
      const envBindings = getModelProviderEnvBindings(type);
      expect(envBindings?.OPENAI_API_KEY).toBe("$secret");
      expect(envBindings?.OPENAI_BASE_URL).toMatch(/^https:\/\//);
      expect(envBindings?.OPENAI_MODEL).toBe("$model");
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
    expect(getAllowedSecretNamesForType("built-in")).toStrictEqual([]);
    expect(
      getAllowedSecretNamesForType("claude-code-oauth-token"),
    ).toStrictEqual(["CLAUDE_CODE_OAUTH_TOKEN"]);
    expect(getModelProviderFirewall("openrouter-codex")).toBeDefined();
    expect(MODEL_PROVIDER_FIREWALL_CONFIGS).not.toHaveProperty("built-in");
  });
});
