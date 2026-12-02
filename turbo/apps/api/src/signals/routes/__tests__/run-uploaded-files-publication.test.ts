import { HeadObjectCommand } from "@aws-sdk/client-s3";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const fixture = createChatEventsFixture(context);

interface RunUploadOptions {
  readonly upload?: boolean;
  readonly filename?: string;
  readonly contentType?: string;
}

async function executionUpload(options: RunUploadOptions = {}) {
  const actor = bdd.user();
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  await fixture.entitledNativeChatActor(actor);
  const run = await fixture.sendChatRun(actor, {
    prompt: "Publish an uploaded report",
  });
  installSharedThreadStorage(context);
  return prepareRunFile(actor, run, options);
}

async function prepareRunFile(
  actor: ReturnType<typeof bdd.user>,
  run: Awaited<ReturnType<typeof fixture.sendChatRun>>,
  options: RunUploadOptions,
) {
  const { filename = "report.txt", contentType = "text/plain" } = options;
  const { execution, sandboxHeaders } = await fixture.runExecution(run.runId);
  const bearer = `Bearer ${okouTokenFromExecution(execution)}`;
  // Public organization-less uploads may later be attached to a run.
  createRouteMocks(context).clerk.session(actor.userId, null);
  const prepared = await accept(
    setupApp({ context, routes: uploadsPrepareRoutes })(
      uploadsContract,
    ).prepare({
      headers: { authorization: "Bearer clerk-session" },
      body: {
        filename,
        contentType,
        size: 7,
        purpose: "artifact",
      },
    }),
    [200],
  );
  if (!("uploadUrl" in prepared.body)) {
    throw new Error("Expected a single-part upload");
  }
  const { uploadUrl, uploadHeaders } = prepared.body;
  const put = async () => {
    const response = await fetch(uploadUrl, {
      method: "PUT",
      headers: {
        ...uploadHeaders,
        "Content-Type": prepared.body.contentType,
      },
      body: "content",
    });
    expect(response.status).toBe(200);
  };
  if (options.upload !== false) {
    await put();
  }
  return {
    actor,
    run,
    bearer,
    sandboxHeaders,
    prepared: prepared.body,
    storageKey: `artifacts${new URL(prepared.body.url).pathname}`,
    put,
  };
}

test("keeps one file identity and captured owner across concurrent completion and replay", async () => {
  const upload = await executionUpload();
  const complete = (contentType = "text/plain") => {
    return chat.completeUploadWithBearer(
      upload.bearer,
      { id: upload.prepared.id, contentType },
      [200],
    );
  };

  // Both first completions must reach object storage before either can publish.
  const bothHeads = createDeferredPromise<void>(context.signal);
  const send = context.mocks.s3.send.getMockImplementation()!;
  let headCount = 0;
  context.mocks.s3.send.mockImplementation(async (command) => {
    if (
      command instanceof HeadObjectCommand &&
      command.input.Key === upload.storageKey
    ) {
      headCount += 1;
      if (headCount === 2) {
        bothHeads.resolve(undefined);
      }
      await bothHeads.promise;
    }
    return await send(command);
  });
  const [first, replay] = await Promise.all([complete(), complete()]);
  context.mocks.s3.send.mockImplementation(send);
  expect(first.body).toStrictEqual({
    id: upload.prepared.id,
    filename: "report.txt",
    contentType: "text/plain",
    size: 7,
    url: upload.prepared.url,
  });
  expect(replay.body).toStrictEqual(first.body);
  const originalCatalog = await chat.listArtifactCatalog(upload.actor, {
    chatThreadId: upload.run.threadId,
  });
  const artifactId = originalCatalog.artifacts[0]?.id;
  if (!artifactId) {
    throw new Error("Expected the completed artifact in the owner's catalog");
  }
  const originalDetail = await chat.getArtifactCatalogEntry(
    upload.actor,
    artifactId,
  );
  if (originalDetail.kind !== "file") {
    throw new Error("Expected an uploaded file artifact");
  }
  expect(originalDetail.file).toMatchObject({
    id: upload.prepared.id,
    filename: "report.txt",
    size: 7,
    contentType: "text/plain",
  });

  // The public alias fixes the content type. A rejected alias change must not
  // alter the published file metadata.
  await chat.completeUploadWithBearer(
    upload.bearer,
    { id: upload.prepared.id, contentType: "text/markdown" },
    [500],
  );
  await expect(
    chat.getArtifactCatalogEntry(upload.actor, artifactId),
  ).resolves.toMatchObject({
    file: { size: 7, contentType: "text/plain" },
  });
  expect((await complete()).body).toStrictEqual(first.body);
  const catalog = await chat.listArtifactCatalog(upload.actor, {
    chatThreadId: upload.run.threadId,
  });
  expect(catalog.artifacts).toMatchObject([
    { id: artifactId, title: "report.txt", kind: "file" },
  ]);
  expect(catalog.artifacts).toHaveLength(1);
  await expect(
    chat.getArtifactCatalogEntry(upload.actor, artifactId),
  ).resolves.toMatchObject({
    file: {
      id: originalDetail.file.id,
      size: 7,
      url: upload.prepared.url,
      previewImageUrl: null,
    },
  });
  for (const outsider of [
    bdd.user(),
    bdd.user({ orgId: upload.actor.orgId }),
  ]) {
    await chat.requestArtifactCatalogEntry(outsider, artifactId, [404]);
    expect((await chat.listArtifactCatalog(outsider)).artifacts).toStrictEqual(
      [],
    );
  }
});

test("records late completion through the issued token", async () => {
  const upload = await executionUpload();
  await fixture.completeChatRunOk(upload.run.runId, upload.sandboxHeaders);
  await flushWaitUntilForTest();
  await chat.completeUploadWithBearer(
    upload.bearer,
    { id: upload.prepared.id },
    [200],
  );
  const catalog = await chat.listArtifactCatalog(upload.actor);
  expect(catalog.artifacts).toMatchObject([{ title: "report.txt" }]);
  expect(catalog.artifacts).toHaveLength(1);
});

test("leaves an unavailable upload absent and permits completion after the object arrives", async () => {
  const upload = await executionUpload({ upload: false });
  await chat.completeUploadWithBearer(
    upload.bearer,
    { id: upload.prepared.id },
    [404],
  );
  expect(
    (await chat.listArtifactCatalog(upload.actor)).artifacts,
  ).toStrictEqual([]);
  await upload.put();
  await chat.completeUploadWithBearer(
    upload.bearer,
    { id: upload.prepared.id },
    [200],
  );
  expect(
    (await chat.listArtifactCatalog(upload.actor)).artifacts,
  ).toMatchObject([{ title: "report.txt", kind: "file" }]);
});

test("publishes a PowerPoint upload in the artifact catalog", async () => {
  const contentType =
    "application/vnd.openxmlformats-officedocument.presentationml.presentation";
  const upload = await executionUpload({
    filename: "deck.pptx",
    contentType,
  });
  const file = await chat.completeUploadWithBearer(
    upload.bearer,
    { id: upload.prepared.id },
    [200],
  );
  expect(file.body).toStrictEqual({
    id: upload.prepared.id,
    filename: "deck.pptx",
    contentType,
    size: 7,
    url: upload.prepared.url,
  });
  await expect(
    chat.listArtifactCatalog(upload.actor, {
      chatThreadId: upload.run.threadId,
    }),
  ).resolves.toMatchObject({
    artifacts: [{ title: "deck.pptx", kind: "presentation" }],
  });
});
