import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { modelCatalogContract } from "@okouai/api-contracts/contracts/model-catalog";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { modelCatalogRoutes } from "../model-catalog";
import { runModelsRoutes } from "../run-models";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const clerk = createRouteMocks(context).clerk;
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const models: readonly string[] = Object.freeze([
  "gemini-4-neon",
  "gemini-4-carbon",
  "gemini-4-hydrogen",
]);

async function pilotCatalog() {
  const client = setupApp({ context, routes: modelCatalogRoutes })(
    modelCatalogContract,
  );
  const { body } = await accept(client.get({ headers }), [200]);
  return {
    models: body.models.filter((entry) => {
      return models.includes(entry.model);
    }),
    routes: body.routes.filter((route) => {
      return models.includes(route.model);
    }),
  };
}

describe("Antigravity model catalog", () => {
  it("lists the three models and their effort options without a subscription", async () => {
    const staff = {
      orgId: createUniqueStaffOrgIdFixture(),
      userId: `user_${randomUUID()}`,
    };
    clerk.session(staff.userId, staff.orgId, "org:member");
    const pilot = await pilotCatalog();
    expect(
      pilot.models.map((row) => {
        return row.model;
      }),
    ).toStrictEqual(models);
    expect(pilot.routes).toHaveLength(3);
    for (const model of models) {
      expect(pilot.routes).toContainEqual(
        expect.objectContaining({
          model,
          upstreamModel: model,
          providerType: "antigravity",
          subscriptionType: "antigravity",
          concreteProviderType: "antigravity",
          enabled: true,
          defaultEffort: "medium",
          efforts:
            model === "gemini-4-carbon"
              ? ["low", "medium", "high"]
              : ["low", "medium", "high", "xhigh"],
          serviceTiers: [],
          piRuntimeCapable: false,
        }),
      );
    }
  });

  it("keeps an unbound Google selection out of runnable models and rejects a direct thread request", async () => {
    const staff = {
      orgId: createUniqueStaffOrgIdFixture(),
      userId: `user_${randomUUID()}`,
    };
    const threads = setupApp({ context, routes: chatThreadCreateRoutes })(
      chatThreadsContract,
    );
    const available = setupApp({ context, routes: runModelsRoutes })(
      runModelsMainContract,
    );
    clerk.session(staff.userId, staff.orgId, "org:member");
    const { body } = await accept(available.list({ headers }), [200]);
    expect(
      body.models.map((entry) => {
        return entry.model;
      }),
    ).toStrictEqual(["auto"]);
    for (const model of models) {
      const response = await accept(
        threads.create({ headers, body: { model } }),
        [400],
      );
      expect(response.body.error.message).toBe(
        "This model requires a connected personal Google AI subscription.",
      );
    }
  });
});
