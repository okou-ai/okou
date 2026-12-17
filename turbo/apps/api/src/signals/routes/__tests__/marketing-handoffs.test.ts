import { setupApp } from "../../../__tests__/test-helpers";
import { createRouteMocks } from "./helpers/route-test";
import { marketingHandoffsContract as legacyHandoffsContract } from "@okouai/api-contracts/contracts/marketing-handoffs";
import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { env, mockEnv } from "../../../lib/env";
import { marketingHandoffsRoutes } from "../marketing-handoffs";
const context = testContext();
const authorization = "Bearer clerk-session";
const sourceBucket = "test-marketing-handoffs";

const hash = "0123456789ab";

function reader() {
  mockEnv("R2_MARKETING_HANDOFF_BUCKET_NAME", sourceBucket);
  mockEnv("R2_MARKETING_HANDOFF_ACCESS_KEY_ID", "handoff-access-key");
  mockEnv("R2_MARKETING_HANDOFF_SECRET_ACCESS_KEY", "handoff-secret-key");
  return setupApp({ context, routes: marketingHandoffsRoutes })(
    legacyHandoffsContract,
  );
}

describe("Legacy link access", () => {
  it("rejects another origin even when signed in", async () => {
    createRouteMocks(context).clerk.session("user_reader", "org_reader");
    const response = await reader().resolve({
      headers: { authorization },
      extraHeaders: { origin: "https://untrusted.example" },
      params: { hash },
      body: {},
    });
    expect(response.status).toBe(403);
  });

  it("requires sign-in to resolve a link", async () => {
    const response = await reader().resolve({
      headers: {},
      extraHeaders: { origin: new URL(env("APP_URL")).origin },
      params: { hash },
      body: {},
    });
    expect(response.status).toBe(403);
  });

  it("rejects duplicate attachment selections", async () => {
    createRouteMocks(context).clerk.session("user_reader", "org_reader");
    const response = await reader().import({
      headers: { authorization },
      extraHeaders: { origin: new URL(env("APP_URL")).origin },
      params: { hash },
      body: { intentId: crypto.randomUUID(), indices: [0, 0] },
    });
    expect(response.status).toBe(400);
  });
});
