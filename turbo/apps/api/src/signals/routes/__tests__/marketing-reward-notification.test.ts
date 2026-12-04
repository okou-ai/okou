import { randomUUID } from "node:crypto";
import { marketingRewardNotificationContract } from "@okouai/api-contracts/contracts/marketing-reward-notification";
import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { env, mockEnv } from "../../../lib/env";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { marketingRewardNotificationRoutes } from "../marketing-reward-notification";
import { captureAblyPublications } from "./helpers/ably-publications";

const context = testContext();
const notifications = setupApp({
  context,
  routes: marketingRewardNotificationRoutes,
})(marketingRewardNotificationContract);

describe("POST /api/internal/marketing/get-started/notifications", () => {
  it("marketing-reward-notification-005 requires a dedicated projection credential and matching environment before resolving a refresh source", async () => {
    mockEnv("ENV", "development");
    const secret = `projection-${randomUUID()}`;
    mockEnv("MARKETING_REWARDS_PROJECTION_SECRET", secret);
    mockEnv("CRON_SECRET", `cron-${randomUUID()}`);
    mockEnv(
      "MARKETING_REWARDS_SETTLEMENT_SECRET",
      `settlement-${randomUUID()}-${randomUUID()}`,
    );
    const publications = captureAblyPublications(context);
    const headers = { authorization: `Bearer ${secret}` };
    const body = {
      kind: "progress" as const,
      version: 1 as const,
      environment: "development" as const,
      source: { kind: "event" as const, eventId: randomUUID() },
    };

    const wrongCredentials = await Promise.all(
      [
        "Bearer clerk-session",
        `Bearer ${env("CRON_SECRET")}`,
        `Bearer ${env("MARKETING_REWARDS_SETTLEMENT_SECRET")}`,
      ].map((authorization) => {
        return notifications.notify({
          headers: { authorization },
          body,
        });
      }),
    );
    const missing = await notifications.notify({ headers, body });
    const wrongEnvironment = await notifications.notify({
      headers,
      body: { ...body, environment: "production" },
    });
    await flushWaitUntilForTest();
    mockEnv("MARKETING_REWARDS_PROJECTION_SECRET", undefined);
    const unconfigured = await notifications.notify({ headers, body });

    for (const response of wrongCredentials) {
      expect(response.status).toBe(401);
      expect(response.headers.get("cache-control")).toBe("no-store");
    }
    expect(missing.status).toBe(404);
    expect(wrongEnvironment.status).toBe(409);
    expect(publications).toStrictEqual([]);
    expect(unconfigured.status).toBe(503);
  });
});
