import { describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import { iosResponseTransforms } from "../ios";
import { selectClientResponseTransforms } from "../select";
import production from "./fixtures/image-preferences-production.json";

// Exact 200 schemas from the runtime-api-compat-report current.json artifact
// of run 48519682931 (2026-12-10).
const previousPreferenceSchema = fromJSONSchema(
  production.preference as core.JSONSchema.JSONSchema,
);
const previousModelsSchema = fromJSONSchema(
  production.models as core.JSONSchema.JSONSchema,
);

const preference = {
  selectedModel: null,
  serviceTier: null,
  modelSettings: {},
  selectedImageModel: null,
  selectedExpandedImageModel: "google/gemini-nano-banana-3",
  updatedAt: null,
};

describe("image preference compatibility for iOS", () => {
  it.each(["GET", "PUT", "PATCH"])(
    "keeps %s preferences readable by the production contract",
    (method) => {
      const selected = selectClientResponseTransforms({
        transforms: iosResponseTransforms,
        client: "iOS",
        version: "0.122.1",
        method,
        path: "/api/user-model-preference",
        status: 200,
      });
      expect(selected).toHaveLength(1);
      expect(previousPreferenceSchema.safeParse(preference).success).toBe(
        false,
      );
      const compatible = selected.reduce<unknown>((body, entry) => {
        return entry.transform(body);
      }, preference);
      expect(previousPreferenceSchema.parse(compatible)).toStrictEqual({
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        selectedImageModel: null,
        updatedAt: null,
      });
    },
  );

  it("keeps image preferences compatible on both sides of the iOS Grok release", () => {
    const existing = [
      { id: "auto", name: "Okou", shortName: "Okou", provider: "built-in" },
      {
        id: "gpt-5",
        name: "GPT-5",
        shortName: "5",
        provider: "codex",
        tiers: ["priority"],
      },
    ];
    const models = [
      ...existing,
      {
        id: "grok-4.7",
        name: "Grok 4.7",
        shortName: "4.7",
        provider: "grok",
        efforts: ["low", "medium", "high", "xhigh"],
        defaultEffort: "high",
        tiers: ["priority"],
      },
      { id: "grok-4.6", name: "Grok 4.6", shortName: "4.6", provider: "grok" },
      { id: "grok-4.5", name: "Grok 4.5", shortName: "4.5", provider: "grok" },
    ];
    const saved = {
      ...preference,
      selectedModel: "grok-4.7",
      serviceTier: "priority",
      modelSettings: { "grok-4.7": { effort: "xhigh" } },
    };
    const body = { preference: saved, models };
    const read = (version: string) => {
      return selectClientResponseTransforms({
        transforms: iosResponseTransforms,
        client: "iOS",
        version,
        method: "GET",
        path: "/api/v2/models",
        status: 200,
      }).reduce<unknown>((current, entry) => {
        return entry.transform(current);
      }, body);
    };
    const { selectedExpandedImageModel, ...compatible } = saved;
    expect(previousModelsSchema.safeParse(body).success).toBe(false);
    expect(previousModelsSchema.parse(read("0.158.1"))).toStrictEqual({
      preference: compatible,
      models: existing,
    });
    expect(read("0.159.0")).toStrictEqual({ preference: compatible, models });
    expect(body.preference.selectedExpandedImageModel).toBe(
      selectedExpandedImageModel,
    );
  });

  it("preserves a previously supported expanded model", () => {
    const body = {
      ...preference,
      selectedExpandedImageModel: "google/gemini-nano-banana-2.1",
    };
    const selected = selectClientResponseTransforms({
      transforms: iosResponseTransforms,
      client: "iOS",
      version: "0.122.1",
      method: "GET",
      path: "/api/user-model-preference",
      status: 200,
    });
    const compatible = selected.reduce<unknown>((current, entry) => {
      return entry.transform(current);
    }, body);
    expect(previousPreferenceSchema.parse(compatible)).toStrictEqual(body);
  });
});
