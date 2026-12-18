import { createHash, randomUUID } from "node:crypto";
import { GetObjectCommand, UploadPartCommand } from "@aws-sdk/client-s3";
import {
  runnerHomeBackupsContract,
  type HomeBackupRequest,
} from "@okouai/api-contracts/contracts/runner-home-backups";
import { escapeUTF8 } from "entities";
import { DomUtils, parseDocument } from "htmlparser2";
import { HttpResponse, http } from "msw";
import { beforeEach, describe, expect, it } from "vitest";
import { apiTestS3PresignedUrl } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env } from "../../../lib/env";
import { now, withMockNowForTest } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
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

const bytes = Buffer.from("compressed Home");

function partDescriptor(data: Buffer) {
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

interface RecordedPublication {
  readonly Key: string;
  readonly UploadId: string;
  readonly IfMatch?: string;
  readonly IfNoneMatch?: string;
}

interface CapturedCompletion {
  readonly url: string;
  readonly headers: Record<string, string>;
  readonly body: string;
}

interface CompletionAttempt {
  readonly request: Request;
  readonly uploadId: string;
  readonly body: string;
  readonly commit: () => Response;
}

type CompletionInterceptor = (
  attempt: CompletionAttempt,
) => Promise<Response | undefined> | Response | undefined;

function xmlError(code: string, message: string, status: number): Response {
  return HttpResponse.xml(
    `<Error><Code>${escapeUTF8(code)}</Code><Message>${escapeUTF8(message)}</Message></Error>`,
    { status },
  );
}

function parseCompletedParts(
  xml: string,
): readonly { readonly partNumber: number; readonly etag: string }[] {
  const doc = parseDocument(xml, { xmlMode: true });
  return DomUtils.getElementsByTagName("Part", doc.children).map((part) => {
    const [partNumberNode] = DomUtils.getElementsByTagName(
      "PartNumber",
      part.children,
    );
    const [etagNode] = DomUtils.getElementsByTagName("ETag", part.children);
    return {
      partNumber: Number(
        partNumberNode ? DomUtils.textContent(partNumberNode) : 0,
      ),
      etag: etagNode ? DomUtils.textContent(etagNode) : "",
    };
  });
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

function revokeDuringStorageRequest(
  storage: ReturnType<typeof homeStorage>,
): void {
  storage.beforeNextHead(() => {
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValueOnce(
      { data: [] },
    );
  });
}

function homeStorage(key: string) {
  const bucket = env("R2_USER_STORAGES_BUCKET_NAME");
  const origin = r2UserStoragesOrigin();
  const objectUrl = `${origin}/${key}`;
  context.mocks.s3.useRealUploads.mockReturnValue(true);
  const uploads = new Map<
    string,
    {
      metadata: Record<string, string>;
      parts: Map<number, { digest: Buffer; bytes: number }>;
    }
  >();
  const signed = new Map<string, UploadPartCommand["input"]>();
  const downloads: GetObjectCommand["input"][] = [];
  const publications: RecordedPublication[] = [];
  const created: string[] = [];
  const aborted: string[] = [];
  const deletedKeys: string[] = [];
  const beforeHeadHooks: (() => void)[] = [];
  const headOverrides: (() => Response)[] = [];
  let completionInterceptor: CompletionInterceptor | undefined;
  let stored: StoredBackup | undefined;
  context.mocks.s3.getSignedUrl.mockImplementation(
    (_client, command, options) => {
      if (command instanceof UploadPartCommand && command.input.Key === key) {
        expect(command.input.Bucket).toBe(bucket);
        expect(options).toMatchObject({
          expiresIn: 60,
          unhoistableHeaders: new Set(["x-amz-checksum-sha256"]),
          signableHeaders: new Set(["content-length"]),
        });
        const url = `https://r2.example.com/${randomUUID()}`;
        signed.set(url, command.input);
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

  function complete(
    request: Request,
    uploadId: string,
    body: string,
  ): Response {
    const upload = uploads.get(uploadId);
    if (!upload) {
      return xmlError("NoSuchUpload", "gone", 404);
    }
    const ifNoneMatch = request.headers.get("if-none-match") ?? undefined;
    const ifMatch = request.headers.get("if-match") ?? undefined;
    if (
      (ifNoneMatch === "*" && stored) ||
      (ifMatch && stored?.ETag !== ifMatch)
    ) {
      uploads.delete(uploadId);
      return xmlError("PreconditionFailed", "changed", 412);
    }
    let size = 0;
    const digests: Buffer[] = [];
    for (const part of parseCompletedParts(body)) {
      const data = upload.parts.get(part.partNumber);
      if (!data || `"${data.digest.toString("hex")}"` !== part.etag) {
        return xmlError("InvalidPart", "incomplete", 400);
      }
      digests.push(data.digest);
      size += data.bytes;
    }
    uploads.delete(uploadId);
    publications.push({
      Key: key,
      UploadId: uploadId,
      ...(ifMatch ? { IfMatch: ifMatch } : {}),
      ...(ifNoneMatch ? { IfNoneMatch: ifNoneMatch } : {}),
    });
    const hash = createHash("md5").update(Buffer.concat(digests)).digest("hex");
    stored = {
      ETag: `"${hash}-${digests.length}"`,
      Metadata: upload.metadata,
      ContentLength: size,
    };
    return HttpResponse.xml(
      `<CompleteMultipartUploadResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><Bucket>${escapeUTF8(bucket)}</Bucket><Key>${escapeUTF8(key)}</Key><ETag>${escapeUTF8(stored.ETag)}</ETag></CompleteMultipartUploadResult>`,
    );
  }

  server.use(
    http.head(objectUrl, () => {
      beforeHeadHooks.shift()?.();
      const override = headOverrides.shift();
      if (override) {
        return override();
      }
      if (!stored) {
        return new HttpResponse(null, { status: 404 });
      }
      return headResponse(stored);
    }),
    http.post(objectUrl, async ({ request }) => {
      const { searchParams } = new URL(request.url);
      if (searchParams.has("uploads")) {
        expect(request.headers.get("content-type")).toBe("application/zstd");
        const metadata: Record<string, string> = {};
        for (const [name, value] of request.headers) {
          if (name.startsWith("x-amz-meta-")) {
            metadata[name.slice("x-amz-meta-".length)] = value;
          }
        }
        const uploadId = randomUUID();
        created.push(uploadId);
        uploads.set(uploadId, { metadata, parts: new Map() });
        return HttpResponse.xml(
          `<InitiateMultipartUploadResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/"><Bucket>${escapeUTF8(bucket)}</Bucket><Key>${escapeUTF8(key)}</Key><UploadId>${escapeUTF8(uploadId)}</UploadId></InitiateMultipartUploadResult>`,
        );
      }
      const uploadId = searchParams.get("uploadId");
      if (!uploadId) {
        return;
      }
      const body = await request.text();
      const commit = () => {
        return complete(request, uploadId, body);
      };
      if (completionInterceptor) {
        const intercepted = await completionInterceptor({
          request,
          uploadId,
          body,
          commit,
        });
        if (intercepted) {
          return intercepted;
        }
      }
      return commit();
    }),
    http.delete(objectUrl, ({ request }) => {
      const uploadId = new URL(request.url).searchParams.get("uploadId");
      if (!uploadId) {
        return;
      }
      if (!uploads.delete(uploadId)) {
        return xmlError("NoSuchUpload", "gone", 404);
      }
      aborted.push(uploadId);
      return new HttpResponse(null, { status: 204 });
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
    created,
    aborted,
    publications,
    downloads,
    deletedKeys,
    current: () => {
      return stored;
    },
    beforeNextHead(fn: () => void) {
      beforeHeadHooks.push(fn);
    },
    overrideNextHead(build: () => Response) {
      headOverrides.push(build);
    },
    interceptCompletions(interceptor: CompletionInterceptor | undefined) {
      completionInterceptor = interceptor;
    },
    stage(
      url: string,
      partNumber: number,
      data: Buffer,
      headers: Record<string, string>,
    ) {
      const part = signed.get(url);
      const upload = uploads.get(part?.UploadId ?? "");
      if (!part || !upload) {
        throw new Error("No signed upload");
      }
      const digest = createHash("sha256").update(data).digest("base64");
      expect(part).toMatchObject({
        PartNumber: partNumber,
        ContentLength: data.length,
        ChecksumSHA256: digest,
      });
      expect(headers).toStrictEqual({
        "content-length": String(data.length),
        "x-amz-checksum-sha256": digest,
      });
      upload.parts.set(partNumber, {
        digest: createHash("md5").update(data).digest(),
        bytes: data.length,
      });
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
    reuseKey: `thread:${threadId}`,
    runnerId,
    heartbeatGeneration,
  };
  const prepare = {
    action: "prepare" as const,
    kind: "full" as const,
    ...producer,
    parts: [partDescriptor(bytes)],
  };
  async function upload(
    kind: "session" | "full" = "full",
    source = producer,
    chunks = [Buffer.from(`${kind}:${source.sourceRunId}`)],
  ) {
    const parts = chunks.map(partDescriptor);
    const grant = await accept(
      access({ action: "prepare", ...source, kind, parts }),
      [200],
    );
    if (grant.body.action !== "prepare") {
      throw new Error("Expected upload grant");
    }
    const { uploadToken, parts: signed } = grant.body;
    expect(grant.body).toStrictEqual({
      action: "prepare",
      uploadToken,
      parts: signed,
    });
    expect(signed).toHaveLength(parts.length);
    const partEtags = chunks.map((chunk) => {
      return `"${createHash("md5").update(chunk).digest("hex")}"`;
    });
    return {
      key,
      commit: { action: "commit" as const, ...source, uploadToken, partEtags },
      finish() {
        for (const [i, part] of signed.entries()) {
          const chunk = chunks[i];
          if (!chunk) {
            throw new Error("Unexpected part");
          }
          storage.stage(part.url, i + 1, chunk, part.headers);
        }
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

  async function readRequest(id: string) {
    const execution = await owner.executionInput(id);
    const dispatch = runs.dispatchedRun(id);
    // A cold Runner only has its own dispatch, without the producer's local state.
    const { reuseKey, subscriptionUsageIdentity } = execution;
    if (!reuseKey?.startsWith("thread:")) {
      throw new Error("Missing Thread key in dispatch");
    }
    return {
      action: "read",
      threadId: reuseKey.slice("thread:".length),
      profile: dispatch.profile,
      reuseKey,
      userId: subscriptionUsageIdentity.userId,
      orgId: subscriptionUsageIdentity.orgId,
      runnerId: dispatch.runnerId,
      heartbeatGeneration: dispatch.heartbeatGeneration,
      runId: execution.runId,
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
    prepare,
    producer,
    upload,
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

function pauseCompletion(
  storage: ReturnType<typeof homeStorage>,
  outcome: "success" | "retry" | "disconnected" = "success",
) {
  const started = createDeferredPromise<void>(context.signal);
  const resume = createDeferredPromise<void>(context.signal);
  let pausedUploadId: string | undefined;
  let committedOnDisconnect = false;
  storage.interceptCompletions(async ({ request, uploadId, commit }) => {
    if (pausedUploadId === undefined) {
      pausedUploadId = uploadId;
      const commitOnce = () => {
        if (!committedOnDisconnect) {
          committedOnDisconnect = true;
          commit();
        }
      };
      if (outcome === "disconnected") {
        // R2 can finish publishing even if the caller drops the connection.
        request.signal.addEventListener("abort", commitOnce, { once: true });
      }
      started.resolve();
      await resume.promise;
      request.signal.removeEventListener("abort", commitOnce);
      if (outcome === "success") {
        storage.interceptCompletions(undefined);
        return commit();
      }
      // R2 commits, then either repeats the command or drops every response.
      commitOnce();
      if (outcome === "retry") {
        storage.interceptCompletions(undefined);
        return commit();
      }
      return HttpResponse.error();
    }
    if (outcome === "disconnected" && uploadId === pausedUploadId) {
      return HttpResponse.error();
    }
    return undefined;
  });
  return {
    started: started.promise,
    resume: () => {
      resume.resolve();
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
      await accept(access({ ...read, userId: "user_other" }), [404]);
      await accept(access({ ...read, orgId: "org_other" }), [404]);
      await accept(access({ ...read, profile: "another-profile" }), [404]);
      await accept(access({ ...read, runnerId: home.prepare.runnerId }), [404]);
      await accept(
        access({ ...read, reuseKey: `thread:${randomUUID()}` }),
        [404],
      );
      await accept(access({ ...read, runId: randomUUID() }), [404]);
      context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValueOnce(
        { data: [] },
      );
      await accept(access(read), [404]);
    },
  );

  it(
    "grants the previous Home across a framework switch without continuing the old CLI session",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const producer = runs.dispatchedRun(home.prepare.sourceRunId);
      expect(producer.executionContext.cliAgentType).toBe("claude-code");
      const file = await home.upload();
      file.finish();
      await accept(access(file.commit), [200]);

      await chat.connectCodexSubscription(entitled.actor);
      await chat.chat.updateThreadModelSelection(
        entitled.actor,
        home.prepare.threadId,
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
        metadata: { sourceRunId: home.prepare.sourceRunId },
      });
    },
  );

  it(
    "accepts equivalent uploads of one Home and refuses to replace it with a Session-only fallback",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.upload();
      first.finish();
      await accept(
        access({
          ...first.commit,
          uploadToken: first.commit.uploadToken + "x",
        }),
        [404],
      );
      await accept(access(first.commit), [200]);
      await accept(access(first.commit), [200]);
      expect(home.storage.publications.at(-1)?.IfNoneMatch).toBe("*");
      // Pressure can subside after commit and return while the Home is unchanged.
      const retry = await accept(access(home.prepare), [200]);
      expect(retry.body).toStrictEqual({ action: "commit" });
      await accept(access({ ...home.prepare, kind: "session" }), [409]);
      expect(home.storage.created).toHaveLength(1);
      expect(home.storage.publications).toHaveLength(1);
      const read = await home.startReader();
      const winner = await accept(access(read), [200]);
      expect(winner.body).toMatchObject({
        action: "read",
        metadata: { sourceRunId: home.producer.sourceRunId },
      });
      await home.completeReader(read.runId);
      await accept(access(first.commit), [404]);
      await accept(access(home.prepare), [404]);
    },
  );

  it(
    "withholds grants and existing receipts if membership changes during the destination check",
    {
      timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      revokeDuringStorageRequest(home.storage);
      await accept(access(home.prepare), [404]);
      expect(home.storage.publications).toHaveLength(0);
      expect(home.storage.aborted).toStrictEqual(home.storage.created);

      const next = await home.upload();
      next.finish();
      const committed = await accept(access(next.commit), [200]);
      expect(committed.body).toStrictEqual({ action: "commit" });
      revokeDuringStorageRequest(home.storage);
      await accept(access(home.prepare), [404]);
    },
  );

  it(
    "withholds the download grant if membership is revoked while reading object metadata",
    {
      timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
    },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      file.finish();
      await accept(access(file.commit), [200]);
      const read = await home.startReader();
      revokeDuringStorageRequest(home.storage);
      const denied = await accept(access(read), [404]);
      expect(denied.body.error.code).toBe("NOT_FOUND");
      await accept(access(read), [200]);
    },
  );

  it.each(["restart", "upgrade"] as const)(
    "allows same-host collection after %s and binds grants to the current process",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (transition) => {
      const home = await completedHome(entitled);
      const { producer } = home;
      const old = await home.upload();
      old.finish();
      const hostname = `runner-${producer.runnerId}.okou.app`;
      // The producing process has long since stopped sending heartbeats.
      await withMockNowForTest(now() + 48 * 60 * 60 * 1000, async () => {
        await accept(access(home.prepare), [404]);
        const elsewhere = await runs.registerDirectRunner(entitled.runnerGroup);
        await accept(access({ ...home.prepare, ...elsewhere }), [404]);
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
        await accept(access(home.prepare), [404]);
        await accept(access({ ...old.commit, ...replacement }), [404]);
        const file = await home.upload("full", { ...producer, ...replacement });
        file.finish();
        await accept(access({ ...file.commit, ...producer }), [404]);
        await accept(access(file.commit), [200]);
        expect(home.storage.current()?.Metadata["source-run-id"]).toBe(
          producer.sourceRunId,
        );
      });
    },
  );

  it(
    "rechecks the collector's host, group and running mode before publication",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const hostname = `runner-${home.producer.runnerId}.okou.app`;
      const otherGroup = await runs.registerDirectRunner("vm0/another-group", {
        hostname,
      });
      await accept(access({ ...home.prepare, ...otherGroup }), [404]);
      const collector = await runs.registerDirectRunner(entitled.runnerGroup, {
        hostname,
      });
      const file = await home.upload("full", {
        ...home.producer,
        ...collector,
      });
      file.finish();
      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname,
        heartbeat: { snapshotSequence: 2, mode: "draining" },
      });
      await accept(access(file.commit), [404]);
      await runs.registerDirectRunner(entitled.runnerGroup, {
        runnerIdentity: collector,
        hostname: "other-host.okou.app",
        heartbeat: { snapshotSequence: 3 },
      });
      await accept(access(file.commit), [404]);
      expect(home.storage.current()).toBeUndefined();
    },
  );

  it(
    "rejects a sandbox, an unregistered process, invalid locality and a revoked producer",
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
    "the third Run can read the replacement only after its own predecessor commits",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.upload();
      first.finish();
      await accept(access(first.commit), [200]);
      const read = await home.startReader();
      await accept(access(read), [200]);
      const previous = home.storage.downloads[0]?.IfMatch;
      const producer = await home.completeReader(read.runId);
      const second = await home.upload("session", producer);
      second.finish();
      await accept(
        access({ ...second.commit, uploadToken: first.commit.uploadToken }),
        [404],
      );
      const third = await home.startReader(producer);
      await accept(access(third), [404]);
      expect(home.storage.downloads).toHaveLength(1);
      expect(home.storage.current()?.ETag).toBe(previous);
      await accept(access(second.commit), [200]);
      expect(home.storage.publications).toMatchObject([
        { Key: home.key, IfNoneMatch: "*" },
        { Key: home.key, IfMatch: previous },
      ]);
      expect(home.storage.current()?.ETag).not.toBe(previous);
      const restored = await accept(access(third), [200]);
      expect(restored.body).toMatchObject({
        metadata: { sourceRunId: read.runId },
        headers: { "if-match": home.storage.current()?.ETag },
      });
      await accept(access(first.commit), [404]);
      await accept(access(second.commit), [200]);
      expect(home.storage.deletedKeys).toStrictEqual([]);
    },
  );

  it(
    "signs each part and rejects incomplete or reordered receipts",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const maxPart = {
        bytes: 5115 * 1024 ** 2,
        sha256: partDescriptor(bytes).sha256,
      };
      const grant = await accept(
        access({ ...home.prepare, parts: [maxPart] }),
        [200],
      );
      expect(grant.body).toMatchObject({
        parts: [{ headers: { "content-length": String(maxPart.bytes) } }],
      });
      await accept(
        access({
          ...home.prepare,
          parts: [{ ...maxPart, bytes: maxPart.bytes + 1 }],
        }),
        [400],
      );
      await accept(
        access({
          ...home.prepare,
          parts: [partDescriptor(bytes), partDescriptor(bytes)],
        }),
        [400],
      );
      const chunks = [Buffer.alloc(5 * 1024 * 1024), bytes];
      const file = await home.upload("full", undefined, chunks);
      await accept(access(file.commit), [404]);
      file.finish();
      await accept(
        access({ ...file.commit, partEtags: ["bad-etag", "bad-etag"] }),
        [400],
      );
      await accept(
        access({
          ...file.commit,
          partEtags: file.commit.partEtags.slice(0, 1),
        }),
        [404],
      );
      await accept(
        access({
          ...file.commit,
          partEtags: [...file.commit.partEtags].reverse(),
        }),
        [404],
      );
      await accept(access(file.commit), [200]);
      expect(home.storage.current()).toMatchObject({
        ContentLength: 5 * 1024 * 1024 + bytes.length,
        ETag: '"21f19473f9b17d87fbd1de0958cefecc-2"',
      });
      const repartitioned = await accept(
        access({
          ...home.prepare,
          parts: [partDescriptor(Buffer.concat(chunks))],
        }),
        [200],
      );
      expect(repartitioned.body).toStrictEqual({ action: "commit" });
      expect(home.storage.publications).toHaveLength(1);
    },
  );

  it(
    "treats a staged upload, corrupt metadata and lifecycle removal as misses",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload("session");
      file.finish();
      const read = await home.startReader();
      await accept(access(read), [404]);
      await accept(access(file.commit), [200]);
      await accept(access(read), [200]);
      await accept(access(home.prepare), [409]);
      const sameSession = await accept(
        access({ ...home.prepare, kind: "session" }),
        [200],
      );
      expect(sameSession.body).toStrictEqual({ action: "commit" });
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
          Metadata: { ...head?.Metadata, "source-run-id": randomUUID() },
        });
      });
      await accept(access(read), [404]);
      home.storage.overrideNextHead(() => {
        return headResponse({ ...head, ETag: undefined });
      });
      await accept(access(read), [404]);
      home.storage.overrideNextHead(() => {
        return new HttpResponse(null, { status: 404 });
      });
      await accept(access(read), [404]);
      await home.remove();
      await accept(access(read), [404]);
      expect(home.storage.downloads).toHaveLength(1);
      expect(home.storage.deletedKeys).toStrictEqual([home.key]);
      expect(home.storage.current()).toBeUndefined();
    },
  );

  it(
    "recognizes an identical retry that consumed the same multipart upload",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      file.finish();
      const gate = pauseCompletion(home.storage);
      const pending = access(file.commit);
      await gate.started;
      await accept(access(file.commit), [200]).finally(gate.resume);
      const retried = await accept(pending, [200]);
      expect(retried.body).toStrictEqual({ action: "commit" });
    },
  );

  it.each([
    { kind: "full", status: 200 },
    { kind: "session", status: 409 },
  ] as const)(
    "returns $status for a concurrent $kind upload when a full Home wins",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async ({ kind, status }) => {
      const home = await completedHome(entitled);
      const other = await home.upload(kind, undefined, [
        Buffer.from("other encoding"),
      ]);
      const full = await home.upload();
      other.finish();
      full.finish();
      const gate = pauseCompletion(home.storage);
      const pending = access(other.commit);
      await gate.started;
      await accept(access(full.commit), [200]).finally(gate.resume);
      await accept(pending, [status]);
      await accept(access(full.commit), [200]);
      expect(home.storage.publications).toHaveLength(1);
      expect(home.storage.current()?.Metadata["backup-kind"]).toBe("full");
    },
  );

  it(
    "confirms a lost completion only after finding the matching backup",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      file.finish();
      const gate = pauseCompletion(home.storage, "disconnected");
      const pending = access(file.commit);
      await gate.started;
      gate.resume();
      await accept(pending, [200]);
      expect(home.storage.publications).toHaveLength(1);
      expect(home.storage.deletedKeys).toStrictEqual([]);
    },
  );

  it(
    "propagates cancellation without deleting the Thread key a second time",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      file.finish();
      const controller = new AbortController();
      const client = setupApp({
        context,
        routes: runnerHomeBackupRoutes,
        signal: AbortSignal.any([context.signal, controller.signal]),
        rethrowErrors: true,
      })(runnerHomeBackupsContract);
      const gate = pauseCompletion(home.storage, "disconnected");
      const pending = settleIncludingAbort(access(file.commit, client));
      await gate.started;
      const reason = new DOMException("Request cancelled", "AbortError");
      await home.remove();
      controller.abort(reason);
      gate.resume();
      await expect(pending).resolves.toStrictEqual({
        ok: false,
        error: reason,
      });
      expect(home.storage.publications).toHaveLength(1);
      expect(home.storage.deletedKeys).toStrictEqual([home.key]);
      await accept(access(file.commit), [404]);
    },
  );

  it(
    "retires an unconfirmed completion before a late request can publish a deleted Home",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      file.finish();
      const inFlight = createDeferredPromise<CapturedCompletion>(
        context.signal,
      );
      let captured = false;
      home.storage.interceptCompletions(({ request, body }) => {
        if (!captured) {
          captured = true;
          inFlight.resolve({
            url: request.url,
            headers: Object.fromEntries(request.headers.entries()),
            body,
          });
        }
        return HttpResponse.error();
      });
      const client = setupApp({
        context,
        routes: runnerHomeBackupRoutes,
        rethrowErrors: true,
      })(runnerHomeBackupsContract);
      await expect(access(file.commit, client)).rejects.toThrow(
        "Network error",
      );
      home.storage.interceptCompletions(undefined);
      expect(home.storage.aborted).toStrictEqual(home.storage.created);
      await home.remove();
      const late = await inFlight.promise;
      const replay = await fetch(late.url, {
        method: "POST",
        headers: late.headers,
        body: late.body,
      });
      expect(replay.status).toBe(404);
      await expect(replay.text()).resolves.toContain(
        "<Code>NoSuchUpload</Code>",
      );
      expect(home.storage.current()).toBeUndefined();
    },
  );

  it(
    "a late completion cannot replace a newer Run on the same key",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const first = await home.upload();
      first.finish();
      const gate = pauseCompletion(home.storage);
      const pending = access(first.commit);
      await gate.started;
      const read = await home.startReader();
      const producer = await home.completeReader(read.runId);
      const next = await home.upload("session", producer);
      next.finish();
      await accept(access(next.commit), [200]).finally(gate.resume);
      await accept(pending, [409]);
      await accept(access(next.commit), [200]);
      expect(home.storage.deletedKeys).toStrictEqual([]);
    },
  );

  it(
    "a recreated Thread can replace a late backup without ever reading it",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      file.finish();
      const gate = pauseCompletion(home.storage, "disconnected");
      const pending = access(file.commit);
      await gate.started;
      await home.remove().finally(gate.resume);
      await accept(pending, [404]);
      const stale = home.storage.current();
      expect(stale?.Metadata["source-run-id"]).toBe(home.producer.sourceRunId);

      const { threadId, runId } = await chat.sendChatRun(entitled.actor, {
        clientThreadId: home.prepare.threadId,
        prompt: "Start a new workspace",
      });
      expect(threadId).toBe(home.prepare.threadId);
      const firstRead = await home.readRequest(runId);
      await accept(access(firstRead), [404]);
      const producer = await home.completeReader(runId);
      const replacement = await home.upload("full", producer);
      replacement.finish();
      const read = await home.startReader(producer);
      await accept(access(read), [404]);
      expect(home.storage.downloads).toHaveLength(0);

      await accept(access(replacement.commit), [200]);
      expect(home.storage.publications[1]?.IfMatch).toBe(stale?.ETag);
      const restored = await accept(access(read), [200]);
      expect(restored.body).toMatchObject({ metadata: { sourceRunId: runId } });
    },
  );

  it.each(["success", "retry", "disconnected"] as const)(
    "deletion denies late commits without a second key deletion (%s)",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (outcome) => {
      const home = await completedHome(entitled);
      const file = await home.upload();
      const late = await home.upload();
      file.finish();
      const gate = pauseCompletion(home.storage, outcome);
      const pending = access(file.commit);
      await gate.started;
      await home.remove().finally(gate.resume);
      await accept(pending, [404]);
      late.finish();
      await accept(access(late.commit), [404]);
      await accept(access(home.prepare), [404]);
      expect(home.storage.publications).toHaveLength(1);
      expect(home.storage.deletedKeys).toStrictEqual([home.key]);
    },
  );
});
