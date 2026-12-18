import { createHash, randomUUID } from "node:crypto";
import { GetObjectCommand, PutObjectCommand } from "@aws-sdk/client-s3";
import {
  runnerHomeBackupsContract,
  type HomeBackupRequest,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { HttpResponse, http } from "msw";
import { beforeEach, describe, expect, it } from "vitest";
import { apiTestS3PresignedUrl } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { runnerHomeBackupRoutes } from "../runner-home-backups";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createChatEventsFixture,
  requireOrgId,
  type EntitledChatActor,
} from "./helpers/chat-events-fixture";
import {
  installHomeBackupDeleteHttp,
  r2UserStoragesOrigin,
} from "./helpers/home-backup-storage-http";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const chat = createChatEventsFixture(context);
const runs = createRunsApi(context);

const backups = setupApp({ context, routes: runnerHomeBackupRoutes })(
  runnerHomeBackupsContract,
);

const sampleArchive = Buffer.from("compressed Home");

function archiveDescriptor(data: Buffer) {
  return {
    bytes: data.length,
    sha256: createHash("sha256").update(data).digest("hex"),
  };
}

function access(body: HomeBackupRequest, client = backups) {
  return client.access({
    body,
    headers: {
      authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
    },
  });
}

interface StoredBackup {
  readonly ETag: string;
  readonly Metadata: Record<string, string>;
  readonly ContentLength: number;
}

interface RecordedPut {
  readonly Key: string;
  readonly IfMatch?: string;
  readonly IfNoneMatch?: string;
  readonly Metadata: Record<string, string>;
}

function headResponse(object: {
  readonly ETag?: string;
  readonly Metadata?: Readonly<Record<string, string>>;
  readonly ContentLength?: number;
}): Response {
  const headers = new Headers({
    "last-modified": "Wed, 01 Jan 2020 00:00:00 GMT",
  });
  if (object.ContentLength !== undefined) {
    headers.set("content-length", String(object.ContentLength));
  }
  if (object.ETag !== undefined) {
    headers.set("etag", object.ETag);
  }
  for (const [name, value] of Object.entries(object.Metadata ?? {})) {
    headers.set(`x-amz-meta-${name}`, value);
  }
  return new HttpResponse(null, { status: 200, headers });
}

function homeStorage(key: string) {
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const origin = r2UserStoragesOrigin();
  const objectUrl = `${origin}/${key}`;
  const signedPuts = new Map<string, PutObjectCommand["input"]>();
  const downloads: GetObjectCommand["input"][] = [];
  const puts: RecordedPut[] = [];
  const deletedKeys: string[] = [];
  const headOverrides: (() => Response)[] = [];
  let stored: StoredBackup | undefined;

  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client, command, options) => {
      if (command instanceof PutObjectCommand && command.input.Key === key) {
        expect(command.input.Bucket).toBe(bucket);
        expect(command.input.ContentType).toBe("application/zstd");
        const condition = command.input.IfNoneMatch
          ? "if-none-match"
          : "if-match";
        expect(options).toMatchObject({
          expiresIn: 60,
          signableHeaders: new Set([
            "content-length",
            condition,
            "content-type",
          ]),
          unhoistableHeaders: new Set([
            "x-amz-meta-source-run-id",
            "x-amz-meta-backup-kind",
            "x-amz-checksum-sha256",
          ]),
        });
        const url = `https://r2.example.com/${randomUUID()}`;
        signedPuts.set(url, command.input);
        return Promise.resolve(url);
      }
      if (command instanceof GetObjectCommand && command.input.Key === key) {
        expect(options).toMatchObject({
          expiresIn: 60,
          signableHeaders: new Set(["if-match"]),
        });
        downloads.push(command.input);
      }
      return Promise.resolve(apiTestS3PresignedUrl(command));
    },
  );

  server.use(
    http.head(objectUrl, () => {
      const override = headOverrides.shift();
      if (override) {
        return override();
      }
      if (!stored) {
        return new HttpResponse(null, { status: 404 });
      }
      return headResponse(stored);
    }),
  );
  installHomeBackupDeleteHttp(context, {
    expectedKey: key,
    onDelete(keys) {
      deletedKeys.push(...keys);
      stored = undefined;
    },
  });

  return {
    puts,
    downloads,
    deletedKeys,
    current: () => {
      return stored;
    },
    overrideNextHead(build: () => Response) {
      headOverrides.push(build);
    },
    put(
      url: string,
      data: Buffer,
      headers: Record<string, string>,
    ): { readonly status: 200 | 412 } {
      const input = signedPuts.get(url);
      if (!input) {
        throw new Error("No signed PUT grant");
      }
      const digest = createHash("sha256").update(data).digest("base64");
      expect(input).toMatchObject({
        ContentLength: data.length,
        ChecksumSHA256: digest,
      });
      const metadata = input.Metadata ?? {};
      const expectedHeaders: Record<string, string> = {
        "content-type": "application/zstd",
        "content-length": String(data.length),
        "x-amz-checksum-sha256": digest,
        "x-amz-meta-source-run-id": metadata["source-run-id"] ?? "",
        "x-amz-meta-backup-kind": metadata["backup-kind"] ?? "",
        ...(input.IfNoneMatch
          ? { "if-none-match": input.IfNoneMatch }
          : { "if-match": input.IfMatch ?? "" }),
      };
      expect(headers).toStrictEqual(expectedHeaders);
      if (
        (input.IfNoneMatch === "*" && stored !== undefined) ||
        (input.IfMatch !== undefined && stored?.ETag !== input.IfMatch)
      ) {
        return { status: 412 };
      }
      const etag = `"${createHash("md5").update(data).digest("hex")}"`;
      stored = {
        ETag: etag,
        Metadata: { ...metadata },
        ContentLength: data.length,
      };
      puts.push({
        Key: key,
        ...(input.IfMatch ? { IfMatch: input.IfMatch } : {}),
        ...(input.IfNoneMatch ? { IfNoneMatch: input.IfNoneMatch } : {}),
        Metadata: { ...metadata },
      });
      return { status: 200 };
    },
  };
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

  const key = `home-backups/${orgId}/${actor.userId}/${threadId}.tar.zst`;
  const storage = homeStorage(key);
  const producer = {
    threadId,
    sourceRunId: runId,
    profile,
    runnerId,
    heartbeatGeneration,
  };
  const uploadRequest = {
    action: "upload" as const,
    kind: "full" as const,
    ...producer,
    ...archiveDescriptor(sampleArchive),
  };

  async function requestUpload(
    kind: "session" | "full" = "full",
    source = producer,
    data = Buffer.from(`${kind}:${source.sourceRunId}`),
  ) {
    const descriptor = archiveDescriptor(data);
    const grant = await accept(
      access({ action: "upload", ...source, kind, ...descriptor }),
      [200],
    );
    if (grant.body.action !== "upload") {
      throw new Error("Expected upload grant");
    }
    const { url, headers } = grant.body;
    return {
      key,
      url,
      headers,
      data,
      put() {
        return storage.put(url, data, headers);
      },
    };
  }

  async function startReader(source = producer) {
    await runs.registerDirectRunner(runnerGroup, {
      runnerIdentity: {
        runnerId: source.runnerId,
        heartbeatGeneration: source.heartbeatGeneration,
      },
      heartbeat: { snapshotSequence: 2, ingressServiceActive: false },
    });
    await runs.registerDirectRunner(runnerGroup);
    const next = await chat.sendChatRun(actor, {
      threadId,
      prompt: "Continue the workspace",
    });
    return readRequest(next.runId);
  }

  function readRequest(id: string) {
    const dispatch = runs.dispatchedRun(id);
    return {
      action: "read",
      runId: id,
      profile: dispatch.profile,
      runnerId: dispatch.runnerId,
      heartbeatGeneration: dispatch.heartbeatGeneration,
    } as const;
  }

  async function completeReader(id: string) {
    const {
      executionContext: next,
      runnerId: nextId,
      heartbeatGeneration: nextGeneration,
      profile: nextProfile,
    } = runs.dispatchedRun(id);
    await chat.webhooks.requestAgentComplete(
      { runId: id, exitCode: 0, completion: {} },
      { authorization: `Bearer ${next.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    return {
      ...producer,
      sourceRunId: id,
      runnerId: nextId,
      heartbeatGeneration: nextGeneration,
      profile: nextProfile,
    };
  }

  return {
    uploadRequest,
    producer,
    requestUpload,
    startReader,
    readRequest,
    completeReader,
    storage,
    sandboxToken,
    key,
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
    "authorizes only the assigned successor to read a completed Home without calling Clerk",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const clerkCallsBeforeUpload =
        context.mocks.clerk.organizations.getOrganizationMembershipList.mock
          .calls.length;
      const first = await home.requestUpload();
      expect(
        context.mocks.clerk.organizations.getOrganizationMembershipList.mock
          .calls,
      ).toHaveLength(clerkCallsBeforeUpload);
      expect(first.put().status).toBe(200);
      const read = await home.startReader();
      const clerkCallsBeforeRead =
        context.mocks.clerk.organizations.getOrganizationMembershipList.mock
          .calls.length;
      const result = await accept(access(read), [200]);
      expect(
        context.mocks.clerk.organizations.getOrganizationMembershipList.mock
          .calls,
      ).toHaveLength(clerkCallsBeforeRead);
      expect(result.headers.get("cache-control")).toBe("no-store");
      if (result.body.action !== "read") {
        throw new Error("Expected a download grant");
      }
      expect(home.storage.current()?.Metadata).toStrictEqual({
        "source-run-id": home.producer.sourceRunId,
        "backup-kind": "full",
      });
      expect(result.body.metadata).toStrictEqual({
        sourceRunId: home.producer.sourceRunId,
      });
      const ifMatch = home.storage.current()?.ETag;
      expect(ifMatch).toBeDefined();
      expect(result.body.headers).toStrictEqual({ "if-match": ifMatch });
      expect(home.storage.downloads).toMatchObject([
        { Key: first.key, IfMatch: ifMatch },
      ]);
      expect(new URL(result.body.url).searchParams.get("object")).toBe(
        `${env("R2_USER_STORAGES_BUCKET_NAME")}/${first.key}`,
      );
      await accept(access({ ...read, profile: "another-profile" }), [404]);
      await accept(
        access({ ...read, runnerId: home.producer.runnerId }),
        [404],
      );
      await accept(
        access({
          ...read,
          heartbeatGeneration: read.heartbeatGeneration + 1,
        }),
        [404],
      );
      await accept(access({ ...read, runId: randomUUID() }), [404]);
    },
  );

  it(
    "allows draining readers, denies stopping readers, and revokes reads on Run cancellation",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.requestUpload();
      expect(first.put().status).toBe(200);
      const read = await home.startReader();

      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: {
          runnerId: read.runnerId,
          heartbeatGeneration: read.heartbeatGeneration,
        },
        heartbeat: { snapshotSequence: 2, mode: "draining" },
      });
      await accept(access(read), [200]);

      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: {
          runnerId: read.runnerId,
          heartbeatGeneration: read.heartbeatGeneration,
        },
        heartbeat: { snapshotSequence: 3, mode: "stopping" },
      });
      await accept(access(read), [404]);

      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: {
          runnerId: read.runnerId,
          heartbeatGeneration: read.heartbeatGeneration,
        },
        heartbeat: { snapshotSequence: 4, mode: "running" },
      });
      await accept(access(read), [200]);
      await runs.requestCancelRun(entitled.actor, read.runId, [200]);
      await accept(access(read), [404]);
    },
  );

  it(
    "grants the previous Home across a framework switch without continuing the old CLI session",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const producer = runs.dispatchedRun(home.producer.sourceRunId);
      expect(producer.executionContext.cliAgentType).toBe("claude-code");
      const file = await home.requestUpload();
      expect(file.put().status).toBe(200);

      await chat.connectCodexSubscription(entitled.actor);
      await chat.chat.updateThreadModelSelection(
        entitled.actor,
        home.producer.threadId,
        "gpt-6-astra",
      );
      const read = await home.startReader();
      expect(runs.dispatchedRun(read.runId).executionContext).toMatchObject({
        cliAgentType: "codex",
        continueSession: false,
      });
      const result = await accept(access(read), [200]);
      expect(result.body).toMatchObject({
        action: "read",
        metadata: { sourceRunId: home.producer.sourceRunId },
      });
    },
  );

  it(
    "treats existing full backups as satisfying retries and session fallbacks, and allows upgrading session to full",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const sessionUpload = await home.requestUpload("session");
      expect(sessionUpload.put().status).toBe(200);
      expect(home.storage.puts.at(-1)?.IfNoneMatch).toBe("*");
      const sessionEtag = home.storage.current()?.ETag;

      // Retrying the same session backup returns exists without another PUT.
      const retrySession = await accept(
        access({ ...home.uploadRequest, kind: "session" }),
        [200],
      );
      expect(retrySession.body).toStrictEqual({ action: "exists" });

      // Upgrading from session to full pins the observed ETag via If-Match.
      const fullUpgrade = await home.requestUpload("full");
      expect(fullUpgrade.put().status).toBe(200);
      expect(home.storage.puts.at(-1)).toMatchObject({
        Key: home.key,
        IfMatch: sessionEtag,
        Metadata: {
          "source-run-id": home.producer.sourceRunId,
          "backup-kind": "full",
        },
      });

      // Full backup satisfies both full retries and emergency session fallbacks.
      const retryFull = await accept(access(home.uploadRequest), [200]);
      expect(retryFull.body).toStrictEqual({ action: "exists" });
      const fallbackSession = await accept(
        access({ ...home.uploadRequest, kind: "session" }),
        [200],
      );
      expect(fallbackSession.body).toStrictEqual({ action: "exists" });
      expect(home.storage.puts).toHaveLength(2);

      // Once a successor finishes, the old producer can no longer upload.
      const read = await home.startReader();
      await home.completeReader(read.runId);
      await accept(access(home.uploadRequest), [404]);
    },
  );

  it.each(["restart", "upgrade"] as const)(
    "allows same-host collection after %s even when the original process stopped heartbeating",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (transition) => {
      const home = await completedHome(entitled);
      const { producer } = home;
      const hostname = `runner-${producer.runnerId}.okou.app`;
      await withMockNowForTest(now() + 48 * 60 * 60 * 1000, async () => {
        await accept(access(home.uploadRequest), [404]);
        const elsewhere = await runs.registerDirectRunner(entitled.runnerGroup);
        await accept(access({ ...home.uploadRequest, ...elsewhere }), [404]);
        const replacement = await runs.registerDirectRunner(
          entitled.runnerGroup,
          {
            hostname,
            runnerIdentity: {
              runnerId:
                transition === "restart" ? producer.runnerId : randomUUID(),
              heartbeatGeneration:
                transition === "restart"
                  ? producer.heartbeatGeneration + 1
                  : producer.heartbeatGeneration,
            },
            // A cold Home can be outside the bounded heartbeat inventory.
            heartbeat: { heldHomeStates: [], admittableProfiles: [] },
          },
        );
        await accept(access(home.uploadRequest), [404]);
        const file = await home.requestUpload("full", {
          ...producer,
          ...replacement,
        });
        expect(file.put().status).toBe(200);
        expect(home.storage.current()?.Metadata["source-run-id"]).toBe(
          producer.sourceRunId,
        );
      });
    },
  );

  it(
    "checks collector host, group and mode, allowing draining runners to back up on foreground pressure",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const hostname = `runner-${home.producer.runnerId}.okou.app`;
      const otherGroup = await runs.registerDirectRunner("vm0/another-group", {
        hostname,
      });
      await accept(access({ ...home.uploadRequest, ...otherGroup }), [404]);
      const collector = await runs.registerDirectRunner(entitled.runnerGroup, {
        hostname,
      });
      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname,
        heartbeat: { snapshotSequence: 2, mode: "draining" },
      });
      const drainingGrant = await home.requestUpload("full", {
        ...home.producer,
        ...collector,
      });
      expect(drainingGrant.headers["if-none-match"]).toBe("*");

      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname,
        heartbeat: { snapshotSequence: 3, mode: "stopping" },
      });
      await accept(access({ ...home.uploadRequest, ...collector }), [404]);

      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname: "other-host.okou.app",
        heartbeat: { snapshotSequence: 4, mode: "running" },
      });
      await accept(access({ ...home.uploadRequest, ...collector }), [404]);
      expect(home.storage.current()).toBeUndefined();
    },
  );

  it(
    "rejects sandbox tokens, invalid inputs, unregistered runners and oversized archives",
    {
      timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const { uploadRequest } = home;
      const sandbox = await accept(
        backups.access({
          headers: { authorization: `Bearer ${home.sandboxToken}` },
          body: uploadRequest,
        }),
        [401],
      );
      expect(sandbox.body.error.code).toBe("UNAUTHORIZED");
      await accept(access({ ...uploadRequest, runnerId: randomUUID() }), [404]);
      await accept(
        access({
          ...uploadRequest,
          heartbeatGeneration: uploadRequest.heartbeatGeneration + 1,
        }),
        [404],
      );
      await accept(
        access({ ...uploadRequest, profile: "another-profile" }),
        [404],
      );
      const maxBytes = 5115 * 1024 ** 2;
      const maxGrant = await accept(
        access({ ...uploadRequest, bytes: maxBytes }),
        [200],
      );
      expect(maxGrant.body).toMatchObject({
        action: "upload",
        headers: { "content-length": String(maxBytes) },
      });
      await accept(access({ ...uploadRequest, bytes: maxBytes + 1 }), [400]);
    },
  );

  it(
    "the third Run can read the replacement only after its predecessor writes via If-Match and stale PUTs fail with 412",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.requestUpload();
      const racingFirst = await home.requestUpload(
        "full",
        home.producer,
        Buffer.from("racing first"),
      );
      expect(first.put().status).toBe(200);
      expect(racingFirst.put().status).toBe(412);

      const read = await home.startReader();
      await accept(access(read), [200]);
      const previous = home.storage.downloads[0]?.IfMatch;
      const producer = await home.completeReader(read.runId);
      const second = await home.requestUpload("session", producer);

      const third = await home.startReader(producer);
      await accept(access(third), [404]);
      expect(home.storage.downloads).toHaveLength(1);
      expect(home.storage.current()?.ETag).toBe(previous);

      expect(second.put().status).toBe(200);
      expect(home.storage.puts).toMatchObject([
        { Key: home.key, IfNoneMatch: "*" },
        { Key: home.key, IfMatch: previous },
      ]);
      expect(home.storage.current()?.ETag).not.toBe(previous);

      const restored = await accept(access(third), [200]);
      expect(restored.body).toMatchObject({
        metadata: { sourceRunId: read.runId },
        headers: { "if-match": home.storage.current()?.ETag },
      });
      // Replaying the earlier grant cannot overwrite the newer backup.
      expect(first.put().status).toBe(412);
      expect(home.storage.deletedKeys).toStrictEqual([]);
    },
  );

  it(
    "treats corrupt metadata, missing ETag, lifecycle removal and Thread deletion as misses",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.requestUpload("session");
      const read = await home.startReader();
      await accept(access(read), [404]);
      expect(file.put().status).toBe(200);
      await accept(access(read), [200]);

      const head = home.storage.current();
      home.storage.overrideNextHead(() => {
        return headResponse({ ...head, Metadata: {} });
      });
      await accept(access(read), [404]);
      home.storage.overrideNextHead(() => {
        return headResponse({
          ...head,
          Metadata: { ...head?.Metadata, "backup-kind": "unknown" },
        });
      });
      await accept(access(read), [404]);
      home.storage.overrideNextHead(() => {
        return headResponse({
          ...head,
          Metadata: { ...head?.Metadata, "backup-kind": "unknown" },
        });
      });
      const repairGrant = await accept(
        access({ ...home.uploadRequest, kind: "session" }),
        [200],
      );
      expect(repairGrant.body).toMatchObject({
        action: "upload",
        headers: { "if-match": head?.ETag },
      });
      home.storage.overrideNextHead(() => {
        return headResponse({
          ...head,
          Metadata: { ...head?.Metadata, "source-run-id": randomUUID() },
        });
      });
      await accept(access(read), [404]);
      home.storage.overrideNextHead(() => {
        return headResponse({ ...head, ETag: undefined });
      });
      await accept(access(read), [404]);
      home.storage.overrideNextHead(() => {
        return headResponse({ ...head, ETag: "" });
      });
      await accept(access(read), [404]);
      home.storage.overrideNextHead(() => {
        return headResponse({ ...head, ETag: "" });
      });
      await accept(access({ ...home.uploadRequest, kind: "session" }), [404]);
      home.storage.overrideNextHead(() => {
        return new HttpResponse(null, { status: 404 });
      });
      await accept(access(read), [404]);

      await home.remove();
      await accept(access(read), [404]);
      await accept(access(home.uploadRequest), [404]);
      expect(home.storage.downloads).toHaveLength(1);
      expect(home.storage.deletedKeys).toStrictEqual([home.key]);
      expect(home.storage.current()).toBeUndefined();
    },
  );

  it(
    "a recreated Thread cannot read a late backup and replaces it via If-Match",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const late = await home.requestUpload();
      await home.remove();
      // A previously issued 60s PUT can still finish after deletion; Scheme C
      // accepts this residual object and relies on read checks + R2 lifecycle.
      expect(late.put().status).toBe(200);
      const stale = home.storage.current();
      expect(stale?.Metadata["source-run-id"]).toBe(home.producer.sourceRunId);

      const { threadId, runId } = await chat.sendChatRun(entitled.actor, {
        clientThreadId: home.producer.threadId,
        prompt: "Start a new workspace",
      });
      expect(threadId).toBe(home.producer.threadId);
      const firstRead = home.readRequest(runId);
      await accept(access(firstRead), [404]);

      const producer = await home.completeReader(runId);
      const replacement = await home.requestUpload("full", producer);
      const read = await home.startReader(producer);
      await accept(access(read), [404]);
      expect(home.storage.downloads).toHaveLength(0);

      expect(replacement.put().status).toBe(200);
      expect(home.storage.puts.at(-1)?.IfMatch).toBe(stale?.ETag);
      const restored = await accept(access(read), [200]);
      expect(restored.body).toMatchObject({ metadata: { sourceRunId: runId } });
    },
  );

  it("completes Thread deletion and settles background cleanup when R2 purge reports an error", async () => {
    const orgId = requireOrgId(entitled.actor);
    const created = await chat.chat.createThread(entitled.actor, {
      title: "Delete despite R2 error",
    });
    const expectedKey = `home-backups/${orgId}/${entitled.actor.userId}/${created.id}.tar.zst`;
    const deleteBodies: string[] = [];
    context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
    server.use(
      http.post(`${r2UserStoragesOrigin()}/`, async ({ request }) => {
        if (!new URL(request.url).searchParams.has("delete")) {
          return;
        }
        const body = await request.text();
        deleteBodies.push(body);
        return HttpResponse.xml(
          `<DeleteResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><Error><Key>${expectedKey}</Key><Code>InternalError</Code><Message>R2 unavailable</Message></Error></DeleteResult>`,
        );
      }),
    );

    await chat.chat.deleteThread(entitled.actor, created.id);
    await flushWaitUntilForTest();
    expect(deleteBodies).toHaveLength(1);
    expect(deleteBodies[0]).toContain(expectedKey);
  });
});
