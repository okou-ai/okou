import { randomUUID } from "node:crypto";
import { expect, test } from "vitest";

import { marketingRewardNotificationContract } from "@okouai/api-contracts/contracts/marketing-reward-notification";

import { testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";

import { marketingRewardNotificationRoutes } from "../marketing-reward-notification";

const context = testContext();
const projectionSecret =
  "projection-notification-service-secret-123456789012345";
const settlementSecret = "settlement-financial-service-secret-123456789012345";
const headers = Object.freeze({ authorization: `Bearer ${projectionSecret}` });

function projectionClient() {
  mockEnv("MARKETING_REWARDS_PROJECTION_SECRET", projectionSecret);
  return setupApp({ context, routes: marketingRewardNotificationRoutes })(
    marketingRewardNotificationContract,
  );
}

test("authenticates nonfinancial refreshes before resolving source proofs and rejects another environment", async () => {
  const api = projectionClient();
  const body = {
    kind: "progress" as const,
    version: 1 as const,
    environment: "development" as const,
    source: { kind: "event" as const, eventId: randomUUID() },
  };
  for (const credential of [
    "clerk-session",
    settlementSecret,
    "source-read-secret",
  ]) {
    const response = await api.notify({
      body,
      headers: { authorization: `Bearer ${credential}` },
    });
    expect(response.status).toBe(401);
    expect(response.headers.get("cache-control")).toBe("no-store");
  }
  expect((await api.notify({ body, headers })).status).toBe(404);
  expect(
    (
      await api.notify({
        body: { ...body, environment: "production" },
        headers,
      })
    ).status,
  ).toBe(409);
  mockEnv("MARKETING_REWARDS_PROJECTION_SECRET", undefined);
  expect((await api.notify({ body, headers })).status).toBe(503);
});
