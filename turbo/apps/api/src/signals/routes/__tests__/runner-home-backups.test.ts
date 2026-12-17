import { createHash, randomUUID } from "node:crypto";
import {
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import {
  runnerHomeBackupsContract,
  type HomeBackupRequest,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { beforeEach, describe, expect, it } from "vitest";
import { apiTestS3PresignedUrl } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { runnerHomeBackupRoutes } from "../runner-home-backups";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createChatEventsFixture,
  requireOrgId,
  type EntitledChatActor,
} from "./helpers/chat-events-fixture";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const chat = createChatEventsFixture(context);
const runs = createRunsApi(context);

const backups = setupApp({ context, routes: runnerHomeBackupRoutes })(
  runnerHomeBackupsContract,
);

const bytes = Buffer.from("compressed Home");
const archive = {
  kind: "full",
  layoutVersion: 1,
  framework: "claude-code",
  sessionIdentitySha256: "a".repeat(64),
  compressedBytes: bytes.length,
  compressedSha256: createHash("sha256").update(bytes).digest("hex"),
  uncompressedBytes: 128,
  uncompressedSha256: "b".repeat(64),
} as const;

function access(body: HomeBackupRequest) {
  return backups.access({
    body,
    headers: {
      authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
    },
  });
}

function revokeDuringStorageRequest() {
  const storage = context.mocks.s3.send.getMockImplementation()!;
  context.mocks.s3.send.mockImplementationOnce(async (command) => {
    const response = await storage(command);
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValueOnce(
      { data: [] },
    );
    return response;
  });
}

async function completedHome(entitled: EntitledChatActor) {
  const { actor, runnerGroup } = entitled;
  const orgId = requireOrgId(actor);
  const owner = publicRunOwner(context, actor);
  const { runId, threadId } = await chat.sendChatRun(actor, {
    prompt: "Prepare a workspace",
  });
  const { runnerId, heartbeatGeneration, profile, executionContext } =
    runs.dispatchedRun(runId);
  const { sandboxToken } = executionContext;
  owner.rememberExecution(runId, sandboxToken);
  await chat.webhooks.requestAgentComplete(
    { runId, exitCode: 0, completion: {} },
    { authorization: `Bearer ${sandboxToken}` },
    [200],
  );
  await flushWaitUntilForTest();

  const storage = chat.chatCallbacks.acceptChatObjectStorage();
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const prefix = `home-backups/v1/${orgId}/${actor.userId}/${threadId}/${runId}/`;
  const generation = {
    threadId,
    sourceRunId: runId,
    profile,
    reuseKey: `thread:${threadId}`,
  };
  const producer = { ...generation, runnerId, heartbeatGeneration };
  const prepare = { action: "prepare", ...producer, archive } as const;
  const ownerIds = { userId: actor.userId, orgId };
  const signed = new Map<string, PutObjectCommand["input"]>();
  context.mocks.s3.getSignedUrl.mockImplementation((_client, command) => {
    if (
      command instanceof PutObjectCommand &&
      command.input.Key?.startsWith(prefix)
    ) {
      const url = `https://r2.example.com/${randomUUID()}`;
      signed.set(url, command.input);
      return Promise.resolve(url);
    }
    return Promise.resolve(apiTestS3PresignedUrl(command));
  });

  async function upload(kind: "session" | "full" = "full") {
    const descriptor = { ...archive, kind };
    const grant = await accept(
      access({ ...prepare, archive: descriptor }),
      [200],
    );
    if (grant.body.action !== "prepare") {
      throw new Error("Expected an upload grant");
    }
    const { attemptId, url, headers } = grant.body;
    const key = `${prefix}${attemptId}.tar.zst`;
    const put = signed.get(url);
    expect(put).toMatchObject({
      Key: key,
      Bucket: bucket,
      ContentLength: bytes.length,
      IfNoneMatch: "*",
      ChecksumSHA256: createHash("sha256").update(bytes).digest("base64"),
      Metadata: { "home-backup": headers["x-amz-meta-home-backup"] },
    });
    return {
      key,
      commit: {
        action: "commit",
        ...producer,
        attemptId,
        archive: descriptor,
      } as const,
      finish() {
        storage.addObject({
          key,
          bucket,
          body: bytes,
          size: bytes.length,
          metadata: put?.Metadata,
          lastModified: new Date("2020-01-01T00:00:00Z"),
        });
      },
    };
  }

  async function startReader() {
    await runs.registerDirectRunner(runnerGroup, {
      runnerIdentity: { runnerId, heartbeatGeneration },
      heartbeat: { snapshotSequence: 2, ingressServiceActive: false },
    });
    const reader = await runs.registerDirectRunner(runnerGroup);
    const next = await chat.sendChatRun(actor, {
      threadId,
      prompt: "Continue the workspace",
    });
    const execution = await owner.executionInput(next.runId);
    return {
      action: "read",
      ...generation,
      ...ownerIds,
      ...reader,
      runId: execution.runId,
      framework: archive.framework,
    } as const;
  }

  async function completeReader(id: string) {
    const { executionContext: next } = runs.dispatchedRun(id);
    await chat.webhooks.requestAgentComplete(
      { runId: id, exitCode: 0, completion: {} },
      { authorization: `Bearer ${next.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
  }

  return {
    prepare,
    upload,
    startReader,
    completeReader,
    storage,
    sandboxToken,
    prefix,
    async remove() {
      await chat.chat.deleteThread(actor, threadId);
      await flushWaitUntilForTest();
    },
  };
}

describe("Runner Home backups", () => {
  let entitled: EntitledChatActor;
  beforeEach(async () => {
    entitled = await chat.entitledChatActor();
  });

  it(
    "authorizes only the assigned successor to read a completed Home",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.upload();
      first.finish();
      await accept(access(first.commit), [200]);
      const read = await home.startReader();
      const result = await accept(access(read), [200]);
      expect(result.headers.get("cache-control")).toBe("no-store");
      if (result.body.action !== "read") {
        throw new Error("Expected a download grant");
      }
      expect(result.body.manifest).toMatchObject({
        version: 1,
        archive,
        attemptId: first.commit.attemptId,
      });
      expect(new URL(result.body.url).searchParams.get("object")).toBe(
        `${env("R2_USER_STORAGES_BUCKET_NAME")}/${first.key}`,
      );
      await accept(access({ ...read, userId: "user_other" }), [404]);
      await accept(access({ ...read, orgId: "org_other" }), [404]);
      await accept(access({ ...read, runnerId: home.prepare.runnerId }), [404]);
      await accept(access({ ...read, sourceRunId: randomUUID() }), [404]);
      await accept(access({ ...read, runId: randomUUID() }), [404]);
      context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValueOnce(
        { data: [] },
      );
      await accept(access(read), [404]);
    },
  );

  it(
    "commits only the verified attempt and permits retries until the next generation",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.upload();
      await accept(access(first.commit), [404]);
      first.finish();
      await accept(
        access({ ...first.commit, archive: { ...archive, kind: "session" } }),
        [404],
      );
      await accept(access(first.commit), [200]);
      await accept(access(first.commit), [200]);
      const competing = await home.upload("session");
      competing.finish();
      await accept(access(competing.commit), [409]);
      const read = await home.startReader();
      const winner = await accept(access(read), [200]);
      expect(winner.body).toMatchObject({
        action: "read",
        manifest: { attemptId: first.commit.attemptId },
      });
      await home.completeReader(read.runId);
      await accept(access(first.commit), [404]);
      await accept(access(home.prepare), [404]);
    },
  );

  it(
    "leaves the generation available if membership is revoked while verifying the upload",
    {
      timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.upload();
      first.finish();
      revokeDuringStorageRequest();
      await accept(access(first.commit), [404]);

      const next = await home.upload();
      next.finish();
      const committed = await accept(access(next.commit), [200]);
      expect(committed.body).toMatchObject({
        attemptId: next.commit.attemptId,
      });
    },
  );

  it(
    "withholds the download grant if membership is revoked during the manifest read",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      file.finish();
      await accept(access(file.commit), [200]);
      const read = await home.startReader();
      revokeDuringStorageRequest();
      const denied = await accept(access(read), [404]);
      expect(denied.body.error.code).toBe("NOT_FOUND");
      await accept(access(read), [200]);
    },
  );

  it(
    "rejects a sandbox, a different process, invalid locality and a revoked producer",
    {
      timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const { prepare } = home;
      const sandbox = await accept(
        backups.access({
          headers: { authorization: `Bearer ${home.sandboxToken}` },
          body: prepare,
        }),
        [401],
      );
      expect(sandbox.body.error.code).toBe("UNAUTHORIZED");
      await accept(access({ ...prepare, runnerId: randomUUID() }), [404]);
      await accept(
        access({
          ...prepare,
          heartbeatGeneration: prepare.heartbeatGeneration + 1,
        }),
        [404],
      );
      await accept(access({ ...prepare, profile: "another-profile" }), [404]);
      await accept(
        access({ ...prepare, reuseKey: `thread:${randomUUID()}` }),
        [404],
      );
      const file = await home.upload();
      file.finish();
      context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
        { data: [] },
      );
      await accept(access(file.commit), [404]);
      await accept(access(prepare), [404]);
    },
  );

  it(
    "treats an absent manifest, corrupt data and lifecycle removal as misses",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload("session");
      file.finish();
      const read = await home.startReader();
      await accept(access(read), [404]);
      await accept(access(file.commit), [200]);
      await accept(access(read), [200]);
      const storage = context.mocks.s3.send.getMockImplementation()!;
      context.mocks.s3.send.mockImplementationOnce((command) => {
        expect(command).toBeInstanceOf(GetObjectCommand);
        return Promise.resolve({
          ContentLength: 1,
          Body: {
            async *[Symbol.asyncIterator]() {
              yield Buffer.from("{");
            },
          },
        });
      });
      await accept(access(read), [404]);
      let removed = false;
      context.mocks.s3.send.mockImplementation(async (command) => {
        if (
          command instanceof HeadObjectCommand &&
          command.input.Key === file.key
        ) {
          if (removed) {
            throw Object.assign(new Error("Removed by lifecycle"), {
              name: "NotFound",
            });
          }
          const head = await storage(command);
          if (!head || typeof head !== "object") {
            throw new Error("Expected the stored object");
          }
          return { ...head, ETag: '"changed"' };
        }
        return storage(command);
      });
      await accept(access(read), [404]);
      removed = true;
      await accept(access(read), [404]);
      await home.remove();
      await accept(access(read), [404]);
      expect(home.storage.deletedKeys).toContain(file.key);
    },
  );

  it(
    "deletion wins over manifest publication and a late upload cannot be committed",
    {
      timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      const late = await home.upload();
      file.finish();
      const storage = context.mocks.s3.send.getMockImplementation()!;
      const started = createDeferredPromise<void>(context.signal);
      const resume = createDeferredPromise<void>(context.signal);
      const manifest = `${home.prefix}manifest.json`;
      context.mocks.s3.send.mockImplementation(async (command) => {
        if (
          command instanceof PutObjectCommand &&
          command.input.Key === manifest
        ) {
          started.resolve();
          await resume.promise;
        }
        return storage(command);
      });
      const pending = access(file.commit);
      await started.promise;
      await home.remove().finally(() => {
        resume.resolve();
      });
      await accept(pending, [404]);
      expect(home.storage.deletedKeys).toStrictEqual(
        expect.arrayContaining([file.key, manifest]),
      );
      late.finish();
      await accept(access(late.commit), [404]);
      await accept(access(home.prepare), [404]);
    },
  );
});
