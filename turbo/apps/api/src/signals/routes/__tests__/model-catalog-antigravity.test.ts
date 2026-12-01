import { randomUUID } from "node:crypto";

import { modelCatalogContract } from "@okouai/api-contracts/contracts/model-catalog";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { modelCatalogRoutes } from "../model-catalog";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const PILOT_EFFORTS = {
  "gemini-4-neon": ["low", "medium", "high", "xhigh"],
  "gemini-4-carbon": ["low", "medium", "high"],
  "gemini-4-hydrogen": ["low", "medium", "high", "xhigh"],
} as const;
const PILOT_MODELS = Object.keys(PILOT_EFFORTS);

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

async function readCatalog(member: Member) {
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
  const response = await accept(
    setupApp({ context, routes: modelCatalogRoutes })(modelCatalogContract).get(
      { headers: { authorization: "Bearer clerk-session" } },
    ),
    [200],
  );
  return response.body;
}

describe("Antigravity model catalog", () => {
  it("model-catalog-antigravity-001 lists the three models and efforts for a member without a subscription", async () => {
    const member = {
      userId: `user_${randomUUID()}`,
      orgId: `org_${randomUUID()}`,
    };
    const catalog = await readCatalog(member);
    expect(
      catalog.models
        .filter((row) => {
          return PILOT_MODELS.includes(row.model);
        })
        .map((row) => {
          return row.displayName;
        }),
    ).toStrictEqual(["Gemini 4 Neon", "Gemini 4 Carbon", "Gemini 4 Hydrogen"]);
    for (const [model, efforts] of Object.entries(PILOT_EFFORTS)) {
      const routes = catalog.routes.filter((route) => {
        return route.model === model;
      });
      expect(routes).toStrictEqual([
        expect.objectContaining({
          providerType: "antigravity",
          subscriptionType: "antigravity",
          upstreamModel: model,
          enabled: true,
          serviceTiers: [],
          defaultServiceTier: null,
          efforts,
          defaultEffort: "medium",
          piRuntimeCapable: false,
        }),
      ]);
    }
  });
});
