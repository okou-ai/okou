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

  it("keeps the model list readable without altering the stored choice", () => {
    const body = { preference, models: [] };
    const selected = selectClientResponseTransforms({
      transforms: iosResponseTransforms,
      client: "iOS",
      version: "0.122.1",
      method: "GET",
      path: "/api/v2/models",
      status: 200,
    });
    expect(selected).toHaveLength(1);
    expect(previousModelsSchema.safeParse(body).success).toBe(false);
    const compatible = selected.reduce<unknown>((current, entry) => {
      return entry.transform(current);
    }, body);
    expect(previousModelsSchema.parse(compatible)).toStrictEqual({
      preference: {
        selectedModel: null,
        serviceTier: null,
        modelSettings: {},
        selectedImageModel: null,
        updatedAt: null,
      },
      models: [],
    });
    expect(body.preference.selectedExpandedImageModel).toBe(
      "google/gemini-nano-banana-3",
    );
  });

  it("keeps the Qwen selection readable by installed iOS clients", () => {
    const body = {
      preference: {
        ...preference,
        selectedExpandedImageModel: "alibaba/qwen-image-3.5",
      },
      models: [],
    };
    const transforms = selectClientResponseTransforms({
      transforms: iosResponseTransforms,
      client: "iOS",
      version: "0.122.1",
      method: "GET",
      path: "/api/v2/models",
      status: 200,
    });
    const compatible = transforms.reduce<unknown>((current, entry) => {
      return entry.transform(current);
    }, body);
    expect(previousModelsSchema.parse(compatible)).toMatchObject({
      preference: { selectedImageModel: "alibaba/qwen-image-3/text-to-image" },
    });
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
