import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { createApp } from "../../../app-factory";
import { mockEnv } from "../../../lib/env";
import { cronProcessBackgroundJobsRoutes } from "../cron-process-background-jobs";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const workflows = createWorkflowsBddApi(context);
const route = "/api/cron/legacy-workflow-bundle-inventory";
const secret = "workflow-bundle-inventory-test";

function inventory(query = "", authorization = `Bearer ${secret}`) {
  mockEnv("CRON_SECRET", secret);
  return createApp({
    signal: context.signal,
    routes: cronProcessBackgroundJobsRoutes,
  }).request(`${route}${query}`, { headers: { authorization } });
}

describe("legacy Workflow bundle operator inventory", () => {
  it("requires the cron credential and validates its bounds", async () => {
    expect((await inventory("", "Bearer wrong")).status).toBe(401);
    expect((await inventory("?limit=21")).status).toBe(400);
    expect((await inventory("?after=invalid")).status).toBe(400);
  });

  it("paginates canonical packages and keeps a missing archive unresolved on repeated reads", async () => {
    const emptyCounts = {
      canonical: 0,
      documentOnly: 0,
      attachmentOnly: 0,
      documentAndAttachment: 0,
      unresolved: 0,
    };
    const { actor } = await workflows.setupWorkflowOrg();
    const storage = installWorkflowVolumeS3Fixture(context);
    const prefix = `inventory-${randomUUID().slice(0, 8)}`;
    const first = await workflows.createWorkflow(actor, {
      name: `${prefix}--wf-original`,
      instruction: "Keep the ordinary Workflow.",
    });
    const firstKey = storage.writes.find((write) => {
      return write.key.startsWith("bundles/v1/");
    })?.key;
    if (!firstKey) {
      throw new Error("Expected a published Workflow bundle");
    }
    const second = await workflows.createWorkflow(actor, {
      name: `${prefix}--instruction`,
      instruction: "Keep the converted Workflow.",
    });
    await workflows.createWorkflow(actor, {
      name: `${prefix}-normal`,
      instruction: "This lies outside the inventory.",
    });
    const [cursor] = [first, second].sort();
    storage.clearWrites();

    const page = await inventory("?limit=1");
    expect(page.status).toBe(200);
    await expect(page.json()).resolves.toStrictEqual({
      ...emptyCounts,
      canonical: 1,
      nextCursor: cursor,
    });
    const tail = await inventory(`?limit=1&after=${cursor}`);
    expect(tail.status).toBe(200);
    await expect(tail.json()).resolves.toStrictEqual({
      ...emptyCounts,
      canonical: 1,
      nextCursor: null,
    });
    expect(storage.writes).toHaveLength(0);
    storage.objects.delete(firstKey);

    const read = async () => {
      const result = await inventory();
      expect(result.status).toBe(200);
      await expect(result.json()).resolves.toStrictEqual({
        ...emptyCounts,
        canonical: 1,
        unresolved: 1,
        nextCursor: null,
      });
    };
    await Promise.all([read(), read()]);
    expect(storage.writes).toHaveLength(0);
  });
});
