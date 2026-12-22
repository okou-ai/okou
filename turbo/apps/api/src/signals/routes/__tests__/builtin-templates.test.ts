import { randomUUID } from "node:crypto";
import { createStore } from "ccstate";
import { describe, expect, it } from "vitest";
import { builtinTemplatesContract } from "@okouai/api-contracts/contracts/builtin-templates";
import { DOCUMENT_TEMPLATE_ITEMS } from "@okouai/core/document-template-items";
import {
  ILLUSTRATION_TEMPLATE_ITEMS,
  PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS,
} from "@okouai/core/illustration-template-items";
import { PRESENTATION_TEMPLATE_PICKER_ITEMS } from "@okouai/core/presentation-template-items";
import { WEBSITE_TEMPLATE_ITEMS } from "@okouai/core/website-template-items";
import { WORKFLOW_TEMPLATE_ITEMS } from "@okouai/core/workflow-template-items";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { builtinTemplatesRoutes } from "../builtin-templates";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const store = createStore();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

describe("GET /api/builtin-templates", () => {
  it("returns the curated template catalogs without server-only fields", async () => {
    const orgId = `org_${randomUUID()}`;
    const userId = `user_${randomUUID()}`;
    await store.set(
      seedOrgMembership$,
      { orgId, userId, role: "member" },
      context.signal,
    );
    mocks.clerk.session(userId, orgId);

    const client = setupApp({
      context,
      routes: builtinTemplatesRoutes,
    })(builtinTemplatesContract);

    const response = await accept(client.get({ headers }), [200]);

    expect(response.headers.get("cache-control")).toBe("private, max-age=300");
    expect(response.body.presentations).toHaveLength(
      PRESENTATION_TEMPLATE_PICKER_ITEMS.length,
    );
    expect(response.body.documents).toHaveLength(
      DOCUMENT_TEMPLATE_ITEMS.length,
    );
    expect(response.body.illustrations).toHaveLength(
      ILLUSTRATION_TEMPLATE_ITEMS.length,
    );
    expect(response.body.productMaterialImages).toHaveLength(
      PRODUCT_MATERIAL_IMAGE_TEMPLATE_ITEMS.length,
    );
    expect(response.body.websites).toHaveLength(WEBSITE_TEMPLATE_ITEMS.length);
    expect(response.body.workflows).toHaveLength(
      WORKFLOW_TEMPLATE_ITEMS.length,
    );
    expect(response.body.documents[0]).not.toHaveProperty("source");
    expect(response.body.workflows[0]).not.toHaveProperty("promptGuidance");
  });

  it("rejects unauthenticated requests with 401", async () => {
    const client = setupApp({
      context,
      routes: builtinTemplatesRoutes,
    })(builtinTemplatesContract);

    const response = await accept(
      client.get({ headers: { authorization: "" } }),
      [401],
    );

    expect(response.status).toBe(401);
  });
});
