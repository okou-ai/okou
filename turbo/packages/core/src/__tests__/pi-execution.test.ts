import { describe, expect, it } from "vitest";
import {
  isPiExecutionRoute,
  piCatalogModel,
  piRouteCatalogIdentities,
} from "../pi-execution";
import { SEEDED_MODEL_CATALOG } from "./seeded-model-catalog";

describe("Auto and personal-subscription Pi execution", () => {
  it("runs Auto through OpenRouter without a model catalog", () => {
    const args = {
      catalogModel: piCatalogModel(null, "okou-1.0"),
      modelProviderType: "built-in",
      runtimeProviderType: "openrouter-codex",
      codexServiceTier: undefined,
    } as const;
    expect(isPiExecutionRoute(args)).toBe(true);
    expect(piRouteCatalogIdentities(args)).toStrictEqual([
      { provider: "openrouter", model: "auto" },
    ]);
  });

  it.each(["gpt-6.1-sol", "gpt-6.1-terra", "gpt-6-luna"])(
    "runs personal Codex subscription %s on the native Codex harness",
    (model) => {
      for (const tier of [undefined, "fast"] as const) {
        const args = {
          catalogModel: piCatalogModel(SEEDED_MODEL_CATALOG, model),
          modelProviderType: "codex-oauth-token",
          runtimeProviderType: "codex-oauth-token",
          codexServiceTier: tier,
        } as const;
        expect(isPiExecutionRoute(args)).toBe(false);
        // The retired Pi Codex route no longer resolves a runtime identity.
        expect(piRouteCatalogIdentities(args)).toStrictEqual([]);
      }
    },
  );

  it("keeps personal Claude subscriptions on the vendor harness", () => {
    expect(
      isPiExecutionRoute({
        catalogModel: piCatalogModel(SEEDED_MODEL_CATALOG, "claude-opus-5-5"),
        modelProviderType: "claude-code-oauth-token",
        runtimeProviderType: "claude-code-oauth-token",
        codexServiceTier: undefined,
      }),
    ).toBe(false);
  });

  it("does not carry fast on the fixed Auto route", () => {
    expect(
      isPiExecutionRoute({
        catalogModel: piCatalogModel(null, "okou-1.0"),
        modelProviderType: "built-in",
        runtimeProviderType: "openrouter-codex",
        codexServiceTier: "fast",
      }),
    ).toBe(false);
  });

  it("refuses a mismatched concrete provider and unknown models", () => {
    expect(
      isPiExecutionRoute({
        catalogModel: piCatalogModel(null, "okou-1.0"),
        modelProviderType: "built-in",
        runtimeProviderType: "codex-oauth-token",
        codexServiceTier: undefined,
      }),
    ).toBe(false);
    expect(piCatalogModel(null, "unknown")).toBeNull();
  });
});
