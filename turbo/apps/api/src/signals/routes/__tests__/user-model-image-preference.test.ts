import { randomUUID } from "node:crypto";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { modelsV2Routes } from "../models";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const preferences = setupApp({ context, routes: userModelPreferenceRoutes })(
  userModelPreferenceContract,
);

function signIn() {
  createRouteMocks(context).clerk.session(
    `user_${randomUUID()}`,
    `org_${randomUUID()}`,
    "org:member",
  );
}

describe("member image preference", () => {
  it("round-trips one Qwen preference across model versions and clients", async () => {
    signIn();
    const saved = await accept(
      preferences.updateImageModel({
        headers,
        body: { selectedImageModel: "alibaba/qwen-image-3.5" },
      }),
      [200],
    );
    const updated = await accept(
      preferences.update({
        headers,
        body: { selectedModel: null, serviceTier: null },
      }),
      [200],
    );
    const nativeHeaders = {
      ...headers,
      "X-Client-Type": "iOS",
      "X-Client-Version": "0.122.1",
    };
    const models = await accept(
      setupApp({ context, routes: modelsV2Routes })(modelsV2Contract).list({
        headers: nativeHeaders,
      }),
      [200],
    );
    for (const preference of [
      saved.body,
      updated.body,
      models.body.preference,
    ]) {
      expect(preference.selectedImageModel).toBe(
        "alibaba/qwen-image-3/text-to-image",
      );
      expect(preference.selectedExpandedImageModel).toBeUndefined();
    }
  });

  it("keeps Nano Banana 3 preferences readable by installed iOS clients", async () => {
    signIn();
    await accept(
      preferences.updateImageModel({
        headers,
        body: { selectedImageModel: "google/gemini-nano-banana-3" },
      }),
      [200],
    );
    const nativeHeaders = {
      ...headers,
      "X-Client-Type": "iOS",
      "X-Client-Version": "0.122.1",
    };
    const read = await accept(
      preferences.get({ headers: nativeHeaders }),
      [200],
    );
    const updated = await accept(
      preferences.update({
        headers: nativeHeaders,
        body: { selectedModel: null, serviceTier: null },
      }),
      [200],
    );
    const saved = await accept(
      preferences.updateImageModel({
        headers: nativeHeaders,
        body: { selectedImageModel: "google/gemini-nano-banana-3" },
      }),
      [200],
    );
    const models = await accept(
      setupApp({ context, routes: modelsV2Routes })(modelsV2Contract).list({
        headers: nativeHeaders,
      }),
      [200],
    );
    for (const preference of [
      read.body,
      updated.body,
      saved.body,
      models.body.preference,
    ]) {
      expect(preference.selectedImageModel).toBeNull();
      expect(preference).not.toHaveProperty("selectedExpandedImageModel");
    }
    const web = await accept(preferences.get({ headers }), [200]);
    expect(web.body.selectedExpandedImageModel).toBe(
      "google/gemini-nano-banana-3",
    );
  });

  it.each([
    "recraft/recraft-v4.1-vector",
    "google/gemini-nano-banana-3",
  ] as const)(
    "returns %s in the optional preference field",
    async (selectedExpandedImageModel) => {
      signIn();
      const saved = await accept(
        preferences.updateImageModel({
          headers,
          body: { selectedImageModel: selectedExpandedImageModel },
        }),
        [200],
      );
      const models = await accept(
        setupApp({ context, routes: modelsV2Routes })(modelsV2Contract).list({
          headers,
        }),
        [200],
      );
      const imagePreference = {
        selectedImageModel: null,
        selectedExpandedImageModel,
      };
      expect(saved.body).toMatchObject(imagePreference);
      expect(models.body.preference).toMatchObject(imagePreference);
    },
  );

  it.each([
    ["gpt-image-2", "openai/gpt-image-2.6-sunburst"],
    ["gpt-image-2.5-flare", "openai/gpt-image-2.6-sunburst"],
    ["gpt-image-2.5-sunburst", "openai/gpt-image-2.6-sunburst"],
    ["fal-ai/nano-banana-2", "google/gemini-nano-banana-3"],
    ["google/nano-banana-2-lite", "google/gemini-nano-banana-3"],
    ["google/gemini-nano-banana-2.1", "google/gemini-nano-banana-3"],
  ] as const)(
    "upgrades %s sent by installed clients to %s",
    async (previous, current) => {
      signIn();
      const saved = await accept(
        preferences.updateImageModel({
          headers,
          body: { selectedImageModel: previous },
        }),
        [200],
      );
      const read = await accept(preferences.get({ headers }), [200]);
      for (const response of [saved, read]) {
        expect(response.body).toMatchObject({
          selectedImageModel: null,
          selectedExpandedImageModel: current,
        });
      }
    },
  );

  it("user-model-image-preference-001 stores canonical Auto for a null model selection", async () => {
    signIn();

    const updated = await accept(
      preferences.update({
        headers,
        body: { selectedModel: null, serviceTier: null },
      }),
      [200],
    );
    const read = await accept(preferences.get({ headers }), [200]);
    const effort = await preferences.update({
      headers,
      body: {
        selectedModel: null,
        serviceTier: null,
        modelSettingsPatch: { model: "auto", effort: "high" },
      },
    });

    expect(updated.body).toMatchObject({
      selectedModel: "auto",
      serviceTier: null,
      modelSettings: {},
    });
    expect(read.body).toMatchObject({
      selectedModel: "auto",
      serviceTier: null,
    });
    expect(effort.status).toBe(400);
  });

  it("user-model-image-preference-003 stores, preserves and clears the member image default", async () => {
    signIn();

    const saved = await accept(
      preferences.update({
        headers,
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: "fal-ai/flux-pro/v1.1",
        },
      }),
      [200],
    );
    const preserved = await accept(
      preferences.update({
        headers,
        body: { selectedModel: null, serviceTier: null },
      }),
      [200],
    );
    const cleared = await accept(
      preferences.update({
        headers,
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: null,
        },
      }),
      [200],
    );

    expect(saved.body).toMatchObject({
      selectedModel: "auto",
      selectedImageModel: "fal-ai/flux-pro/v1.1",
      updatedAt: expect.any(String),
    });
    expect(preserved.body.selectedImageModel).toBe("fal-ai/flux-pro/v1.1");
    expect(cleared.body.selectedImageModel).toBeNull();
    const read = await accept(preferences.get({ headers }), [200]);
    expect(read.body.selectedImageModel).toBeNull();
  });
});
