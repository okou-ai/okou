import { createBddApi } from "./helpers/api-bdd";
import { setupApp } from "../../../__tests__/test-helpers";
import { randomUUID } from "node:crypto";
import { createRouteMocks } from "./helpers/route-test";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import {
  personalModelProvidersByTypeContract,
  personalModelProvidersMainContract,
} from "@okouai/api-contracts/contracts/personal-model-providers";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";

import { testContext, accept } from "../../../__tests__/test-context";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { meModelProvidersDeleteRoutes } from "../me-model-providers-delete";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { modelsV2Routes } from "../models";
import { captureAblyPublications } from "./helpers/ably-publications";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { createUserConfigBddApi } from "./helpers/api-bdd-user-config";
import { addPersonalSubscription } from "./helpers/personal-subscription";

const context = testContext();
const bdd = createBddApi(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

function modelNotifications(
  publications: ReturnType<typeof captureAblyPublications>,
) {
  return publications.filter(({ name }) => {
    return name === "runModelsChanged";
  });
}

test("run-model-invalidation-001 notifies only the owner about personal account changes without account details", async () => {
  const publications = captureAblyPublications(context);
  server.use(
    http.get("https://api.anthropic.com/api/oauth/profile", () => {
      return HttpResponse.json({});
    }),
    http.get("https://api.anthropic.com/api/oauth/usage", () => {
      return HttpResponse.json({});
    }),
  );
  const admin = bdd.user();
  const orgId = admin.orgId ?? "";
  createRouteMocks(context).clerk.session(admin.userId, orgId, admin.orgRole);
  const secret = `sk-ant-oat01-${randomUUID()}`;
  await accept(
    setupApp({ context, routes: meModelProvidersUpsertRoutes })(
      personalModelProvidersMainContract,
    ).upsert({
      headers,
      body: { type: "claude-code-oauth-token", secret },
    }),
    [201],
  );
  await flushWaitUntilForTest();
  const notice = {
    channel: `user-org:${admin.userId}:${orgId}:member`,
    name: "runModelsChanged",
  };
  expect(modelNotifications(publications)).toStrictEqual([notice]);

  const rejected = captureAblyPublications(context, { reject: true });
  const disconnect = setupApp({
    context,
    routes: meModelProvidersDeleteRoutes,
  })(personalModelProvidersByTypeContract);
  await accept(
    disconnect.delete({
      headers,
      params: { type: "claude-code-oauth-token" },
    }),
    [204],
  );
  await flushWaitUntilForTest();
  expect(modelNotifications(rejected)).toStrictEqual([notice]);
  await accept(
    disconnect.delete({
      headers,
      params: { type: "claude-code-oauth-token" },
    }),
    [404],
  );
});

test.each(["the last account", "the provider", "one of two accounts"] as const)(
  "the owner sees the correct default on the first notification after disconnecting %s",
  async (target) => {
    const owner = bdd.user();
    const accounts = createAuthDeviceSupportApi(context);
    const accountId = await addPersonalSubscription(context, owner);
    const hasReplacement = target === "one of two accounts";
    if (hasReplacement) {
      await addPersonalSubscription(context, owner);
    }
    const models = setupApp({ context, routes: modelsV2Routes })(
      modelsV2Contract,
    );
    const catalog = await accept(models.list({ headers }), [200]);
    const selected = catalog.body.models.find((model) => {
      return model.provider === "claude";
    });
    if (!selected) {
      throw new Error("Expected a connected Claude subscription model");
    }
    const config = createUserConfigBddApi(context);
    const preference = await config.updateModelPreference(owner, {
      selectedModel: selected.id,
      serviceTier: null,
    });
    expect(preference.selectedModel).toBe(selected.id);
    await flushWaitUntilForTest();

    const notice = {
      channel: `user-org:${owner.userId}:${owner.orgId}:member`,
      name: "runModelsChanged",
    };
    let refresh: ReturnType<typeof models.list> | undefined;
    const publications = captureAblyPublications(context, {
      onPublish({ channel, name }) {
        if (channel === notice.channel && name === notice.name) {
          refresh ??= models.list({ headers });
        }
      },
    });
    if (target === "the provider") {
      await accounts.deletePersonalModelProvider(
        owner,
        "claude-code-oauth-token",
        [204],
      );
    } else {
      await accounts.deletePersonalModelProviderAccount(owner, accountId);
    }
    await flushWaitUntilForTest();

    expect(modelNotifications(publications)).toStrictEqual([notice]);
    await expect(refresh).resolves.toMatchObject({
      status: 200,
      body: {
        preference: {
          selectedModel: hasReplacement ? selected.id : "auto",
          serviceTier: null,
        },
        models: hasReplacement
          ? expect.arrayContaining([
              expect.objectContaining({ id: selected.id }),
            ])
          : [{ id: "auto" }],
      },
    });
  },
);
