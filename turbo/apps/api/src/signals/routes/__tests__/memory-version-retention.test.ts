import { cronPruneMemoryVersionsContract } from "@okouai/api-contracts/contracts/cron";
import { escapeUTF8 } from "entities";
import { DomUtils, parseDocument } from "htmlparser2";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise, joinAll } from "../../utils";
import { cronPruneMemoryVersionsRoutes } from "../cron-prune-memory-versions";
import { storageTextFile } from "./helpers/api-bdd-storage-files";
import { createPublicRunnerMemory } from "./helpers/public-runner-memory";

const context = testContext();
const CRON_SECRET = "memory-retention-cron-secret";
const R2_ENDPOINT = "https://memory-retention.r2.example.com";
const HOUR_MS = 60 * 60 * 1000;
const CHECKLIST = "Launch checklist.";
const ROLLOUT = "Launch checklist and rollout owner.";

type RunnerMemory = ReturnType<typeof createPublicRunnerMemory>;

function notes(content: string) {
  return [{ path: "notes.md", content }];
}

/** Run the operator sweep as it happens the given number of hours later. */
async function hoursLater<T>(hours: number, sweep: () => Promise<T>) {
  return await withMockNowForTest(now() + hours * HOUR_MS, sweep);
}

function storedObjects(memory: RunnerMemory, versionId: string) {
  return [...memory.objects.keys()]
    .filter((key) => {
      return key.includes(`/${versionId}/`);
    })
    .sort();
}

/** Serve the case's uploaded objects at the R2 HTTP boundary. */
function mockR2Storage(
  memory: RunnerMemory,
  beforeDelete?: (keys: readonly string[]) => Promise<void>,
) {
  mockEnv("S3_ENDPOINT", R2_ENDPOINT);
  mockEnv("S3_FORCE_PATH_STYLE", "true");
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const bucketPath = `/${bucket}`;
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  server.use(
    http.head(`${R2_ENDPOINT}${bucketPath}/*`, ({ request }) => {
      const path = new URL(request.url).pathname;
      const key = decodeURIComponent(path.slice(bucketPath.length + 1));
      const bytes = memory.objects.get(key);
      return bytes
        ? new HttpResponse(null, {
            headers: { "Content-Length": String(bytes.length) },
          })
        : new HttpResponse(null, { status: 404 });
    }),
    http.post(`${R2_ENDPOINT}${bucketPath}`, async ({ request }) => {
      expect(new URL(request.url).searchParams.has("delete")).toBeTruthy();
      const body = parseDocument(await request.text(), { xmlMode: true });
      const keys = DomUtils.getElementsByTagName("Key", body.children).map(
        (node) => {
          return DomUtils.textContent(node);
        },
      );
      expect(keys.length).toBeGreaterThan(0);
      await beforeDelete?.(keys);
      for (const key of keys) {
        memory.objects.delete(key);
      }
      const deleted = keys.map((key) => {
        return `<Deleted><Key>${escapeUTF8(key)}</Key></Deleted>`;
      });
      return HttpResponse.xml(
        `<DeleteResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">${deleted.join("")}</DeleteResult>`,
      );
    }),
  );
}

test(
  "memory-version-retention-002 makes a Run prepare again when it reuses a version retention is deleting",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("CRON_SECRET", CRON_SECRET);
    const retention = (
      await setupApp({
        context,
        routes: cronPruneMemoryVersionsRoutes,
        isolatePg: true,
      })
    )(cronPruneMemoryVersionsContract);
    const prune = () => {
      return accept(
        retention.prune({
          headers: { authorization: `Bearer ${CRON_SECRET}` },
        }),
        [200],
      );
    };
    const memory = createPublicRunnerMemory(context);
    const deletionStarted = createDeferredPromise<readonly string[]>(
      context.signal,
    );
    const deletionGate = createDeferredPromise<void>(context.signal);
    mockR2Storage(memory, async (keys) => {
      if (!deletionStarted.settled()) {
        deletionStarted.resolve(keys);
      }
      await deletionGate.promise;
    });
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, notes(CHECKLIST));
      const checklistObjects = storedObjects(memory, checklist);
      expect(checklistObjects).toHaveLength(2);
      const second = await memory.startExecution("Add the rollout owner");
      const rollout = await memory.publish(second, notes(ROLLOUT));
      const reviver = await memory.startExecution("Bring back the checklist");
      const files = [storageTextFile("notes.md", CHECKLIST)];
      const writeback = {
        runId: reviver.run.runId,
        storageId: reviver.memory.storageId,
      };
      const reused = await memory.webhooks.requestAgentStoragePrepare(
        { ...writeback, files },
        reviver.headers,
        [200],
      );
      expect(reused.body).toMatchObject({
        versionId: checklist,
        existing: true,
      });

      await flushWaitUntilForTest();
      const sweeping = hoursLater(48, prune);
      const committing = (async () => {
        const keys = await Promise.race([
          deletionStarted.promise,
          sweeping.then(() => {
            throw new Error("Expected the sweep to reach the R2 deletion");
          }),
        ]);
        expect(keys).toStrictEqual(expect.arrayContaining(checklistObjects));
        // The fenced version cannot be reused while its objects are deleted.
        await memory.webhooks.requestAgentStorageCommit(
          {
            ...writeback,
            parentVersionId: rollout,
            versionId: checklist,
            files,
          },
          reviver.headers,
          [409],
        );
      })().finally(() => {
        if (!deletionGate.settled()) {
          deletionGate.resolve();
        }
      });
      await joinAll([committing, sweeping]);
      expect(storedObjects(memory, checklist)).toStrictEqual([]);
    });
  },
);

test(
  "memory-version-retention-003 deletes a version a day after it leaves HEAD and makes a Run that reused it upload it again",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("CRON_SECRET", CRON_SECRET);
    const retention = (
      await setupApp({
        context,
        routes: cronPruneMemoryVersionsRoutes,
        isolatePg: true,
      })
    )(cronPruneMemoryVersionsContract);
    const prune = () => {
      return accept(
        retention.prune({
          headers: { authorization: `Bearer ${CRON_SECRET}` },
        }),
        [200],
      );
    };
    const memory = createPublicRunnerMemory(context);
    mockR2Storage(memory);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, notes(CHECKLIST));
      const second = await memory.startExecution("Add the rollout owner");
      const rollout = await memory.publish(second, notes(ROLLOUT));
      const checklistObjects = storedObjects(memory, checklist);
      expect(checklistObjects).toHaveLength(2);
      expect(storedObjects(memory, rollout)).toHaveLength(2);
      await flushWaitUntilForTest();

      // The replaced HEAD stays available during the one-day retention window.
      await hoursLater(12, prune);
      expect(storedObjects(memory, checklist)).toStrictEqual(checklistObjects);

      const reviver = await memory.startExecution("Bring back the checklist");
      const files = [storageTextFile("notes.md", CHECKLIST)];
      const writeback = {
        runId: reviver.run.runId,
        storageId: reviver.memory.storageId,
      };
      const reused = await memory.webhooks.requestAgentStoragePrepare(
        { ...writeback, files },
        reviver.headers,
        [200],
      );
      expect(reused.body).toMatchObject({
        versionId: checklist,
        existing: true,
      });
      await flushWaitUntilForTest();

      // A day after it left HEAD, retention removes it before the Run commits it.
      await hoursLater(48, prune);
      expect(storedObjects(memory, checklist)).toStrictEqual([]);
      const retired = await memory.webhooks.requestAgentStorageCommit(
        {
          ...writeback,
          parentVersionId: rollout,
          versionId: checklist,
          files,
        },
        reviver.headers,
        [409],
      );
      expect(retired.body).toMatchObject({ error: { code: "CONFLICT" } });

      // Preparing again issues uploads, so the Run publishes a fresh copy.
      const restored = await memory.prepare(reviver, notes(CHECKLIST));
      expect(restored.versionId).toBe(checklist);
      const committed = await memory.webhooks.requestAgentStorageCommit(
        {
          ...writeback,
          parentVersionId: rollout,
          versionId: checklist,
          files: restored.files,
        },
        reviver.headers,
        [200],
      );
      expect(committed.body).toMatchObject({ versionId: checklist });
      await memory.completePublication(reviver, checklist);
      await flushWaitUntilForTest();

      // The restored HEAD survives later sweeps; the version it replaced goes.
      await hoursLater(48, prune);
      expect(storedObjects(memory, checklist)).toHaveLength(2);
      expect(storedObjects(memory, rollout)).toStrictEqual([]);
    });
  },
);

test(
  "skips peer warming when deleting all files recreates the retired empty Memory archive",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("CRON_SECRET", CRON_SECRET);
    const retention = (
      await setupApp({
        context,
        routes: cronPruneMemoryVersionsRoutes,
        isolatePg: true,
      })
    )(cronPruneMemoryVersionsContract);
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      const group = await memory.initializeNative();
      memory.installObjects();
      const first = await memory.startExecution("Write the launch checklist");
      await memory.api.registerDirectRunner(group, {
        hostname: "peer.example.com",
      });
      const warmed: string[] = [];
      server.use(
        http.post(/\/control\/memory-warm$/, ({ request }) => {
          warmed.push(request.url);
          return new HttpResponse(null, { status: 202 });
        }),
      );
      await memory.publish(first, notes(CHECKLIST));
      await flushWaitUntilForTest();
      expect(warmed).toHaveLength(1);

      await hoursLater(48, () => {
        return accept(
          retention.prune({
            headers: { authorization: `Bearer ${CRON_SECRET}` },
          }),
          [200],
        );
      });
      // A fresh tar.gz has nonzero size even when its manifest has no files.
      const clear = await memory.startExecution("Remove all notes");
      const empty = await memory.publish(clear, []);
      expect(empty).toBe(first.memory.versionId);
      await flushWaitUntilForTest();
      expect(warmed).toHaveLength(1);
    });
  },
);
