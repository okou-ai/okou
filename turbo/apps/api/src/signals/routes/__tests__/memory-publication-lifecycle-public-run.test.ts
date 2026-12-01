import { gunzipSync } from "node:zlib";
import {
  runWebhookContract,
  webhookMemoryArchiveContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { webhooksAgentStorageRoutes } from "../webhooks-agent-storage";
import { webhooksRunMemoryArchiveRoutes } from "../webhooks-run-memory-archive";
import {
  createPublicRunnerMemory,
  memoryArchive,
} from "./helpers/public-runner-memory";

const context = testContext();
const storage = setupApp({ context, routes: webhooksAgentStorageRoutes })(
  runWebhookContract,
);
const archive = setupApp({ context, routes: webhooksRunMemoryArchiveRoutes })(
  webhookMemoryArchiveContract,
);
type Account = ReturnType<typeof createPublicRunnerMemory>;
type Execution = Awaited<ReturnType<Account["startExecution"]>>;

async function account() {
  const owner = createPublicRunnerMemory(context);
  await owner.run(async () => {
    await owner.initializeNative();
    owner.installObjects();
  });
  return owner;
}

function prepareCommit(
  run: Execution,
  prepared: Awaited<ReturnType<Account["prepare"]>>,
) {
  return {
    headers: run.headers,
    body: {
      runId: run.run.runId,
      storageId: run.memory.storageId,
      parentVersionId: run.memory.versionId,
      versionId: prepared.versionId,
      files: prepared.files,
    },
  };
}

function readPublished(execution: Execution) {
  return accept(
    archive.read({
      headers: { authorization: `Bearer ${execution.execution.firewallToken}` },
    }),
    [200],
  );
}

async function archiveContents(url: string) {
  const response = await fetch(url);
  expect(response.status).toBe(200);
  return Buffer.from(await response.arrayBuffer());
}

test(
  "memory-publication-authorization-001 reads only the current committed Memory archive from the completed Run host",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await account();
    const run = await owner.run(() => {
      return owner.startExecution("Write the deployment decision");
    });
    const filename = "decision.md";
    const content = "The change was approved.";
    await owner.run(async () => {
      const prepared = await owner.prepare(run, [{ path: filename, content }]);
      await accept(storage.storageCommit(prepareCommit(run, prepared)), [200]);
      const pending = await readPublished(run);
      expect(pending.body).toStrictEqual({});
      await owner.completePublication(run, prepared.versionId);
      await flushWaitUntilForTest();
      await accept(archive.read({ headers: run.headers }), [401]);
      const published = await readPublished(run);
      expect(published.headers.get("cache-control")).toBe("private, no-store");
      const expectedArchive = memoryArchive(filename, content);
      expect(published.body.archive).toMatchObject({
        versionId: prepared.versionId,
        archiveSize: expectedArchive.length,
      });
      if (!published.body.archive) {
        throw new Error("Expected the publication’s archive URL");
      }
      await expect(
        archiveContents(published.body.archive.archiveUrl),
      ).resolves.toStrictEqual(expectedArchive);

      const next = await owner.startExecution(
        "Write the revised deployment decision",
      );
      await owner.publish(next, [
        { path: filename, content: "The revised decision supersedes it." },
      ]);
      await flushWaitUntilForTest();
    });
    const previous = await readPublished(run);
    expect(previous.body).toStrictEqual({});
  },
);

test(
  "memory-publication-authorization-004 keeps another workspace member’s merge inputs private",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const first = await account();
    const second = await account();
    const owned = await first.run(() => {
      return first.startExecution("Read my release notes");
    });
    const foreign = await second.run(() => {
      return second.startExecution("Read another workspace’s notes");
    });
    expect(owned.memory.storageId).not.toBe(foreign.memory.storageId);
    const result = await accept(
      storage.storagePrepare({
        headers: owned.headers,
        body: {
          runId: owned.run.runId,
          storageId: foreign.memory.storageId,
          parentVersionId: foreign.memory.versionId,
          files: [],
          includeMemoryMerge: true,
        },
      }),
      [404],
    );
    expect(result.body.error.code).toBe("NOT_FOUND");
  },
);

test(
  "member-memory-initialization-010 keeps published Memory when onboarding and membership initialization repeat",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await account();
    const filename = "memory.md";
    const content = "Use the public release checklist for each deployment.";
    await owner.run(async () => {
      const first = await owner.startExecution("Save my release preference");
      const prepared = await owner.prepare(first, [
        { path: filename, content },
      ]);
      const commit = await accept(
        storage.storageCommit(prepareCommit(first, prepared)),
        [200],
      );
      expect(commit.body).toMatchObject({
        versionId: prepared.versionId,
        fileCount: 1,
      });
      await owner.completePublication(first, prepared.versionId);
      await flushWaitUntilForTest();

      const onboarded = await owner.bdd.completeOnboarding(owner.actor);
      expect(onboarded.status).toBe(200);
      owner.webhooks.configureClerkWebhookSecret();
      const membership = {
        type: "organizationMembership.created",
        data: {
          organization: { id: owner.actor.orgId },
          public_user_data: { user_id: owner.actor.userId },
        },
      };
      owner.webhooks.verifyNextClerkWebhook(membership);
      await owner.webhooks.requestClerkWebhook(
        JSON.stringify(membership),
        {},
        [200],
      );
      await flushWaitUntilForTest();

      const next = await owner.startExecution("Load my release preference");
      expect(next.memory).toMatchObject({
        storageId: first.memory.storageId,
        versionId: prepared.versionId,
      });
      expect(next.memory.empty).toBeUndefined();
      if (!next.memory.archiveUrl) {
        throw new Error("Expected a downloadable published Memory archive");
      }
      const downloaded = await archiveContents(next.memory.archiveUrl);
      expect(downloaded).toStrictEqual(memoryArchive(filename, content));
      expect(gunzipSync(downloaded).includes(content)).toBeTruthy();
    });
  },
);
