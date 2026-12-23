import { randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
import {
  type CommittedMemoryArchive,
  runWebhookContract,
  webhookMemoryArchiveContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { createDeferredPromise } from "../../utils";
import { env } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { webhooksAgentStorageRoutes } from "../webhooks-agent-storage";
import { webhooksRunMemoryArchiveRoutes } from "../webhooks-run-memory-archive";
import {
  createPublicRunnerMemory,
  memoryArchive,
  memoryFilesArchive,
} from "./helpers/public-runner-memory";
import { storageTextFile } from "./helpers/api-bdd-storage-files";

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
  return await owner.run(async () => {
    const group = await owner.initializeNative();
    owner.installObjects();
    return { ...owner, group };
  });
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
  "memory-publication-authorization-001 reads the current committed Memory on the host and warms peers once at completion",
  { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      const { group } = owner;
      // Two fresh processes share the only eligible host. Only the latest
      // heartbeat should receive a warm, regardless of the archive version.
      const hostname = "peer-a.example.com";
      const [peer] = await Promise.all([
        owner.api.registerDirectRunner(group, {
          hostname,
          runnerIdentity: { runnerId: randomUUID(), heartbeatGeneration: 7 },
        }),
        withMockNowForTest(now() - 30_000, () => {
          return owner.api.registerDirectRunner(group, { hostname });
        }),
        withMockNowForTest(now() - 240_000, () => {
          return owner.api.registerDirectRunner(group, {
            hostname: "stale.example.com",
          });
        }),
        owner.api.registerDirectRunner(group, { hostname: "10.0.0.1" }),
        owner.api.registerDirectRunner(`${group}-other`, {
          hostname: "other-group.example.com",
        }),
        owner.api.registerDirectRunner(group, {
          hostname: "draining.example.com",
          heartbeat: { mode: "draining" },
        }),
        owner.api.registerDirectRunner(group, {
          hostname: "inactive.example.com",
          heartbeat: { ingressServiceActive: false },
        }),
      ]);
      const requests: {
        host: string;
        path: string;
        authorization: string | null;
        generation: string | null;
        archive: CommittedMemoryArchive;
      }[] = [];
      const messageTopic = `chatThreadMessageCreated:${run.run.threadId}`;
      const peerRequest = createDeferredPromise<AbortSignal>(context.signal);
      const releasePeer = createDeferredPromise<void>(context.signal);
      server.use(
        http.post(/\/control\/memory-warm$/, async ({ request }) => {
          const url = new URL(request.url);
          requests.push({
            host: url.hostname,
            path: url.pathname,
            authorization: request.headers.get("authorization"),
            generation: request.headers.get(
              "x-okou-runner-heartbeat-generation",
            ),
            archive:
              webhookMemoryArchiveContract.read.responses[200].shape.archive
                .unwrap()
                .strict()
                .parse(await request.json()),
          });
          if (!peerRequest.settled()) {
            peerRequest.resolve(request.signal);
            await releasePeer.promise;
          }
          return new HttpResponse(null, { status: 503 });
        }),
      );
      const pending = await readPublished(run);
      expect(pending.body).toStrictEqual({});
      await flushApiTasksForTest();
      expect(requests).toStrictEqual([]);
      // Only count notifications sent during this completion.
      context.mocks.ably.publish.mockClear();
      const controller = new AbortController();
      // The request owns peer warming. The delivery Workflow must be able
      // to notify the thread even while the peer request is blocked.
      const completion = owner.completePublication(
        run,
        prepared.versionId,
        undefined,
        controller.signal,
      );
      const peerSignal = await peerRequest.promise;
      await flushApiTasksForTest();
      expect(context.mocks.ably.publish).toHaveBeenCalledWith(messageTopic, {
        syncThroughSeqId: expect.any(Number),
      });
      expect(peerSignal.aborted).toBeFalsy();
      controller.abort();
      expect(peerSignal.aborted).toBeTruthy();
      releasePeer.resolve();
      const completed = await completion;
      expect(completed.body).toMatchObject({ status: "completed" });
      await owner.completePublication(run, prepared.versionId);
      await accept(archive.read({ headers: run.headers }), [401]);
      const published = await readPublished(run);
      const repeated = await readPublished(run);
      expect(repeated.body.archive?.versionId).toBe(prepared.versionId);
      expect(published.headers.get("cache-control")).toBe("private, no-store");
      const expectedArchive = memoryArchive(filename, content);
      expect(published.body.archive).toMatchObject({
        versionId: prepared.versionId,
        archiveSize: expectedArchive.length,
      });
      if (!published.body.archive) {
        throw new Error("Expected the publication’s archive URL");
      }
      await flushApiTasksForTest();
      expect(requests).toStrictEqual([
        {
          host: hostname,
          path: `/runners/${peer.runnerId}/control/memory-warm`,
          authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
          generation: String(peer.heartbeatGeneration),
          archive: {
            versionId: prepared.versionId,
            archiveSize: expectedArchive.length,
            archiveUrl: expect.any(String),
          },
        },
      ]);

      const [warm] = requests;
      if (!warm) {
        throw new Error("Expected a peer warm request");
      }
      await expect(
        archiveContents(warm.archive.archiveUrl),
      ).resolves.toStrictEqual(expectedArchive);
      await expect(
        archiveContents(published.body.archive.archiveUrl),
      ).resolves.toStrictEqual(expectedArchive);

      const next = await owner.startExecution(
        "Write the revised deployment decision",
      );
      await Promise.all(
        ["peer-b.example.com", "peer-c.example.com", "peer-d.example.com"].map(
          (host) => {
            return owner.api.registerDirectRunner(group, { hostname: host });
          },
        ),
      );
      requests.length = 0;
      await owner.publish(next, [
        { path: filename, content: "The revised decision supersedes it." },
      ]);
      await flushApiTasksForTest();
      expect(requests).toHaveLength(2);
      expect(
        new Set(
          requests.map(({ host }) => {
            return host;
          }),
        ).size,
      ).toBe(2);
    });
    const previous = await readPublished(run);
    expect(previous.body).toStrictEqual({});
  },
);

test("the next Web send reuses a warmed download for the same Memory version", async () => {
  const owner = await account();
  await owner.run(async () => {
    const first = await owner.startExecution("Save release notes");
    const versionId = await owner.publish(first, [
      { path: "notes.md", content: "Ship on Friday" },
    ]);
    await flushApiTasksForTest();
    // The external signer embeds its issue time. A later cold read would
    // return a different URL even for the same object.
    const issued = now();
    const cold = await withMockNowForTest(issued, () => {
      return owner.startExecution("Read the notes");
    });
    expect(cold.memory.versionId).toBe(versionId);
    expect(cold.memory.archiveUrl).toContain(`signedAt=${issued}`);
    await owner.completePublication(cold, versionId);
    await flushApiTasksForTest();
    const warm = await withMockNowForTest(issued + 1000, () => {
      return owner.startExecution("Read them again");
    });
    expect(warm.memory).toMatchObject({
      versionId,
      archiveUrl: cold.memory.archiveUrl,
    });
  });
});

test(
  "skips peer warming for unchanged Memory, unpublished outputs and failed Runs",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await account();
    await owner.run(async () => {
      const unchanged = await owner.startExecution("Read the release notes");
      await owner.api.registerDirectRunner(owner.group, {
        hostname: "peer.example.com",
      });
      const requests: string[] = [];
      server.use(
        http.post(/\/control\/memory-warm$/, ({ request }) => {
          requests.push(request.url);
          return new HttpResponse(null, { status: 202 });
        }),
      );
      await owner.completePublication(unchanged, unchanged.memory.versionId);

      const draft = await owner.startExecution("Draft a release note");
      const prepared = await owner.prepare(draft, [
        { path: "notes.md", content: "Not committed" },
      ]);
      await owner.completePublication(draft, prepared.versionId);

      const failed = await owner.startExecution("Save notes before exiting");
      const revision = await owner.prepare(failed, [
        { path: "notes.md", content: "Saved before failure" },
      ]);
      await accept(
        storage.storageCommit(prepareCommit(failed, revision)),
        [200],
      );
      const completion = await owner.completePublication(
        failed,
        revision.versionId,
        "Run failed after writing Memory",
      );
      expect(completion.body).toMatchObject({ status: "failed" });
      await flushApiTasksForTest();
      expect(requests).toStrictEqual([]);
    });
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
      await owner.webhooks.requestAgentComplete(
        {
          runId: first.run.runId,
          exitCode: 0,
          completion: {
            storageOutputs: [
              {
                name: "memory",
                version: prepared.versionId,
                missingRootPolicy: first.memory.missingRootPolicy,
              },
            ],
          },
        },
        first.headers,
        [200],
      );
      await flushApiTasksForTest();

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
      await flushApiTasksForTest();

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

test(
  "memory-publication-authorization-010 rejects a prepared Memory publication after its Run is cancelled",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await account();
    const filename = "release-policy.md";
    const publishedContent = "Ship after QA sign-off.";
    await owner.run(async () => {
      const initial = await owner.startExecution("Save the release policy");
      const publishedVersionId = await owner.publish(initial, [
        { path: filename, content: publishedContent },
      ]);

      const cancelled = await owner.startExecution("Draft an unapproved edit");
      const prepared = await owner.prepare(cancelled, [
        { path: filename, content: "Unapproved draft that must not publish." },
      ]);
      await owner.cancel(cancelled);

      const rejected = await accept(
        storage.storageCommit(prepareCommit(cancelled, prepared)),
        [404],
      );
      expect(rejected.body.error.code).toBe("NOT_FOUND");

      const current = await readPublished(initial);
      const expectedArchive = memoryArchive(filename, publishedContent);
      expect(current.body.archive).toMatchObject({
        versionId: publishedVersionId,
        archiveSize: expectedArchive.length,
      });
      if (!current.body.archive) {
        throw new Error("Expected the previously published Memory archive");
      }
      await expect(
        archiveContents(current.body.archive.archiveUrl),
      ).resolves.toStrictEqual(expectedArchive);
    });
  },
);

test(
  "memory-publication-authorization-002 offers the captured base and fresh HEAD only to the active Memory owner",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await account();
    const headFile = { path: "notes.md", content: "Fresh HEAD release note." };
    const mergedFile = {
      path: "notes.md",
      content: "Merged base and HEAD release note.",
    };

    await owner.run(async () => {
      const [headQueued, staleQueued] = await Promise.all([
        owner.enqueue("Publish fresh HEAD Memory"),
        owner.enqueue("Start stale candidate from initial base Memory"),
      ]);
      const [headRun, staleRun] = await Promise.all([
        owner.readExecution(headQueued),
        owner.readExecution(staleQueued),
      ]);
      const baseVersionId = staleRun.memory.versionId;
      expect(headRun.memory.versionId).toBe(baseVersionId);

      const headVersionId = await owner.publish(headRun, [headFile]);

      const mergedEntries = [
        storageTextFile(mergedFile.path, mergedFile.content),
      ];
      const prepared = await accept(
        storage.storagePrepare({
          headers: staleRun.headers,
          body: {
            runId: staleRun.run.runId,
            storageId: staleRun.memory.storageId,
            files: mergedEntries,
            includeMemoryMerge: true,
          },
        }),
        [200],
      );
      const merge = prepared.body.memoryMerge;
      if (!merge?.head.archiveUrl || !prepared.body.uploads) {
        throw new Error("Expected base and downloadable HEAD merge context");
      }
      expect(merge.base).toMatchObject({
        versionId: baseVersionId,
        empty: true,
      });
      expect(merge.head).toMatchObject({
        versionId: headVersionId,
        empty: false,
      });
      await expect(
        archiveContents(merge.head.archiveUrl),
      ).resolves.toStrictEqual(memoryFilesArchive([headFile]));

      const mergedArchive = memoryFilesArchive([mergedFile]);
      owner.objects.set(prepared.body.uploads.archive.key, mergedArchive);
      owner.objects.set(
        prepared.body.uploads.manifest.key,
        Buffer.from(
          JSON.stringify({
            version: 1,
            files: mergedEntries,
            createdAt: new Date(0).toISOString(),
          }),
        ),
      );
      await accept(
        storage.storageCommit({
          headers: staleRun.headers,
          body: {
            runId: staleRun.run.runId,
            storageId: staleRun.memory.storageId,
            parentVersionId: headVersionId,
            versionId: prepared.body.versionId,
            files: mergedEntries,
          },
        }),
        [200],
      );
      await owner.completePublication(staleRun, prepared.body.versionId);

      const [afterTerminal, published] = await Promise.all([
        accept(
          storage.storagePrepare({
            headers: staleRun.headers,
            body: {
              runId: staleRun.run.runId,
              storageId: staleRun.memory.storageId,
              files: mergedEntries,
              includeMemoryMerge: true,
            },
          }),
          [404],
        ),
        readPublished(staleRun),
      ]);
      expect(afterTerminal.body.error.code).toBe("NOT_FOUND");
      expect(published.body.archive).toMatchObject({
        versionId: prepared.body.versionId,
        archiveSize: mergedArchive.length,
      });
      if (!published.body.archive) {
        throw new Error("Expected merged published Memory archive");
      }
      await expect(
        archiveContents(published.body.archive.archiveUrl),
      ).resolves.toStrictEqual(mergedArchive);
    });
  },
);
