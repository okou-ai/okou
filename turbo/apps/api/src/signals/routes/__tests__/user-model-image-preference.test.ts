import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createRouteMocks } from "./helpers/route-test";
const context = testContext();
const mocks = createRouteMocks(context);
function authHeaders() {
  return { authorization: "Bearer clerk-session" };
}
function seedFixture() {
  const id = randomUUID();
  return {
    userId: `user_image_preference_${id}`,
    orgId: `org_image_preference_${id}`,
  };
}
function useSession(fixture: ReturnType<typeof seedFixture>) {
  mocks.clerk.session(fixture.userId, fixture.orgId);
}
describe("member image preference", () => {
  it.each([null, "auto"])(
    "stores canonical Auto for nullable or explicit intent %s",
    async (selectedModel) => {
      useSession(seedFixture());
      const client = setupApp({ context, routes: userModelPreferenceRoutes })(
        userModelPreferenceContract,
      );
      const stored = await accept(
        client.update({
          headers: authHeaders(),
          body: { selectedModel, serviceTier: null },
        }),
        [200],
      );
      expect(stored.body).toMatchObject({
        selectedModel: "auto",
        serviceTier: null,
        modelSettings: {},
      });
      const read = await accept(client.get({ headers: authHeaders() }), [200]);
      expect(read.body).toMatchObject({
        selectedModel: "auto",
        serviceTier: null,
      });
      await accept(
        client.update({
          headers: authHeaders(),
          body: {
            selectedModel: "auto",
            serviceTier: null,
            modelSettingsPatch: { model: "auto", effort: "high" },
          },
        }),
        [400],
      );
    },
  );
  it("stores, preserves, and clears a member image default", async () => {
    const fixture = await seedFixture();
    useSession(fixture);
    const preferenceClient = setupApp({
      context,
      routes: userModelPreferenceRoutes,
    })(userModelPreferenceContract);

    const stored = await accept(
      preferenceClient.update({
        headers: authHeaders(),
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: "fal-ai/flux-pro/v1.1",
        },
      }),
      [200],
    );
    expect(stored.body).toMatchObject({
      selectedModel: "auto",
      selectedImageModel: "fal-ai/flux-pro/v1.1",
    });
    expect(stored.body.updatedAt).not.toBeNull();

    const preserved = await accept(
      preferenceClient.update({
        headers: authHeaders(),
        body: { selectedModel: null, serviceTier: null },
      }),
      [200],
    );
    expect(preserved.body).toMatchObject({
      selectedModel: "auto",
      selectedImageModel: "fal-ai/flux-pro/v1.1",
    });

    const explicitlyCleared = await accept(
      preferenceClient.update({
        headers: authHeaders(),
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: null,
        },
      }),
      [200],
    );
    expect(explicitlyCleared.body.selectedImageModel).toBeNull();
  });

  it.each(["PUT", "PATCH"] as const)(
    "clears a preference when a legacy %s request selects GPT Image 1",
    async (method) => {
      useSession(seedFixture());
      const client = setupApp({ context, routes: userModelPreferenceRoutes })(
        userModelPreferenceContract,
      );
      await accept(
        client.updateImageModel({
          headers: authHeaders(),
          body: { selectedImageModel: "ideogram/v4" },
        }),
        [200],
      );

      const legacyRequest = {
        headers: authHeaders(),
        body: { selectedImageModel: "gpt-image-1" as const },
      };
      const response = await accept(
        method === "PATCH"
          ? client.updateImageModel(legacyRequest)
          : client.update({
              ...legacyRequest,
              body: {
                ...legacyRequest.body,
                selectedModel: "auto",
                serviceTier: null,
              },
            }),
        [200],
      );
      expect(response.body.selectedImageModel).toBeNull();
      const read = await accept(client.get({ headers: authHeaders() }), [200]);
      expect(read.body.selectedImageModel).toBeNull();
    },
  );

  it("pushes the image-default kind whenever the request carries the field", async () => {
    const fixture = await seedFixture();
    useSession(fixture);
    const preferenceClient = setupApp({
      context,
      routes: userModelPreferenceRoutes,
    })(userModelPreferenceContract);

    context.mocks.ably.publish.mockClear();
    await accept(
      preferenceClient.update({
        headers: authHeaders(),
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: "gpt-image-2",
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(context.mocks.ably.publish).toHaveBeenCalledWith(
      "userPreferenceChanged",
      { kinds: ["defaultModel", "defaultImageModel"] },
    );

    context.mocks.ably.publish.mockClear();
    await accept(
      preferenceClient.update({
        headers: authHeaders(),
        body: {
          selectedModel: null,
          serviceTier: null,
          selectedImageModel: null,
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(context.mocks.ably.publish).toHaveBeenCalledWith(
      "userPreferenceChanged",
      { kinds: ["defaultModel", "defaultImageModel"] },
    );

    context.mocks.ably.publish.mockClear();
    await accept(
      preferenceClient.update({
        headers: authHeaders(),
        body: { selectedModel: null, serviceTier: null },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(context.mocks.ably.publish).toHaveBeenCalledWith(
      "userPreferenceChanged",
      { kinds: ["defaultModel"] },
    );
  });
});
