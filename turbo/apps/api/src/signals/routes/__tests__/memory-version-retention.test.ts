import { DeleteObjectsCommand } from "@aws-sdk/client-s3";
import { cronPruneMemoryVersionsContract } from "@okouai/api-contracts/contracts/cron";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { cronPruneMemoryVersionsRoutes } from "../cron-prune-memory-versions";
import { storageTextFile } from "./helpers/api-bdd-storage-files";
import { createPublicRunnerMemory } from "./helpers/public-runner-memory";

const context = testContext();
const CRON_SECRET = "memory-retention-cron-secret";
const TWO_DAYS_MS = 2 * 24 * 60 * 60 * 1000;
const CHECKLIST = "Launch checklist.";
const ROLLOUT = "Launch checklist and rollout owner.";

type RunnerMemory = ReturnType<typeof createPublicRunnerMemory>;

function notes(content: string) {
  return [{ path: "notes.md", content }];
}
/** Run the operator sweep as it happens two days after the scenario. */
async function twoDaysLater<T>(sweep: () => Promise<T>): Promise<T> {
  mockEnv("CRON_SECRET", CRON_SECRET);
  return await withMockNowForTest(now() + TWO_DAYS_MS, sweep);
}

function storedObjects(memory: RunnerMemory, versionId: string) {
  return [...memory.objects.keys()]
    .filter((key) => {
      return key.includes(`/${versionId}/`);
    })
    .sort();
}

/** Remove deleted objects from the fixture's R2, optionally after a gate. */
function deleteStoredObjects(memory: RunnerMemory, gate?: Promise<void>) {
  const send = context.mocks.s3.send.getMockImplementation();
  const started = createDeferredPromise<void>(context.signal);
  context.mocks.s3.send.mockImplementation(async (command: unknown) => {
    if (!(command instanceof DeleteObjectsCommand)) {
      return await send?.(command);
    }
    if (!started.settled()) {
      started.resolve();
    }
    await gate;
    for (const entry of command.input.Delete?.Objects ?? []) {
      if (entry.Key) {
        memory.objects.delete(entry.Key);
      }
    }
    return {};
  });
  return { started: started.promise };
}

test(
  "memory-version-retention-001 deletes a version a day after it leaves HEAD unless a running Run captured it",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const retention = (
      await setupApp({
        context,
        routes: cronPruneMemoryVersionsRoutes,
        isolatePg: true,
      })
    )(cronPruneMemoryVersionsContract);
    const sweep = async () => {
      const swept = await twoDaysLater(() => {
        return accept(
          retention.prune({
            headers: { authorization: `Bearer ${CRON_SECRET}` },
          }),
          [200],
        );
      });
      return swept.body;
    };
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      deleteStoredObjects(memory);
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, notes(CHECKLIST));
      const holder = await memory.startExecution("Review the launch checklist");
      expect(holder.memory.versionId).toBe(checklist);
      const second = await memory.startExecution("Add the rollout owner");
      const rollout = await memory.publish(second, notes(ROLLOUT));
      const checklistObjects = storedObjects(memory, checklist);
      const rolloutObjects = storedObjects(memory, rollout);
      expect(checklistObjects).toHaveLength(2);
      await flushWaitUntilForTest();

      // Only the initial empty version goes; the running Run keeps its capture.
      await expect(sweep()).resolves.toStrictEqual({ retired: 1 });
      expect(storedObjects(memory, checklist)).toStrictEqual(checklistObjects);

      await memory.cancel(holder);
      await flushWaitUntilForTest();
      await expect(sweep()).resolves.toStrictEqual({ retired: 1 });
      expect(storedObjects(memory, checklist)).toStrictEqual([]);
      expect(storedObjects(memory, rollout)).toStrictEqual(rolloutObjects);
      await expect(sweep()).resolves.toStrictEqual({ retired: 0 });
    });
  },
);

test(
  "memory-version-retention-002 makes a Run that republishes a retiring version upload it again",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const retention = (
      await setupApp({
        context,
        routes: cronPruneMemoryVersionsRoutes,
        isolatePg: true,
      })
    )(cronPruneMemoryVersionsContract);
    const sweep = async () => {
      const swept = await twoDaysLater(() => {
        return accept(
          retention.prune({
            headers: { authorization: `Bearer ${CRON_SECRET}` },
          }),
          [200],
        );
      });
      return swept.body;
    };
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, notes(CHECKLIST));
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
      const deletionGate = createDeferredPromise<void>(context.signal);
      const deletion = deleteStoredObjects(memory, deletionGate.promise);
      const sweeping = sweep();
      await deletion.started;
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
      deletionGate.resolve();
      await expect(sweeping).resolves.toStrictEqual({ retired: 2 });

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
      // A fresh registration, not a reuse of the retired row.
      expect(committed.body).toMatchObject({ versionId: checklist });
      expect(committed.body).not.toHaveProperty("deduplicated");
    });
  },
);

test(
  "memory-version-retention-003 asks a Run to prepare again when its reused version was retired before commit",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const retention = (
      await setupApp({
        context,
        routes: cronPruneMemoryVersionsRoutes,
        isolatePg: true,
      })
    )(cronPruneMemoryVersionsContract);
    const sweep = async () => {
      const swept = await twoDaysLater(() => {
        return accept(
          retention.prune({
            headers: { authorization: `Bearer ${CRON_SECRET}` },
          }),
          [200],
        );
      });
      return swept.body;
    };
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      deleteStoredObjects(memory);
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, notes(CHECKLIST));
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

      // Retention removes the reused version before the Run commits it.
      await expect(sweep()).resolves.toStrictEqual({ retired: 2 });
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
      expect(committed.body).not.toHaveProperty("deduplicated");
      expect(storedObjects(memory, checklist)).toHaveLength(2);
    });
  },
);
