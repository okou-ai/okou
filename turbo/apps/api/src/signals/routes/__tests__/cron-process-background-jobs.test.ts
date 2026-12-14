import { cronProcessBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { cronProcessBackgroundJobsRoutes } from "../cron-process-background-jobs";

const context = testContext();
const routes = cronProcessBackgroundJobsRoutes;
const client = setupApp({ context, routes })(cronProcessBackgroundJobsContract);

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
