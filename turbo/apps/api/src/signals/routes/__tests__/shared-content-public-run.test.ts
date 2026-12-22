import {
  CopyObjectCommand,
  DeleteObjectCommand,
  DeleteObjectsCommand,
  GetObjectCommand,
  HeadObjectCommand,
  PutObjectCommand,
} from "@aws-sdk/client-s3";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { http, HttpResponse } from "msw";
import { createHash, randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { createDeferredPromise } from "../../utils";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactReferenceRoutes } from "../artifact-references";
import { chatEventsRoutes } from "../chat-events";
import { sharedThreadRoutes } from "../shared-threads";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { uploadsCompleteRoutes } from "../uploads-complete";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const runs = createRunsApi(context);
const chat = setupApp({ context, routes: chatEventsRoutes })(
  chatEventsContract,
);
const uploads = setupApp({
  context,
  routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
})(uploadsContract);
const share = setupApp({ context, routes: sharedThreadRoutes })(
  sharedThreadsContract,
);
const references = setupApp({ context, routes: artifactReferenceRoutes })(
  artifactReferencesContract,
);
const catalog = setupApp({ context, routes: artifactCatalogRoutes })(
  artifactCatalogContract,
);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function objectStorage() {
  const origin = "https://shared-content-storage.test";
  const prior = context.mocks.s3.send.getMockImplementation();
  const objects = new Map<
    string,
    {
      bytes: Buffer;
      contentType?: string;
      metadata?: Record<string, string>;
      etag: string;
    }
  >();
  const pending = new Map<string, PutObjectCommand["input"]>();
  const downloads = new Map<string, GetObjectCommand["input"]>();
  const identity = (bucket?: string, key?: string) => {
    return `${bucket}/${key}`;
  };
  function store(input: PutObjectCommand["input"], bytes: Buffer) {
    objects.set(identity(input.Bucket, input.Key), {
      bytes,
      contentType: input.ContentType,
      metadata: input.Metadata,
      etag: `"${createHash("sha256").update(bytes).digest("hex")}"`,
    });
  }
  function missing() {
    return Object.assign(new Error("Object is missing"), {
      name: "NoSuchKey",
      $metadata: { httpStatusCode: 404 },
    });
  }
  context.mocks.s3.getSignedUrl.mockImplementation((_client, command) => {
    const id = randomUUID();
    if (command instanceof PutObjectCommand) {
      pending.set(id, command.input);
      return Promise.resolve(`${origin}/upload/${id}`);
    }
    if (command instanceof GetObjectCommand) {
      downloads.set(id, command.input);
      return Promise.resolve(`${origin}/download/${id}`);
    }
    throw new Error("Expected a file upload or download signature");
  });
  function read(command: HeadObjectCommand | GetObjectCommand) {
    const entry = objects.get(
      identity(command.input.Bucket, command.input.Key),
    );
    if (!entry) {
      if (command.input.Key?.startsWith("blobs/") && prior) {
        return prior(command);
      }
      throw missing();
    }
    return {
      ContentLength: entry.bytes.byteLength,
      ETag: entry.etag,
      ContentType: entry.contentType,
      Metadata: entry.metadata,
      ...(command instanceof GetObjectCommand
        ? { Body: Readable.from([entry.bytes]) }
        : {}),
    };
  }
  context.mocks.s3.send.mockImplementation((command) => {
    if (command instanceof CopyObjectCommand) {
      const source = command.input.CopySource;
      const original = source && objects.get(decodeURIComponent(source));
      if (!original) {
        throw missing();
      }
      const destination = identity(command.input.Bucket, command.input.Key);
      objects.set(destination, {
        ...original,
        contentType: command.input.ContentType ?? original.contentType,
        metadata: command.input.Metadata ?? original.metadata,
      });
      return Promise.resolve({ CopyObjectResult: { ETag: original.etag } });
    }
    if (
      command instanceof HeadObjectCommand ||
      command instanceof GetObjectCommand
    ) {
      return Promise.resolve(read(command));
    }
    if (
      command instanceof PutObjectCommand &&
      (typeof command.input.Body === "string" ||
        command.input.Body instanceof Uint8Array)
    ) {
      store(command.input, Buffer.from(command.input.Body));
      return Promise.resolve({});
    }
    if (command instanceof DeleteObjectCommand) {
      objects.delete(identity(command.input.Bucket, command.input.Key));
      return Promise.resolve({});
    }
    if (command instanceof DeleteObjectsCommand) {
      for (const { Key } of command.input.Delete?.Objects ?? []) {
        objects.delete(identity(command.input.Bucket, Key));
      }
      return Promise.resolve({});
    }
    return prior?.(command) ?? Promise.resolve({});
  });
  server.use(
    http.put(`${origin}/upload/:id`, async ({ params, request }) => {
      const input = pending.get(String(params.id));
      if (!input) {
        return new HttpResponse(null, { status: 404 });
      }
      store(input, Buffer.from(await request.arrayBuffer()));
      return new HttpResponse(null, { status: 200 });
    }),
    http.get(`${origin}/download/:id`, ({ params }) => {
      const input = downloads.get(String(params.id));
      const file = input && objects.get(identity(input.Bucket, input.Key));
      if (!file || !input) {
        return new HttpResponse(null, { status: 404 });
      }
      const headers = new Headers();
      if (input.ResponseContentDisposition) {
        headers.set("content-disposition", input.ResponseContentDisposition);
      }
      if (input.ResponseCacheControl) {
        headers.set("cache-control", input.ResponseCacheControl);
      }
      return new HttpResponse(file.bytes.toString("utf8"), {
        status: 200,
        headers,
      });
    }),
  );
}

async function upload(
  headers: { authorization: string },
  filename: string,
  contentType: string,
  content: string,
  options?:
    | "artifact"
    | {
        readonly purpose?: "artifact";
        readonly mode?: "private" | "default";
      },
) {
  const purpose = typeof options === "string" ? options : options?.purpose;
  const mode =
    typeof options === "string" ? "private" : (options?.mode ?? "private");
  const request = {
    headers,
    body: {
      filename,
      contentType,
      size: Buffer.byteLength(content),
      ...(purpose ? { purpose } : {}),
    },
  };
  const prepared = await accept(
    mode === "default"
      ? uploads.prepare(request)
      : uploads.preparePrivate(request),
    [200],
  );
  if (!("uploadUrl" in prepared.body)) {
    throw new Error("Expected one direct upload URL");
  }
  const put = await fetch(prepared.body.uploadUrl, {
    method: "PUT",
    headers: prepared.body.uploadHeaders,
    body: content,
  });
  expect(put.status).toBe(200);
  const result = await accept(
    uploads.complete({ headers, body: { id: prepared.body.id } }),
    [200],
  );
  return result.body;
}

type Upload = Awaited<ReturnType<typeof upload>>;

async function sendChat(
  owner: Awaited<ReturnType<typeof publicChatActor>>,
  files: readonly Upload[],
  text: string,
) {
  const eventId = randomUUID();
  const sent = await accept(
    chat.send({
      headers: session(owner.actor),
      body: {
        clientEventId: eventId,
        prompt: text || "Review my attached document",
        hasTextContent: text !== "",
        userMessage: {
          version: 1,
          parts: [
            ...(text ? [{ type: "text" as const, text }] : []),
            ...files.map((file) => {
              return {
                type: "file" as const,
                fileId: file.id,
                filenameSnapshot: file.filename,
                contentType: file.contentType,
              };
            }),
          ],
        },
      },
    }),
    [201],
  );
  await flushApiTasksForTest();
  const execution = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  const threadId = sent.body.threadId;
  const visible = await readProjectedChatEvents(context, {
    threadId,
    headers: session(owner.actor),
  });
  const input = visible.find((event) => {
    return (
      event.eventType === "input.prompt" && event.runId === execution.runId
    );
  });
  if (!input) {
    throw new Error("Expected the visible input event for the selected Run");
  }
  return { eventId: input.id, threadId };
}

async function publish(
  actor: ApiTestUser,
  threadId: string,
  eventId: string,
  id?: string,
) {
  return await accept(
    share.create({
      headers: session(actor),
      params: { threadId },
      body: { eventIds: [eventId], ...(id ? { id } : {}) },
    }),
    [201],
  );
}

function referenceFrom(url: string) {
  const reference = new URL(url, "https://app.okou.ai").pathname
    .split("/")
    .at(-1);
  if (!reference) {
    throw new Error("Expected the published artifact reference");
  }
  return reference;
}

async function privateBytes(url: string) {
  const result = await accept(
    references.publicUrl({ params: { reference: referenceFrom(url) } }),
    [200],
  );
  const download = await fetch(result.body.downloadUrl);
  expect(download.status).toBe(200);
  return await download.text();
}

async function memberWithStore() {
  mockEnv("APP_URL", "https://app.okou.ai");
  const owner = await publicChatActor(context);
  objectStorage();
  return { owner, headers: session(owner.actor) };
}

test(
  "shared-thread-attachments-001 publishes two independent snapshot copies for standard workspace uploads that survive source removal",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, headers } = await memberWithStore();
    const firstSource = await upload(
      headers,
      "notes.txt",
      "text/plain",
      "release notes bytes",
      { purpose: "artifact", mode: "default" },
    );
    const secondSource = await upload(
      headers,
      "diagram.png",
      "image/png",
      "diagram image bytes",
      { purpose: "artifact", mode: "default" },
    );
    const { threadId, eventId } = await sendChat(
      owner,
      [firstSource, secondSource],
      "Share both uploaded files",
    );
    const {
      body: { id },
    } = await publish(owner.actor, threadId, eventId);

    const snapshot = await accept(share.get({ params: { id } }), [200]);
    const [firstCopy, secondCopy] =
      snapshot.body.messages[0]?.attachments ?? [];
    if (!firstCopy || !secondCopy) {
      throw new Error("Expected both shared attachment snapshots");
    }
    expect(firstCopy.url).not.toBe(secondCopy.url);
    expect(firstCopy.url).not.toBe(firstSource.url);
    expect(secondCopy.url).not.toBe(secondSource.url);
    await expect(privateBytes(firstCopy.url)).resolves.toBe(
      "release notes bytes",
    );
    await expect(privateBytes(secondCopy.url)).resolves.toBe(
      "diagram image bytes",
    );

    // Workspace uploads default to private files; remove both sources and confirm copies stay readable.
    for (const source of [firstSource, secondSource]) {
      const params = { reference: referenceFrom(source.url) };
      await accept(references.publicUrl({ params }), [404]);
      const owned = await accept(
        references.ownerArtifact({ headers, params }),
        [200],
      );
      await accept(
        catalog.delete({
          headers,
          params: { artifactId: owned.body.artifactId },
        }),
        [200],
      );
    }

    await expect(privateBytes(firstCopy.url)).resolves.toBe(
      "release notes bytes",
    );
    await expect(privateBytes(secondCopy.url)).resolves.toBe(
      "diagram image bytes",
    );
  },
);

test(
  "shared-thread-attachments-002 keeps a private copy after the source is removed",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, headers } = await memberWithStore();
    const file = await upload(
      headers,
      "private.pdf",
      "application/pdf",
      "private bytes",
      "artifact",
    );
    const { threadId, eventId } = await sendChat(
      owner,
      [file, file],
      "Review the private attachment",
    );
    const {
      body: { id },
    } = await publish(owner.actor, threadId, eventId);
    const snapshot = await accept(share.get({ params: { id } }), [200]);
    const [first, second] = snapshot.body.messages[0]?.attachments ?? [];
    if (!first || !second) {
      throw new Error("Expected two private attachment projections");
    }
    expect(first.url).toBe(second.url);
    await expect(privateBytes(first.url)).resolves.toBe("private bytes");
    const params = { reference: referenceFrom(file.url) };
    await accept(references.publicUrl({ params }), [404]);
    const owned = await accept(
      references.ownerArtifact({ headers, params }),
      [200],
    );
    await accept(
      catalog.delete({
        headers,
        params: { artifactId: owned.body.artifactId },
      }),
      [200],
    );
    await expect(privateBytes(first.url)).resolves.toBe("private bytes");
  },
);

test(
  "shared-thread-attachments-004 shares the same copy twice for an attachment-only prompt",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, headers } = await memberWithStore();
    const file = await upload(
      headers,
      "reference.png",
      "image/png",
      "reference bytes",
    );
    const { threadId, eventId } = await sendChat(owner, [file, file], "");
    const {
      body: { id },
    } = await publish(owner.actor, threadId, eventId);
    const snapshot = await accept(share.get({ params: { id } }), [200]);
    expect(snapshot.body.messages).toHaveLength(1);
    const message = snapshot.body.messages[0];
    expect(message?.content).toBe("");
    expect(message?.attachments).toHaveLength(2);
    expect(message?.attachments?.[0]?.url).toBe(message?.attachments?.[1]?.url);
  },
);

test(
  "shared-threads-014 protects an already published share from a different member claiming its ID",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = await publicChatActor(context);
    const original = await sendChat(owner, [], "Review my rollout");
    const id = randomUUID();
    await publish(owner.actor, original.threadId, original.eventId, id);
    const peer = await publicChatActor(context);
    const conflicting = await sendChat(
      peer,
      [],
      "Review the other member's rollout",
    );
    const collision = await accept(
      share.create({
        headers: session(peer.actor),
        params: { threadId: conflicting.threadId },
        body: { id, eventIds: [conflicting.eventId] },
      }),
      [409],
    );
    expect(collision.body).toMatchObject({ error: { code: "CONFLICT" } });
    const view = await accept(share.get({ params: { id } }), [200]);
    expect(view.body).toMatchObject({
      title: "Shared conversation",
      messages: [{ content: "Review my rollout" }],
    });
    const peerShares = await accept(
      catalog.list({
        headers: session(peer.actor),
        query: { chatThreadId: conflicting.threadId, kind: "shared-thread" },
      }),
      [200],
    );
    expect(peerShares.body.artifacts).toStrictEqual([]);
  },
);

test(
  "pf-200 finishes publishing a private attachment snapshot while the original is removed from Library",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { owner, headers } = await memberWithStore();
    const filename = "release-draft.pdf";
    const content = "Original attachment selected for the share";
    const file = await upload(
      headers,
      filename,
      "application/pdf",
      content,
      "artifact",
    );
    const { threadId, eventId } = await sendChat(
      owner,
      [file],
      "Review the release draft",
    );
    const original = await accept(
      references.ownerArtifact({
        headers,
        params: { reference: referenceFrom(file.url) },
      }),
      [200],
    );

    const copying = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    const objectStore = context.mocks.s3.send.getMockImplementation();
    if (!objectStore) {
      throw new Error("Expected the signed object-storage fixture");
    }
    context.mocks.s3.send.mockImplementation(async (request) => {
      if (
        request instanceof CopyObjectCommand &&
        request.input.Key?.includes("/thread-shares/")
      ) {
        copying.resolve();
        await release.promise;
      }
      return await objectStore(request);
    });
    const publishing = publish(owner.actor, threadId, eventId);
    await Promise.race([
      copying.promise,
      publishing.then(() => {
        throw new Error(
          "Expected a private copy before completing publication",
        );
      }),
    ])
      .then(async () => {
        await accept(
          catalog.delete({
            headers,
            params: { artifactId: original.body.artifactId },
          }),
          [200],
        );
      })
      .finally(() => {
        release.resolve();
      });
    const created = await publishing;
    const after = await accept(
      catalog.list({
        headers,
        query: { kind: "file", keyword: filename },
      }),
      [200],
    );
    expect(after.body.artifacts).toStrictEqual([]);

    const read = await accept(
      share.get({ params: { id: created.body.id } }),
      [200],
    );
    expect(read.body.messages).toHaveLength(1);
    const [attachment] = read.body.messages[0]?.attachments ?? [];
    expect(attachment).toMatchObject({
      filename,
      contentType: "application/pdf",
    });
    if (!attachment) {
      throw new Error("Expected the shared attachment after Library deletion");
    }
    await expect(privateBytes(attachment.url)).resolves.toBe(content);
  },
);
