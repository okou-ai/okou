import { describe, it, expect } from "vitest";
import { MODEL_PROVIDER_ENV_PLACEHOLDERS } from "../model-provider-env-placeholders";
import { modelsV2Contract, v2ModelsResponseSchema } from "../models";
import { modelControlsContract } from "../model-controls";
import { runModelsMainContract } from "../run-models";
import {
  MODEL_PROVIDER_LABELS,
  availableRunModelSchema,
  getFrameworkForType,
  getModelProviderPresentationLabel,
  isBuiltInModelProviderType,
  isPersonalSubscriptionProviderType,
  modelProviderCredentialScopeSchema,
  modelProviderResponseSchema,
  modelProviderSubscriptionUsageSchema,
  modelProviderTypeSchema,
  publishedModelProviderResponseSchema,
  upsertModelProviderRequestSchema,
} from "../model-providers";
import {
  subscriptionTypeToV2ModelProvider,
  v2ModelProviderToSubscriptionType,
} from "../v2-model-helpers";

describe("model-provider contracts", () => {
  it("exposes unique namespaced placeholders with CLI-compatible shapes", () => {
    expect(Object.keys(MODEL_PROVIDER_ENV_PLACEHOLDERS).sort()).toEqual([
      "ANTIGRAVITY_ACCESS_TOKEN",
      "CHATGPT_ACCESS_TOKEN",
      "CHATGPT_ACCOUNT_ID",
      "CHATGPT_REFRESH_TOKEN",
      "CLAUDE_CODE_OAUTH_TOKEN",
      "GROK_ACCESS_TOKEN",
      "OPENAI_API_KEY",
    ]);
    const values = MODEL_PROVIDER_ENV_PLACEHOLDERS;
    const allValues = Object.values(values);
    expect(new Set(allValues).size).toBe(allValues.length);
    const { ANTIGRAVITY_ACCESS_TOKEN, ...otherProviders } = values;
    expect(ANTIGRAVITY_ACCESS_TOKEN).toBe(
      "okou-antigravity-local-access-placeholder",
    );
    for (const value of Object.values(otherProviders)) {
      expect(value).toContain("OkouModelProvider");
    }
    expect(values.CLAUDE_CODE_OAUTH_TOKEN).toMatch(
      /^sk-ant-oat01-[\w-]{93}AA$/u,
    );
    expect(values.OPENAI_API_KEY).toMatch(
      /^OkouModelProviderOpenRouter[A-Za-z0-9]+$/u,
    );
    expect(values.CHATGPT_ACCESS_TOKEN).toMatch(
      /^chatgpt-token-[A-Za-z0-9]+$/u,
    );
    expect(values.CHATGPT_ACCOUNT_ID).toMatch(/^ws_[A-Za-z0-9]+$/u);
    expect(values.CHATGPT_REFRESH_TOKEN).toMatch(/^rt_[A-Za-z0-9]+$/u);
  });

  it("validates credential scopes", () => {
    expect(modelProviderCredentialScopeSchema.safeParse("org").success).toBe(
      true,
    );
    expect(modelProviderCredentialScopeSchema.safeParse("member").success).toBe(
      true,
    );
    expect(
      modelProviderCredentialScopeSchema.safeParse("personal").success,
    ).toBe(false);
  });

  it("resolves frameworks and labels for every provider type", () => {
    expect(getFrameworkForType("claude-code-oauth-token")).toBe("claude-code");
    expect(getFrameworkForType("codex-oauth-token")).toBe("codex");
    expect(getFrameworkForType("openrouter-codex")).toBe("codex");
    expect(getFrameworkForType("built-in")).toBe("codex");
    expect(getFrameworkForType("antigravity")).toBe("claude-code");
    expect(getFrameworkForType("grok")).toBe("grok");
    expect(getModelProviderPresentationLabel("built-in")).toBe(
      "Built-in model",
    );
    expect(MODEL_PROVIDER_LABELS["codex-oauth-token"]).toBe("ChatGPT (Codex)");
  });

  it("round-trips personal Grok routes without admitting generic credentials", () => {
    expect(modelProviderTypeSchema.parse("grok")).toBe("grok");
    expect(isPersonalSubscriptionProviderType("grok")).toBe(true);
    expect(isBuiltInModelProviderType("grok")).toBe(false);
    expect(subscriptionTypeToV2ModelProvider("grok")).toBe("grok");
    expect(v2ModelProviderToSubscriptionType("grok")).toBe("grok");
    expect(
      modelProviderResponseSchema.shape.type.safeParse("grok").success,
    ).toBe(true);
    expect(
      publishedModelProviderResponseSchema.shape.type.safeParse("grok").success,
    ).toBe(false);
    expect(
      upsertModelProviderRequestSchema.safeParse({
        type: "grok",
        secret: "generic-key",
      }).success,
    ).toBe(false);
  });

  it("accepts enabled Grok models for CLI and MCP while preserving installed model lists", () => {
    const model = "grok-4.7";
    const response = {
      preference: {
        selectedModel: model,
        serviceTier: null,
        selectedImageModel: null,
      },
      models: [
        { id: model, name: "Grok 4.7", shortName: "4.7", provider: "grok" },
      ],
    };
    expect(v2ModelsResponseSchema.parse(response).models).toEqual(
      response.models,
    );
    expect(
      modelControlsContract.models.responses[200].parse(response).models,
    ).toEqual(response.models);
    expect(
      modelsV2Contract.list.responses[200].safeParse(response).success,
    ).toBe(false);
    const candidate = availableRunModelSchema.parse({
      model,
      modelLabel: "Grok 4.7",
      modelProviderId: "11111111-1111-4111-8111-111111111111",
      subscriptionOptions: { efforts: ["low", "high"], serviceTier: null },
      memberEffective: {
        providerType: "grok",
        runtimeProviderType: "grok",
        credentialScope: "member",
        availability: "available",
        accountSelection: "capture_required",
      },
    });
    expect(
      modelControlsContract.runModels.responses[200].parse({
        models: [candidate],
      }).models,
    ).toStrictEqual([candidate]);
    expect(
      runModelsMainContract.list.responses[200].safeParse({
        models: [candidate],
      }).success,
    ).toBe(false);
  });

  it("accepts codex-oauth-token in modelProviderTypeSchema", () => {
    expect(modelProviderTypeSchema.safeParse("codex-oauth-token").success).toBe(
      true,
    );
  });

  it("parses optional modelWindows on subscriptionUsage while keeping omission valid", () => {
    const window = {
      usedPercent: 35,
      remainingPercent: 65,
      resetAt: "2030-01-08T00:00:00.000Z",
      windowSeconds: 604_800,
    };
    const withoutModels = modelProviderSubscriptionUsageSchema.parse({
      fiveHour: null,
      weekly: window,
    });
    expect(withoutModels).toStrictEqual({ fiveHour: null, weekly: window });

    const withModels = modelProviderSubscriptionUsageSchema.parse({
      fiveHour: null,
      weekly: window,
      modelWindows: [{ key: "fable", label: "Fable", ...window }],
    });
    expect(withModels.modelWindows).toStrictEqual([
      { key: "fable", label: "Fable", ...window },
    ]);
  });
});

describe("built-in provider discriminator contract", () => {
  const providerResponse = {
    id: "11111111-1111-4111-8111-111111111111",
    type: "built-in",
    framework: "claude-code",
    createdAt: "2026-08-26T00:00:00.000Z",
    updatedAt: "2026-08-26T00:00:00.000Z",
    needsReconnect: false,
    lastRefreshErrorCode: null,
  } as const;
  const availableModelResponse = {
    id: "22222222-2222-4222-8222-222222222222",
    model: "okou-1.0",
    modelLabel: "Okou",
    modelProviderId: null,
    memberEffective: {
      providerType: "built-in",
      runtimeProviderType: "openrouter-codex",
      credentialScope: "org",
      availability: "available",
      accountSelection: "not_applicable",
    },
    createdAt: "2026-08-26T00:00:00.000Z",
    updatedAt: "2026-08-26T00:00:00.000Z",
  } as const;

  it("recognizes the canonical built-in discriminator", () => {
    expect(isBuiltInModelProviderType("built-in")).toBe(true);
  });

  it("accepts built-in in read contracts", () => {
    expect(modelProviderTypeSchema.parse("built-in")).toBe("built-in");
    expect(modelProviderResponseSchema.parse(providerResponse).type).toBe(
      "built-in",
    );
    expect(
      availableRunModelSchema.parse(availableModelResponse).memberEffective
        .providerType,
    ).toBe("built-in");
  });
});
