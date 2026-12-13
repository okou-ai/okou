import { describe, expect, it } from "vitest";
import { fromJSONSchema, type core } from "zod";

import { androidResponseTransforms } from "../android";
import { iosResponseTransforms } from "../ios";
import { selectClientResponseTransforms } from "../select";
import production from "./fixtures/image-preferences-production.json";

// Exact 200 schemas from the runtime-api-compat-report current.json artifact
// of run 48519682931 (2026-12-10). Both native owners share these shapes.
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

describe.each([
  { client: "iOS", registry: iosResponseTransforms },
  { client: "Android", registry: androidResponseTransforms },
])("image preference compatibility for $client", ({ client, registry }) => {
  it.each(["GET", "PUT", "PATCH"])(
    "keeps %s preferences readable by the production contract",
    (method) => {
      const selected = selectClientResponseTransforms({
        transforms: registry,
        client,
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
      transforms: registry,
      client,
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

  it("preserves a previously supported expanded model", () => {
    const body = {
      ...preference,
      selectedExpandedImageModel: "google/gemini-nano-banana-2.1",
    };
    const selected = selectClientResponseTransforms({
      transforms: registry,
      client,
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

describe("expanded image preferences on Android builds with the tolerant reader", () => {
  it.each([
    { method: "GET", path: "/api/v2/models" },
    { method: "PATCH", path: "/api/user-model-preference" },
  ])("preserves Nano Banana 3 in $method $path", ({ method, path }) => {
    const transforms = (version: string) => {
      return selectClientResponseTransforms({
        transforms: androidResponseTransforms,
        client: "Android",
        version,
        method,
        path,
        status: 200,
      });
    };
    expect(transforms("0.133.6")).toHaveLength(1);
    expect(transforms("0.133.7")).toEqual([]);
  });
});
