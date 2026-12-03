import { randomUUID } from "node:crypto";
import { cronCleanupBackgroundJobsContract } from "@okouai/api-contracts/contracts/cron";
import {
  workflowsCollectionContract,
  workflowsDetailContract,
} from "@okouai/api-contracts/contracts/workflows";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { cronCleanupBackgroundJobsRoutes } from "../cron-cleanup-background-jobs";
import { workflowsRoutes } from "../workflows";
import { createBddApi } from "./helpers/api-bdd";
import { createRouteMocks } from "./helpers/route-test";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";

const context = testContext();
const bdd = createBddApi(context);
const mocks = createRouteMocks(context);
const CRON_SECRET = "workflow-attachment-cleanup-test";

test("deletes retired Workflow attachment packages without reaping an in-flight save", async () => {
  // The cleanup worker claims queued deletions across every tenant.
  const app = await setupApp({
    context,
    routes: [...workflowsRoutes, ...cronCleanupBackgroundJobsRoutes],
    isolatePg: true,
  });
  mockEnv("CRON_SECRET", CRON_SECRET);
  const sweep = async () => {
    await accept(
      app(cronCleanupBackgroundJobsContract).cleanup({
        headers: { authorization: `Bearer ${CRON_SECRET}` },
      }),
      [200],
    );
  };
  const s3 = installWorkflowVolumeS3Fixture(context);
  const packageKeys = () => {
    return s3.writes.flatMap(({ key }) => {
      return key.startsWith("workflow-attachments/") ? [key] : [];
    });
  };
  const actor = bdd.user();
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  const headers = { authorization: "Bearer clerk-session" };
  const create = async (path: string, content: string) => {
    const created = await accept(
      app(workflowsCollectionContract).create({
        headers,
        body: {
          name: `attachment-cleanup-${randomUUID().slice(0, 8)}`,
          instruction: "# Attachment cleanup",
          files: [{ path, content }],
        },
      }),
      [201],
    );
    return { workflowId: created.body.id, key: packageKeys().at(-1)! };
  };

  const replaced = await create("notes.md", "replaced notes");
  const deleted = await create("draft.md", "deleted draft");
  let sweptDuringUpload = false;
  s3.beforeNextArchiveWrite(async () => {
    // The replacement is registered for cleanup but not yet published.
    await sweep();
    sweptDuringUpload = true;
  });
  await accept(
    app(workflowsDetailContract).update({
      headers,
      params: { workflowId: replaced.workflowId },
      body: { files: [{ path: "notes.md", content: "current notes" }] },
    }),
    [200],
  );
  expect(sweptDuringUpload).toBeTruthy();
  const currentKey = packageKeys().at(-1)!;
  await accept(
    app(workflowsDetailContract).delete({
      headers,
      params: { workflowId: deleted.workflowId },
    }),
    [204],
  );

  mockEnv("WORKFLOW_ATTACHMENT_CLEANUP_ENABLED", "false");
  await sweep();
  expect(s3.objects.has(replaced.key)).toBeTruthy();
  expect(s3.objects.has(deleted.key)).toBeTruthy();

  mockEnv("WORKFLOW_ATTACHMENT_CLEANUP_ENABLED", "true");
  await sweep();
  expect(s3.objects.has(replaced.key)).toBeFalsy();
  expect(s3.objects.has(deleted.key)).toBeFalsy();
  expect(s3.objects.has(currentKey)).toBeTruthy();
  const current = await accept(
    app(workflowsDetailContract).get({
      headers,
      params: { workflowId: replaced.workflowId },
    }),
    [200],
  );
  expect(current.body.fileContents).toStrictEqual([
    { path: "notes.md", content: "current notes" },
  ]);
});
