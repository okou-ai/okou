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

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const fixture = createChatEventsFixture(context);

async function executionUpload(options: { readonly stage?: boolean } = {}) {
  const actor = bdd.user();
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  const owner = await fixture.entitledNativeChatActor(actor);
  const run = await fixture.sendChatRun(actor, {
    prompt: "Publish an uploaded report",
  });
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
        filename: "report.txt",
        contentType: "text/plain",
        size: 7,
        purpose: "artifact",
      },
    }),
    [200],
  );
  const storage = fixture.chatCallbacks.acceptChatObjectStorage();
  const object = {
    bucket: "test-user-artifacts",
    key: `artifacts${new URL(prepared.body.url).pathname}`,
    size: 7,
    contentType: "text/plain",
    metadata: {
      "artifact-id": prepared.body.id,
      filename: "report.txt",
      "public-brand": "okou",
      "user-id": encodeURIComponent(actor.userId),
    },
  };
  let staged = false;
  const stage = (size: number) => {
    object.size = size;
    if (!staged) {
      storage.addObject(object);
      staged = true;
    }
  };
  if (options.stage !== false) {
    stage(7);
  }
  return {
    actor,
    owner,
    run,
    bearer,
    sandboxHeaders,
    prepared: prepared.body,
    storageKey: object.key,
    stage,
  };
}

test("keeps one file identity and captured owner across concurrent replay and metadata updates", async () => {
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

  upload.stage(19);
  // The public alias fixes the content type. A rejected alias change must not
  // publish the new file metadata; a replay with the original type can update it.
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
  const updated = await complete();
  expect(updated.body).toMatchObject({
    size: 19,
    contentType: "text/plain",
  });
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
      size: 19,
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
  const upload = await executionUpload({ stage: false });
  await chat.completeUploadWithBearer(
    upload.bearer,
    { id: upload.prepared.id },
    [404],
  );
  expect(
    (await chat.listArtifactCatalog(upload.actor)).artifacts,
  ).toStrictEqual([]);
  upload.stage(7);
  await chat.completeUploadWithBearer(
    upload.bearer,
    { id: upload.prepared.id },
    [200],
  );
  expect(
    (await chat.listArtifactCatalog(upload.actor)).artifacts,
  ).toMatchObject([{ title: "report.txt", kind: "file" }]);
});
