import { randomUUID } from "node:crypto";
import { GetObjectCommand } from "@aws-sdk/client-s3";
import { cronProcessBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import { staffLegacyWorkflowBundleBackfillContract } from "@okouai/api-contracts/contracts/staff-legacy-workflow-bundle-backfill";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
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
const cronSecret = "legacy-workflow-bundle-backfill-test";

describe("legacy Workflow bundle backfill", () => {
  it("requires a staff session for read-only progress and processes candidates on cron ticks", async () => {
    mockEnv("CRON_SECRET", cronSecret);
    const client = await setupApp({
      context,
      routes: [
        ...staffLegacyWorkflowBundleBackfillRoutes,
        ...cronProcessBackgroundJobsRoutes,
      ],
      isolatePg: true,
    });
    const { progress } = client(staffLegacyWorkflowBundleBackfillContract);
    const { process: tick } = client(cronProcessBackgroundJobsContract);
    const session = { headers: { authorization: "Bearer clerk-session" } };
    const cron = { headers: { authorization: `Bearer ${cronSecret}` } };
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
    storage.clearWrites();
    await workflows.createWorkflow(member, {
      name: `${prefix}--instruction`,
      instruction: "An already canonical converted Workflow.",
    });
    const canonicalKey = storage.writes.find((write) => {
      return write.key.startsWith("bundles/v1/");
    })?.key;
    if (!canonicalKey) {
      throw new Error("Expected the canonical package");
    }
    await workflows.createWorkflow(member, {
      name: prefix,
      instruction: "Outside the migration cohort.",
    });
    storage.clearWrites();

    expect((await progress({ headers: {} })).status).toBe(401);
    expect((await progress(cron)).status).toBe(403);
    mocks.clerk.session(member.userId, member.orgId, member.orgRole);
    expect((await progress(session)).status).toBe(403);

    mocks.clerk.session(staff.userId, staff.orgId, staff.orgRole);
    const beforeTick = await accept(progress(session), [200]);
    expect(beforeTick.headers.get("Cache-Control")).toBe("private, no-store");
    expect(beforeTick.body).toMatchObject({
      discoveryComplete: false,
      undiscovered: 2,
      estimatedCompletionAt: expect.any(String),
      canonical: 0,
      retryable: 0,
      lastActivity: null,
    });

    const send = context.mocks.s3.send.getMockImplementation();
    if (!send) {
      throw new Error("Expected the object storage fixture");
    }
    const reads: string[] = [];
    let overlappingTick: unknown;
    let overlappingProgress: unknown;
    context.mocks.s3.send.mockImplementation(async (request: unknown) => {
      if (request instanceof GetObjectCommand) {
        const key = request.input.Key;
        if (key === canonicalKey || key === missing) {
          const firstRead = !reads.includes(key);
          reads.push(key);
          if (key === canonicalKey && firstRead) {
            // Trigger the second cron while the first still owns this R2 read.
            overlappingTick = await tick(cron);
            overlappingProgress = await progress(session);
          }
        }
      }
      return send(request);
    });

    await accept(tick(cron), [200]);
    expect(overlappingTick).toMatchObject({ status: 200 });
    expect(overlappingProgress).toMatchObject({
      status: 200,
      body: { running: 1, canonical: 0 },
    });
    const completed = await accept(progress(session), [200]);
    expect(completed.body).toMatchObject({
      discoveryComplete: true,
      undiscovered: 0,
      estimatedCompletionAt: expect.any(String),
      pending: 0,
      running: 0,
      migrated: 0,
      canonical: 1,
      deleted: 0,
      retryable: 1,
      failed: 0,
      lastActivity: expect.any(String),
    });
    await accept(tick(cron), [200]);
    expect(reads.sort()).toStrictEqual([canonicalKey, missing].sort());
    expect(storage.writes).toHaveLength(0);
  });

  it("defers later work when the cron tick runs out of time", async () => {
    mockEnv("CRON_SECRET", cronSecret);
    const client = await setupApp({
      context,
      routes: [
        ...staffLegacyWorkflowBundleBackfillRoutes,
        ...cronProcessBackgroundJobsRoutes,
      ],
      isolatePg: true,
    });
    const { progress } = client(staffLegacyWorkflowBundleBackfillContract);
    const { process: tick } = client(cronProcessBackgroundJobsContract);
    const session = { headers: { authorization: "Bearer clerk-session" } };
    const cron = { headers: { authorization: `Bearer ${cronSecret}` } };
    const { actor } = await workflows.setupWorkflowOrg({ orgId: staffOrg });
    const storage = installWorkflowVolumeS3Fixture(context);
    await workflows.createWorkflow(actor, {
      name: "budget-first--instruction",
      instruction: "First bundle to verify.",
    });
    await workflows.createWorkflow(actor, {
      name: "budget-second--instruction",
      instruction: "Second bundle to verify.",
    });
    const keys = new Set(
      storage.writes.map((write) => {
        return write.key;
      }),
    );
    const send = context.mocks.s3.send.getMockImplementation();
    if (!send) {
      throw new Error("Expected the object storage fixture");
    }
    const budget = new AbortController();
    context.mocks.abortSignal.timeout.mockImplementation((milliseconds) => {
      return milliseconds === 20_000 ? budget.signal : undefined;
    });
    let reads = 0;
    context.mocks.s3.send.mockImplementation((request: unknown) => {
      if (
        request instanceof GetObjectCommand &&
        keys.has(request.input.Key ?? "")
      ) {
        reads++;
        if (reads === 2) {
          const deadline = new DOMException(
            "Cron budget expired",
            "TimeoutError",
          );
          budget.abort(deadline);
          throw deadline;
        }
      }
      return send(request);
    });

    await expect(tick(cron)).resolves.toMatchObject({
      status: 200,
      body: { processed: 1 },
    });
    await expect(progress(session)).resolves.toMatchObject({
      status: 200,
      body: { canonical: 1, running: 1, retryable: 0, failed: 0 },
    });
  });
});
