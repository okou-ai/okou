import { createHash, randomUUID } from "node:crypto";
import { GetObjectCommand, PutObjectCommand } from "@aws-sdk/client-s3";
import {
  runnerSessionBackupsContract,
  type SessionBackupRequest,
} from "@okouai/api-contracts/contracts/runner-session-backups";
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
import { createDeferredPromise } from "../../utils";
import { runnerSessionBackupRoutes } from "../runner-session-backups";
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

const backups = setupApp({ context, routes: runnerSessionBackupRoutes })(
  runnerSessionBackupsContract,
);

const sampleArchive = Buffer.from("compressed Session");

function archiveDescriptor(data: Buffer) {
  return {
    bytes: data.length,
    sha256: createHash("sha256").update(data).digest("hex"),
  };
}

function access(body: SessionBackupRequest, client = backups) {
  return client.access({
    body,
    headers: {
      authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
    },
  });
}

async function expectDownload(
  response: Response,
  sourceRunId: string,
  data: Buffer,
) {
  expect(response.status).toBe(200);
  expect(response.headers.get("x-amz-meta-source-run-id")).toBe(sourceRunId);
  expect(Buffer.from(await response.arrayBuffer())).toStrictEqual(data);
}

interface StoredBackup {
  readonly Body: Buffer;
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

function objectResponse(
  object: {
    readonly ETag?: string;
    readonly Metadata?: Readonly<Record<string, string>>;
    readonly ContentLength?: number;
  },
  body: Buffer | null = null,
): Response {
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
  return new HttpResponse(body, { status: 200, headers });
}

function sessionStorage(key: string) {
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const origin = `https://${bucket}.${env("R2_ACCOUNT_ID")}.r2.cloudflarestorage.com`;
  const objectUrl = `${origin}/${key}`;
  const signedPuts = new Map<string, PutObjectCommand["input"]>();
  const signedGets = new Map<string, GetObjectCommand["input"]>();
  const puts: RecordedPut[] = [];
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
            "x-amz-checksum-sha256",
          ]),
        });
        const url = `https://r2.example.com/${randomUUID()}`;
        signedPuts.set(url, command.input);
        return Promise.resolve(url);
      }
      if (command instanceof GetObjectCommand && command.input.Key === key) {
        expect(command.input.Bucket).toBe(bucket);
        expect(options).toMatchObject({
          expiresIn: 60,
          signableHeaders: new Set(["if-match"]),
        });
        const url = `${objectUrl}?sig=${randomUUID()}`;
        signedGets.set(url, command.input);
        return Promise.resolve(url);
      }
      return Promise.resolve(apiTestS3PresignedUrl(command));
    },
  );

  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  server.use(
    http.head(objectUrl, () => {
      const override = headOverrides.shift();
      if (override) {
        return override();
      }
      if (!stored) {
        return new HttpResponse(null, { status: 404 });
      }
      return objectResponse(stored);
    }),
    http.get(objectUrl, ({ request }) => {
      const pinned = signedGets.get(request.url)?.IfMatch;
      if (!pinned || request.headers.get("if-match") !== pinned) {
        return new HttpResponse(null, { status: 403 });
      }
      if (!stored) {
        return new HttpResponse(null, { status: 404 });
      }
      if (stored.ETag !== pinned) {
        return new HttpResponse(null, { status: 412 });
      }
      return objectResponse(stored, stored.Body);
    }),
  );

  return {
    puts,
    signedGets,
    current: () => {
      return stored;
    },
    objectUrl,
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
        Body: data,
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

async function completedSession(entitled: EntitledChatActor) {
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

  const key = `session-backups/${orgId}/${actor.userId}/${threadId}.tar.zst`;
  const storage = sessionStorage(key);
  const producer = {
    threadId,
    sourceRunId: runId,
    profile,
    runnerId,
    heartbeatGeneration,
  };
  const uploadRequest = {
    action: "upload" as const,
    ...producer,
    ...archiveDescriptor(sampleArchive),
  };

  async function requestUpload(
    source = producer,
    data = Buffer.from(`session:${source.sourceRunId}`),
  ) {
    const descriptor = archiveDescriptor(data);
    const grant = await accept(
      access({ action: "upload", ...source, ...descriptor }),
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
    },
  };
}

describe("Runner Session backups", () => {
  let entitled: EntitledChatActor;
  beforeEach(async () => {
    entitled = await chat.entitledChatActor();
  });

  it(
    "authorizes only the assigned successor to read a completed Session backup without calling Clerk",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const session = await completedSession(entitled);
      const clerkCallsBeforeUpload =
        context.mocks.clerk.organizations.getOrganizationMembershipList.mock
          .calls.length;
      const first = await session.requestUpload();
      expect(
        context.mocks.clerk.organizations.getOrganizationMembershipList.mock
          .calls,
      ).toHaveLength(clerkCallsBeforeUpload);
      expect(first.put().status).toBe(200);
      const read = await session.startReader();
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
      expect(session.storage.current()?.Metadata).toStrictEqual({
        "source-run-id": session.producer.sourceRunId,
      });
      expect(result.body.metadata).toStrictEqual({
        sourceRunId: session.producer.sourceRunId,
      });
      const ifMatch = session.storage.current()?.ETag;
      expect(ifMatch).toBeDefined();
      expect(result.body.headers).toStrictEqual({ "if-match": ifMatch });
      expect(session.storage.signedGets.size).toBe(1);
      expect(session.storage.signedGets.get(result.body.url)).toMatchObject({
        Bucket: env("R2_USER_STORAGES_BUCKET_NAME"),
        Key: first.key,
        IfMatch: ifMatch,
      });
      await accept(access({ ...read, profile: "another-profile" }), [404]);
      await accept(
        access({ ...read, runnerId: session.producer.runnerId }),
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
      const session = await completedSession(entitled);
      const first = await session.requestUpload();
      expect(first.put().status).toBe(200);
      const read = await session.startReader();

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
    "returns exists on idempotent retry for the same source Run and denies uploads after a successor completes",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const session = await completedSession(entitled);
      const firstUpload = await session.requestUpload();
      expect(firstUpload.put().status).toBe(200);
      expect(session.storage.puts.at(-1)).toMatchObject({
        Key: session.key,
        IfNoneMatch: "*",
        Metadata: {
          "source-run-id": session.producer.sourceRunId,
        },
      });

      // Retrying the same source Run returns exists without another PUT.
      const retry = await accept(access(session.uploadRequest), [200]);
      expect(retry.body).toStrictEqual({ action: "exists" });
      expect(session.storage.puts).toHaveLength(1);

      // Once a successor finishes, the old producer can no longer upload.
      const read = await session.startReader();
      await session.completeReader(read.runId);
      const superseded = await accept(access(session.uploadRequest), [404]);
      expect(superseded.body.error.code).toBe("SESSION_BACKUP_OBSOLETE");
    },
  );

  it.each(["restart", "upgrade"] as const)(
    "allows same-host collection after %s even when the original process stopped heartbeating",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (transition) => {
      const session = await completedSession(entitled);
      const { producer } = session;
      const hostname = `runner-${producer.runnerId}.okou.app`;
      await withMockNowForTest(now() + 48 * 60 * 60 * 1000, async () => {
        await accept(access(session.uploadRequest), [404]);
        const elsewhere = await runs.registerDirectRunner(entitled.runnerGroup);
        await accept(access({ ...session.uploadRequest, ...elsewhere }), [404]);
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
        await accept(access(session.uploadRequest), [404]);
        const file = await session.requestUpload({
          ...producer,
          ...replacement,
        });
        expect(file.put().status).toBe(200);
        expect(session.storage.current()?.Metadata["source-run-id"]).toBe(
          producer.sourceRunId,
        );
      });
    },
  );

  it(
    "checks collector host, group and mode, allowing draining runners to back up on foreground pressure",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await completedSession(entitled);
      const hostname = `runner-${session.producer.runnerId}.okou.app`;
      const otherGroup = await runs.registerDirectRunner("vm0/another-group", {
        hostname,
      });
      const wrongGroup = await accept(
        access({ ...session.uploadRequest, ...otherGroup }),
        [404],
      );
      expect(wrongGroup.body.error.code).toBe("NOT_FOUND");
      const collector = await runs.registerDirectRunner(entitled.runnerGroup, {
        hostname,
      });
      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname,
        heartbeat: { snapshotSequence: 2, mode: "draining" },
      });
      const drainingGrant = await session.requestUpload({
        ...session.producer,
        ...collector,
      });
      expect(drainingGrant.headers["if-none-match"]).toBe("*");

      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname,
        heartbeat: { snapshotSequence: 3, mode: "stopping" },
      });
      await accept(access({ ...session.uploadRequest, ...collector }), [404]);

      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname: "other-host.okou.app",
        heartbeat: { snapshotSequence: 4, mode: "running" },
      });
      await accept(access({ ...session.uploadRequest, ...collector }), [404]);
      expect(session.storage.current()).toBeUndefined();
    },
  );

  it(
    "rejects sandbox tokens, invalid inputs, unregistered runners and oversized archives",
    {
      timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const session = await completedSession(entitled);
      const { uploadRequest } = session;
      const sandbox = await accept(
        backups.access({
          headers: { authorization: `Bearer ${session.sandboxToken}` },
          body: uploadRequest,
        }),
        [401],
      );
      expect(sandbox.body.error.code).toBe("UNAUTHORIZED");
      const unknown = await accept(
        access({ ...uploadRequest, runnerId: randomUUID() }),
        [404],
      );
      expect(unknown.body.error.code).toBe("NOT_FOUND");
      await accept(
        access({
          ...uploadRequest,
          heartbeatGeneration: uploadRequest.heartbeatGeneration + 1,
        }),
        [404],
      );
      const wrongProfile = await accept(
        access({ ...uploadRequest, profile: "another-profile" }),
        [404],
      );
      expect(wrongProfile.body.error.code).toBe("NOT_FOUND");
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
    "rejects an old upload if the successor publishes during the storage lookup",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await completedSession(entitled);
      const read = await session.startReader();
      const lookup = createDeferredPromise<void>(context.signal);
      const resume = createDeferredPromise<void>(context.signal);
      // Hold only the first HEAD, then let the storage handler read the latest object.
      server.use(
        http.head(
          session.storage.objectUrl,
          async () => {
            lookup.resolve();
            await resume.promise;
          },
          { once: true },
        ),
      );

      const pending = access(session.uploadRequest);
      await lookup.promise;
      const next = await session.completeReader(read.runId);
      const upload = await session.requestUpload(next);
      expect(upload.put().status).toBe(200);
      resume.resolve();
      const superseded = await accept(pending, [404]);
      expect(superseded.body.error.code).toBe("SESSION_BACKUP_OBSOLETE");
    },
  );

  it(
    "the third Run can read the replacement only after its predecessor writes via If-Match and stale PUTs fail with 412",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await completedSession(entitled);
      const first = await session.requestUpload();
      const racingFirst = await session.requestUpload(
        session.producer,
        Buffer.from("racing first"),
      );
      expect(first.put().status).toBe(200);

      const read = await session.startReader();
      const grant = await accept(access(read), [200]);
      if (grant.body.action !== "read") {
        throw new Error("Expected a download grant");
      }
      // An outstanding conditional PUT does not hide the committed key.
      const { url, headers } = grant.body;
      const original = await fetch(url, { headers });
      await expectDownload(original, session.producer.sourceRunId, first.data);
      const previous = original.headers.get("etag");
      expect(headers).toStrictEqual({ "if-match": previous });
      expect(racingFirst.put().status).toBe(412);

      const producer = await session.completeReader(read.runId);
      const second = await session.requestUpload(producer);

      const third = await session.startReader(producer);
      await accept(access(third), [404]);
      expect(session.storage.signedGets.size).toBe(1);
      expect(session.storage.current()?.ETag).toBe(previous);

      expect(second.put().status).toBe(200);
      expect(session.storage.puts).toMatchObject([
        { Key: session.key, IfNoneMatch: "*" },
        { Key: session.key, IfMatch: previous },
      ]);
      expect(session.storage.current()?.ETag).not.toBe(previous);
      const stale = await fetch(url, { headers });
      expect(stale.status).toBe(412);

      const restored = await accept(access(third), [200]);
      if (restored.body.action !== "read") {
        throw new Error("Expected a download grant");
      }
      expect(restored.body).toMatchObject({
        metadata: { sourceRunId: read.runId },
        headers: { "if-match": session.storage.current()?.ETag },
      });
      const replacement = await fetch(restored.body.url, {
        headers: restored.body.headers,
      });
      await expectDownload(replacement, read.runId, second.data);

      // Replaying the earlier grant cannot overwrite the newer backup.
      expect(first.put().status).toBe(412);
    },
  );

  it(
    "treats corrupt metadata, missing ETag, lifecycle removal and Thread deletion as misses",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await completedSession(entitled);
      const file = await session.requestUpload();
      const read = await session.startReader();
      await accept(access(read), [404]);
      expect(file.put().status).toBe(200);
      await accept(access(read), [200]);

      const head = session.storage.current();
      session.storage.overrideNextHead(() => {
        return objectResponse({ ...head, Metadata: {} });
      });
      await accept(access(read), [404]);
      session.storage.overrideNextHead(() => {
        return objectResponse({ ...head, Metadata: {} });
      });
      const repairGrant = await accept(access(session.uploadRequest), [200]);
      expect(repairGrant.body).toMatchObject({
        action: "upload",
        headers: { "if-match": head?.ETag },
      });
      session.storage.overrideNextHead(() => {
        return objectResponse({
          ...head,
          Metadata: { ...head?.Metadata, "source-run-id": randomUUID() },
        });
      });
      await accept(access(read), [404]);
      session.storage.overrideNextHead(() => {
        return objectResponse({ ...head, ETag: undefined });
      });
      await accept(access(read), [404]);
      session.storage.overrideNextHead(() => {
        return objectResponse({ ...head, ETag: "" });
      });
      await accept(access(read), [404]);
      session.storage.overrideNextHead(() => {
        return objectResponse({ ...head, ETag: "" });
      });
      const unusable = await accept(access(session.uploadRequest), [404]);
      expect(unusable.body.error.code).toBe("NOT_FOUND");
      session.storage.overrideNextHead(() => {
        return new HttpResponse(null, { status: 404 });
      });
      await accept(access(read), [404]);

      await session.remove();
      const unavailable = await accept(access(read), [404]);
      expect(unavailable.body.error.code).toBe("NOT_FOUND");
      const deleted = await accept(access(session.uploadRequest), [404]);
      expect(deleted.body.error.code).toBe("SESSION_BACKUP_OBSOLETE");
      const unverified = await accept(
        access({ ...session.uploadRequest, runnerId: randomUUID() }),
        [404],
      );
      expect(unverified.body.error.code).toBe("NOT_FOUND");
      expect(session.storage.signedGets.size).toBe(1);
      // Thread deletion revokes grants immediately; R2 lifecycle expires the private object.
      expect(session.storage.current()?.ETag).toBe(head?.ETag);
    },
  );

  it(
    "a recreated Thread cannot read a deleted Thread's backup and replaces it via If-Match",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const session = await completedSession(entitled);
      const previous = await session.requestUpload();
      expect(previous.put().status).toBe(200);
      await session.remove();
      const stale = session.storage.current();
      expect(stale?.Metadata["source-run-id"]).toBe(
        session.producer.sourceRunId,
      );

      const { threadId, runId } = await chat.sendChatRun(entitled.actor, {
        clientThreadId: session.producer.threadId,
        prompt: "Start a new workspace",
      });
      expect(threadId).toBe(session.producer.threadId);
      const firstRead = session.readRequest(runId);
      await accept(access(firstRead), [404]);

      const producer = await session.completeReader(runId);
      const replacement = await session.requestUpload(producer);
      const read = await session.startReader(producer);
      await accept(access(read), [404]);
      expect(session.storage.signedGets.size).toBe(0);

      expect(replacement.put().status).toBe(200);
      expect(session.storage.puts.at(-1)?.IfMatch).toBe(stale?.ETag);
      const restored = await accept(access(read), [200]);
      expect(restored.body).toMatchObject({ metadata: { sourceRunId: runId } });
    },
  );
});
