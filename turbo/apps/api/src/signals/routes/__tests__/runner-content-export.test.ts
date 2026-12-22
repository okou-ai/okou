import { randomUUID } from "node:crypto";
import { cronProcessUserExportsContract } from "@okouai/api-contracts/contracts/cron";
import { userExportContract } from "@okouai/api-contracts/contracts/user-export";
import { unzipSync } from "fflate";
import { beforeEach, expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { cronProcessUserExportsRoutes } from "../cron-process-user-exports";
import { userExportRoutes } from "../user-export";
import type { ApiTestUser } from "./helpers/api-bdd";
import { requireOrgId } from "./helpers/chat-events-fixture";
import { installDurableUserExportStorage } from "./helpers/durable-user-export-storage";
import {
  createPublicRunnerMemory,
  memoryArchive,
} from "./helpers/public-runner-memory";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

beforeEach(() => {
  context.mocks.resend.send.mockResolvedValue({
    data: { id: `email-${randomUUID()}` },
    error: null,
  });
});
const exportsApi = setupApp({ context, routes: userExportRoutes })(
  userExportContract,
);
const exportCronApi = setupApp({
  context,
  routes: cronProcessUserExportsRoutes,
})(cronProcessUserExportsContract);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function exportOwner(
  actor: ApiTestUser,
  memoryObjects: ReadonlyMap<string, Buffer> = new Map(),
) {
  const storage = installDurableUserExportStorage(context, { prefixes: [""] });
  for (const [key, bytes] of memoryObjects) {
    storage.seedObject(key, bytes);
  }
  const headers = session(actor);
  const created = await accept(
    exportsApi.post({ headers, body: undefined }),
    [202],
  );
  await flushApiTasksForTest();
  mockEnv("CRON_SECRET", "test-cron-secret");
  await accept(
    exportCronApi.process({
      headers: { authorization: "Bearer test-cron-secret" },
    }),
    [200],
  );
  await flushApiTasksForTest();
  const exported = await accept(exportsApi.get({ headers }), [200]);
  expect(exported.body.job).toMatchObject({
    id: created.body.jobId,
    status: "completed",
    error: null,
  });
  const url = exported.body.job?.downloadUrl;
  if (!url) {
    throw new Error("Expected the completed export's download link");
  }
  return unzipSync(storage.download(url));
}

test(
  "user-export-publication-003 includes the exact archived notes written by the owner's real Runner",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const started = await memory.startExecution(
        "Save the approved account notes",
      );
      const note = "A private note from the real Runner.";
      const candidate = await memory.prepare(started, [
        { path: "notes.md", content: note },
      ]);
      await memory.webhooks.requestAgentStorageCommit(
        {
          runId: started.run.runId,
          storageId: started.memory.storageId,
          parentVersionId: started.memory.versionId,
          versionId: candidate.versionId,
          files: candidate.files,
        },
        started.headers,
        [200],
      );
      const exported = await exportOwner(memory.actor, memory.objects);
      const orgId = requireOrgId(memory.actor);
      const key = `memory/${orgId}/${started.memory.storageId}/archive.tar.gz`;
      expect(exported[key]).toStrictEqual(
        new Uint8Array(memoryArchive("notes.md", note)),
      );
    });
  },
);
