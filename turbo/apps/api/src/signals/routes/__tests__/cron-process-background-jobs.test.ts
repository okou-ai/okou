import {
  cronCleanupBackgroundJobsContract,
  cronProcessBackgroundJobsContract,
  cronProcessMarketingRewardJobsContract,
  cronProcessUserExportsContract,
} from "@okouai/api-contracts/contracts/cron";
import { beforeEach, describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { mockEnv } from "../../../lib/env";
import { createApp } from "../../../app-factory";
import { cronCleanupBackgroundJobsRoutes } from "../cron-cleanup-background-jobs";
import { cronProcessBackgroundJobsRoutes } from "../cron-process-background-jobs";
import { cronProcessMarketingRewardJobsRoutes } from "../cron-process-marketing-reward-jobs";
import { cronProcessUserExportsRoutes } from "../cron-process-user-exports";
import {
  expectGlobalSweepMissingAuth,
  expectGlobalSweepWrongAuth,
} from "./helpers/global-sweep-contract";

const context = testContext();

describe("background job cron routes", () => {
  beforeEach(() => {
    mockEnv("CRON_SECRET", "test-background-jobs-cron-secret");
  });

  it.each([
    {
      name: "process-background-jobs",
      routes: cronProcessBackgroundJobsRoutes,
      path: cronProcessBackgroundJobsContract.process.path,
    },
    {
      name: "process-marketing-reward-jobs",
      routes: cronProcessMarketingRewardJobsRoutes,
      path: cronProcessMarketingRewardJobsContract.process.path,
    },
    {
      name: "process-user-exports",
      routes: cronProcessUserExportsRoutes,
      path: cronProcessUserExportsContract.process.path,
    },
    {
      name: "cleanup-background-jobs",
      routes: cronCleanupBackgroundJobsRoutes,
      path: cronCleanupBackgroundJobsContract.cleanup.path,
    },
  ])(
    "$name rejects missing and invalid cron secrets",
    async ({ routes, path }) => {
      expect.hasAssertions();
      await expectGlobalSweepMissingAuth(context, routes, path);
      await expectGlobalSweepWrongAuth(context, routes, path);
    },
  );

  it("fails closed when source-only preparation has no delivery configuration", async () => {
    mockEnv("MARKETING_REWARDS_EVENTS_ORIGIN", undefined);
    mockEnv("MARKETING_REWARDS_EVENTS_SECRET", undefined);
    const response = await createApp({
      signal: context.signal,
      routes: cronProcessBackgroundJobsRoutes,
    }).request(
      "/api/cron/process-background-jobs?marketingRewardsOnly=true&maxRewardEvents=25",
      { headers: { authorization: "Bearer test-background-jobs-cron-secret" } },
    );
    expect(response.status).toBe(503);
    await expect(response.json()).resolves.toMatchObject({
      error: { code: "EVENT_DELIVERY_UNAVAILABLE" },
    });
  });

  it("rejects a preparation batch above its fixed bound", async () => {
    const response = await createApp({
      signal: context.signal,
      routes: cronProcessBackgroundJobsRoutes,
    }).request(
      "/api/cron/process-background-jobs?marketingRewardsOnly=true&maxRewardEvents=101",
      { headers: { authorization: "Bearer test-background-jobs-cron-secret" } },
    );
    expect(response.status).toBe(400);
  });
});
