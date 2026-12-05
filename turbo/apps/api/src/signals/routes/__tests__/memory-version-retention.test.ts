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
      const sweeping = hoursLater(48, prune);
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
      await sweeping;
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
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      deleteStoredObjects(memory);
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, notes(CHECKLIST));
      const second = await memory.startExecution("Add the rollout owner");
      const rollout = await memory.publish(second, notes(ROLLOUT));
      const checklistObjects = storedObjects(memory, checklist);
      expect(checklistObjects).toHaveLength(2);
      expect(storedObjects(memory, rollout)).toHaveLength(2);
      await flushWaitUntilForTest();

      // A Run that captured the checklist before it left HEAD may still merge from it.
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
