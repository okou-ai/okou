import { cronProcessBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { cronProcessBackgroundJobsRoutes } from "../cron-process-background-jobs";

const context = testContext();
const routes = cronProcessBackgroundJobsRoutes;
const client = setupApp({ context, routes })(cronProcessBackgroundJobsContract);
const request = setupRawAppRequest({ context, routes });

test("requires the cron credential for the ordinary background-job operator", async () => {
  mockEnv("CRON_SECRET", "background-jobs-operator-secret");
  expect(
    (
      await client.process({
        headers: { authorization: "Bearer wrong" },
        query: {},
      })
    ).status,
  ).toBe(401);
});

test("rejects retired source-preparation requests instead of running unrelated jobs", async () => {
  mockEnv("CRON_SECRET", "background-jobs-operator-secret");
  const response = await request(
    "/api/cron/process-background-jobs?marketingRewardsOnly=true&maxRewardEvents=25",
    {
      headers: { authorization: "Bearer background-jobs-operator-secret" },
    },
  );
  expect(response.status).toBe(400);
});
