import { parsePresentationDelivery } from "@okouai/api-contracts/contracts/presentation-delivery";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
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
const staffOrgId = "org_3ANttyrbWYJk6JKRSTRLEsbsDLe";

interface RunUploadOptions {
  readonly orgId?: string;
  readonly switchOverride?: boolean;
  readonly stage?: boolean;
  readonly filename?: string;
  readonly contentType?: string;
}

async function executionUpload(options: RunUploadOptions = {}) {
  const actor = bdd.user({ orgId: options.orgId });
  createRouteMocks(context).clerk.session(actor.userId, actor.orgId);
  await fixture.entitledNativeChatActor(actor);
  if (options.switchOverride !== undefined) {
    await setPresentationDeliverySwitch(actor, options.switchOverride);
  }
  const run = await fixture.sendChatRun(actor, {
    prompt: "Publish an uploaded report",
  });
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
  const storage = fixture.chatCallbacks.acceptChatObjectStorage();
  const object = {
    bucket: "test-user-artifacts",
    key: `artifacts${new URL(prepared.body.url).pathname}`,
    size: 7,
    contentType,
    metadata: {
      "artifact-id": prepared.body.id,
      filename,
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

async function setPresentationDeliverySwitch(
  actor: ReturnType<typeof bdd.user>,
  enabled: boolean,
) {
  if (!actor.orgId) {
    throw new Error("Expected a workspace for the PowerPoint experiment");
  }
  await updateFeatureSwitchesForUser(
    context,
    { ...actor, orgId: actor.orgId },
    {
      [FeatureSwitchKey.PresentationDeliveryActions]: enabled,
    },
  );
}

test.each([
  { audience: "staff default", orgId: staffOrgId, enabled: false },
  {
    audience: "staff opted out",
    orgId: staffOrgId,
    switchOverride: false,
    enabled: false,
  },
  {
    audience: "staff opted in",
    orgId: staffOrgId,
    switchOverride: true,
    enabled: true,
  },
  {
    audience: "external with an override",
    switchOverride: true,
    enabled: false,
  },
])(
  "publishes the PowerPoint and gates its receipt and upload guidance for $audience",
  async ({ orgId, switchOverride, enabled }) => {
    const upload = await executionUpload({
      orgId,
      switchOverride,
      filename: "deck.pptx",
      contentType:
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    });
    const { execution } = await fixture.runExecution(upload.run.runId);
    expect(
      execution.appendSystemPrompt?.includes("--presentation-output"),
    ).toBe(enabled);
    await fixture.completeChatRunOk(upload.run.runId, upload.sandboxHeaders);
    await flushWaitUntilForTest();
    const complete = () => {
      return chat.completeUploadWithBearer(
        upload.bearer,
        { id: upload.prepared.id, presentationOutput: { kind: "deck" } },
        [200],
      );
    };
    const unmarked = await chat.completeUploadWithBearer(
      upload.bearer,
      { id: upload.prepared.id },
      [200],
    );
    const file = await complete();
    expect(file.body).toStrictEqual(unmarked.body);
    expect((await complete()).body).toStrictEqual(file.body);
    expect(file.body).toStrictEqual({
      id: upload.prepared.id,
      filename: "deck.pptx",
      contentType:
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      size: 7,
      url: upload.prepared.url,
    });
    await expect(chat.listArtifactCatalog(upload.actor)).resolves.toMatchObject(
      {
        artifacts: [{ title: "deck.pptx", kind: "presentation" }],
      },
    );

    const page = await chat.listThreadEvents(upload.actor, upload.run.threadId);
    const presentations = page.events.flatMap((event) => {
      if (
        event.eventType !== "output.followups" ||
        event.runId !== upload.run.runId
      ) {
        return [];
      }
      const receipt = parsePresentationDelivery(event.content);
      return receipt ? [receipt] : [];
    });
    expect(presentations).toStrictEqual(
      enabled
        ? [
            {
              fileId: upload.prepared.id,
              filename: "deck.pptx",
              url: upload.prepared.url,
              completedActions: [],
            },
          ]
        : [],
    );
  },
);

test("records notes on a new deck and exports a video from that exact version", async () => {
  const contentType =
    "application/vnd.openxmlformats-officedocument.presentationml.presentation";
  const initial = await executionUpload({
    orgId: staffOrgId,
    switchOverride: true,
    filename: "deck.pptx",
    contentType,
  });
  const { actor } = initial;
  const { threadId } = initial.run;
  await chat.completeUploadWithBearer(
    initial.bearer,
    { id: initial.prepared.id, presentationOutput: { kind: "deck" } },
    [200],
  );
  await fixture.completeChatRunOk(initial.run.runId, initial.sandboxHeaders);
  await flushWaitUntilForTest();

  const receipt = async (runId: string) => {
    const page = await chat.listThreadEvents(actor, threadId);
    for (const event of page.events) {
      if (event.eventType === "output.followups" && event.runId === runId) {
        const delivery = parsePresentationDelivery(event.content);
        if (delivery) {
          return { eventId: event.id, delivery };
        }
      }
    }
    throw new Error("Expected a PowerPoint delivery receipt");
  };

  const source = await receipt(initial.run.runId);
  const editRun = await fixture.sendChatRun(actor, {
    threadId,
    prompt: "Add speaker notes.",
  });
  const edit = await prepareRunFile(actor, editRun, {
    filename: "deck-notes.pptx",
    contentType,
  });
  await chat.completeUploadWithBearer(
    edit.bearer,
    {
      id: edit.prepared.id,
      presentationOutput: {
        kind: "action",
        action: "notes",
        sourceEventId: source.eventId,
      },
    },
    [200],
  );
  await fixture.completeChatRunOk(editRun.runId, edit.sandboxHeaders);
  await flushWaitUntilForTest();
  const edited = await receipt(editRun.runId);
  expect(edited.delivery).toMatchObject({
    fileId: edit.prepared.id,
    completedActions: ["notes"],
    sourceEventId: source.eventId,
  });

  const videoRun = await fixture.sendChatRun(actor, {
    threadId,
    prompt: "Convert the edited deck to video.",
  });
  const video = await prepareRunFile(actor, videoRun, {
    filename: "deck.mp4",
    contentType: "video/mp4",
  });
  await chat.completeUploadWithBearer(
    video.bearer,
    {
      id: video.prepared.id,
      presentationOutput: {
        kind: "action",
        action: "video",
        sourceEventId: edited.eventId,
      },
    },
    [200],
  );
  await fixture.completeChatRunOk(videoRun.runId, video.sandboxHeaders);
  await flushWaitUntilForTest();
  const converted = await receipt(videoRun.runId);
  expect(converted.delivery).toStrictEqual({
    ...edited.delivery,
    completedActions: ["notes", "video"],
    sourceEventId: edited.eventId,
  });
});
