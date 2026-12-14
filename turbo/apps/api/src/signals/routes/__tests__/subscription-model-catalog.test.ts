import { randomUUID } from "node:crypto";
import { modelsV2Contract } from "@okouai/api-contracts/contracts/models";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { meModelProvidersListRoutes } from "../me-model-providers-list";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { modelsV2Routes } from "../models";
import { runModelsRoutes } from "../run-models";
import { createBddApi } from "./helpers/api-bdd";
import { makeCodexAuthJson } from "./helpers/api-bdd-auth-device";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const app = setupApp({
  context,
  routes: [
    ...modelsV2Routes,
    ...runModelsRoutes,
    ...meModelProvidersUpsertRoutes,
    ...meModelProvidersListRoutes,
  ],
});

test("lists the published subscription models and speeds through both model APIs", async () => {
  const actor = createBddApi(context).user({
    orgId: createUniqueStaffOrgIdFixture(),
  });
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  server.use(
    http.get("https://chatgpt.com/backend-api/wham/usage", () => {
      return HttpResponse.json({
        plan_type: "free",
        rate_limit: {
          primary_window: { used_percent: 100, limit_window_seconds: 18_000 },
        },
      });
    }),
  );

  await accept(
    app(personalModelProvidersMainContract).upsert({
      headers,
      body: {
        type: "codex-oauth-token",
        authMethod: "auth_json",
        secrets: {
          CODEX_AUTH_JSON: makeCodexAuthJson({ accountId: randomUUID() }),
        },
      },
    }),
    [200, 201],
  );
  await accept(
    app(personalModelProvidersMainContract).list({
      headers,
      query: { refresh: "true" },
    }),
    [200],
  );

  const models = (await accept(app(modelsV2Contract).list({ headers }), [200]))
    .body;
  expect(
    models.models.map((model) => {
      return model.id;
    }),
  ).toStrictEqual([
    "auto",
    "gpt-6-astra",
    "gpt-6.1-sol",
    "gpt-6-sol",
    "gpt-6-luna",
  ]);
  expect(models.models[1]?.tiers).toStrictEqual(["priority", "ultrafast"]);
  const legacy = await accept(
    app(runModelsMainContract).list({ headers }),
    [200],
  );
  expect(
    legacy.body.models.map((model) => {
      return model.model;
    }),
  ).toStrictEqual(
    models.models.map((model) => {
      return model.id;
    }),
  );
});
