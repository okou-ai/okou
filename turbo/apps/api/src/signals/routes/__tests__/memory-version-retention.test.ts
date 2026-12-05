import { DeleteObjectsCommand } from "@aws-sdk/client-s3";
import { cronPruneMemoryVersionsContract } from "@okouai/api-contracts/contracts/cron";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { cronPruneMemoryVersionsRoutes } from "../cron-prune-memory-versions";
import { storageTextFile } from "./helpers/api-bdd-storage-files";
import { createPublicRunnerMemory } from "./helpers/public-runner-memory";

const context = testContext();
const CRON_SECRET = "memory-retention-cron-secret";
const TWO_DAYS_MS = 2 * 24 * 60 * 60 * 1000;
const CHECKLIST = { path: "notes.md", content: "Launch checklist." };
const ROLLOUT = {
  path: "notes.md",
  content: "Launch checklist and rollout owner.",
};

type RunnerMemory = ReturnType<typeof createPublicRunnerMemory>;
const CRON_HEADERS = { authorization: `Bearer ${CRON_SECRET}` };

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
  let deletionStarted = () => {};
  const started = new Promise<void>((resolve) => {
    deletionStarted = resolve;
  });
  context.mocks.s3.send.mockImplementation(async (command: unknown) => {
    if (!(command instanceof DeleteObjectsCommand)) {
      return await send?.(command);
    }
    deletionStarted();
    await gate;
    for (const entry of command.input.Delete?.Objects ?? []) {
      if (entry.Key) {
        memory.objects.delete(entry.Key);
      }
    }
    return {};
  });
  return started;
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
        return accept(retention.prune({ headers: CRON_HEADERS }), [200]);
      });
      return swept.body;
    };
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      void deleteStoredObjects(memory);
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, [CHECKLIST]);
      const holder = await memory.startExecution("Review the launch checklist");
      expect(holder.memory.versionId).toBe(checklist);
      const second = await memory.startExecution("Add the rollout owner");
      const rollout = await memory.publish(second, [ROLLOUT]);
      const checklistObjects = storedObjects(memory, checklist);
      const rolloutObjects = storedObjects(memory, rollout);
      expect(checklistObjects).toHaveLength(2);

      // Only the initial empty version goes; the running Run keeps its capture.
      expect(await sweep()).toStrictEqual({ retired: 1 });
      expect(storedObjects(memory, checklist)).toStrictEqual(checklistObjects);

      await memory.cancel(holder);
      await flushWaitUntilForTest();
      expect(await sweep()).toStrictEqual({ retired: 1 });
      expect(storedObjects(memory, checklist)).toStrictEqual([]);
      expect(storedObjects(memory, rollout)).toStrictEqual(rolloutObjects);
      expect(await sweep()).toStrictEqual({ retired: 0 });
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
        return accept(retention.prune({ headers: CRON_HEADERS }), [200]);
      });
      return swept.body;
    };
    const memory = createPublicRunnerMemory(context);
    await memory.run(async () => {
      await memory.initializeNative();
      memory.installObjects();
      const first = await memory.startExecution("Write the launch checklist");
      const checklist = await memory.publish(first, [CHECKLIST]);
      const second = await memory.startExecution("Add the rollout owner");
      const rollout = await memory.publish(second, [ROLLOUT]);
      const reviver = await memory.startExecution("Bring back the checklist");
      const files = [storageTextFile(CHECKLIST.path, CHECKLIST.content)];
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

      let releaseDeletion = () => {};
      const deletionGate = new Promise<void>((resolve) => {
        releaseDeletion = resolve;
      });
      const deletionStarted = deleteStoredObjects(memory, deletionGate);
      const sweeping = sweep();
      await deletionStarted;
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
      releaseDeletion();
      expect(await sweeping).toStrictEqual({ retired: 2 });

      const restored = await memory.prepare(reviver, [CHECKLIST]);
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
      expect(committed.body).toMatchObject({
        versionId: checklist,
        deduplicated: false,
      });
    });
  },
);
