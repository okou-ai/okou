import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import { createApp } from "../../../app-factory";
import { mockEnv } from "../../../lib/env";
import { cronProcessBackgroundJobsRoutes } from "../cron-process-background-jobs";
import { staffLegacyWorkflowBundleBackfillRoutes } from "../staff-legacy-workflow-bundle-backfill";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const workflows = createWorkflowsBddApi(context);
const mocks = createRouteMocks(context);
const staffOrg = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";
const progressPath = "/api/staff/legacy-workflow-bundle-backfill/progress";
const cronPath = "/api/cron/process-background-jobs";
const cronSecret = "legacy-workflow-bundle-backfill-test";

function app() {
  return createApp({
    signal: context.signal,
    routes: [
      ...staffLegacyWorkflowBundleBackfillRoutes,
      ...cronProcessBackgroundJobsRoutes,
    ],
  });
}

describe("legacy Workflow bundle backfill", () => {
  it("requires a staff session for read-only progress and processes candidates only after activation", async () => {
    mockEnv("LEGACY_WORKFLOW_BUNDLE_BACKFILL_ENABLED", "false");
    mockEnv("CRON_SECRET", cronSecret);
    const { actor: member } = await workflows.setupWorkflowOrg();
    const { actor: staff } = await workflows.setupWorkflowOrg({
      orgId: staffOrg,
    });
    const storage = installWorkflowVolumeS3Fixture(context);
    const prefix = `backfill-${randomUUID().slice(0, 8)}`;
    await workflows.createWorkflow(member, {
      name: `${prefix}--wf-source`,
      instruction: "The worker should read this published package.",
    });
    const missing = storage.writes.find((write) => {
      return write.key.startsWith("bundles/v1/");
    })?.key;
    if (!missing) {
      throw new Error("Expected the previously published package");
    }
    storage.objects.delete(missing);
    await workflows.createWorkflow(member, {
      name: `${prefix}--instruction`,
      instruction: "An already canonical converted Workflow.",
    });
    await workflows.createWorkflow(member, {
      name: prefix,
      instruction: "Outside the migration cohort.",
    });
    storage.clearWrites();

    const client = app();
    const session = { headers: { authorization: "Bearer clerk-session" } };
    const cron = { headers: { authorization: `Bearer ${cronSecret}` } };
    expect((await client.request(progressPath)).status).toBe(401);
    expect((await client.request(progressPath, cron)).status).toBe(403);
    mocks.clerk.session(member.userId, member.orgId, member.orgRole);
    expect((await client.request(progressPath, session)).status).toBe(403);

    mocks.clerk.session(staff.userId, staff.orgId, staff.orgRole);
    expect((await client.request(cronPath, cron)).status).toBe(200);
    const paused = await client.request(progressPath, session);
    expect(paused.status).toBe(200);
    expect(paused.headers.get("Cache-Control")).toBe("private, no-store");
    await expect(paused.json()).resolves.toMatchObject({
      enabled: false,
      discoveryComplete: false,
      canonical: 0,
      retryable: 0,
      lastActivity: null,
    });

    mockEnv("LEGACY_WORKFLOW_BUNDLE_BACKFILL_ENABLED", "true");
    const ticks = await Promise.all([
      client.request(cronPath, cron),
      client.request(cronPath, cron),
    ]);
    for (const tick of ticks) {
      expect(tick.status).toBe(200);
    }
    const completed = await client.request(progressPath, session);
    expect(completed.status).toBe(200);
    await expect(completed.json()).resolves.toMatchObject({
      enabled: true,
      discoveryComplete: true,
      pending: 0,
      running: 0,
      migrated: 0,
      canonical: 1,
      deleted: 0,
      retryable: 1,
      failed: 0,
      lastActivity: expect.any(String),
    });
    expect(storage.writes).toHaveLength(0);
  });
});
