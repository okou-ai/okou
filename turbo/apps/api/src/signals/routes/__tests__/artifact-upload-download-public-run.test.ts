import { CopyObjectCommand, GetObjectCommand } from "@aws-sdk/client-s3";
import { randomUUID } from "node:crypto";
import { sharedThreadsContract } from "@okouai/api-contracts/contracts/shared-threads";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactDownloadRoutes } from "../artifact-downloads";
import { artifactReferenceRoutes } from "../artifact-references";
import { sharedThreadRoutes } from "../shared-threads";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { webFileUrlRoutes } from "../web-file-url";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import {
  taskProgress,
  useCreationRewards,
} from "./helpers/get-started-progress";
import { publicChatActor } from "./helpers/public-chat-actor";
import { completePublicClaudeRun } from "./helpers/public-native-run";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const chat = createChatFilesBddApi(context);
const uploads = setupApp({
  context,
  routes: [...uploadsPrepareRoutes, ...uploadsCompleteRoutes],
})(uploadsContract);
const download = setupApp({ context, routes: artifactDownloadRoutes })(
  artifactDownloadsContract,
);
const references = setupApp({ context, routes: artifactReferenceRoutes })(
  artifactReferencesContract,
);
const access = setupApp({ context, routes: artifactAccessRoutes })(
  artifactAccessContract,
);
const pdfContents = "%PDF-1.4\nRelease approval report\n";
const pdfRequest = Object.freeze({
  filename: "report.pdf",
  contentType: "application/pdf",
  size: Buffer.byteLength(pdfContents),
  purpose: "artifact" as const,
});

function bearer(token: string) {
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: false,
  });
  return { authorization: `Bearer ${token}` };
}

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function paidScene(actor?: ApiTestUser) {
  const member = await publicChatActor(context, { actor });
  installSharedThreadStorage(context);
  const sent = await member.sendChatRun(member.actor, {
    prompt: "Review the release approval report",
  });
  const execution = await member.executionInput(sent.runId);
  return { actor: member.actor, execution, threadId: sent.threadId };
}

async function freeScene() {
  mockEnv("OKOU_API_BACKEND_URL", "https://api.okou.ai");
  const actor = bdd.user();
  if (!actor.orgId) {
    throw new Error("Expected a workspace member");
  }
  const owner = publicRunOwner(context, actor, {
    continueAcceptedOperations: true,
  });
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  context.mocks.ably.publish.mockResolvedValue(undefined);
  await runs.configureRunnerGroup();
  await owner.run(() => {
    return bdd.bootstrapLimitedFreeOnboarding(actor);
  });
  installSharedThreadStorage(context);
  const sent = await owner.run(() => {
    return chat.sendAndLaunch(actor, {
      prompt: "Review the release approval report",
    });
  });
  const execution = await owner.run(async () => {
    const input = await runs.executionInput(sent.runId);
    owner.rememberExecution(sent.runId, input.sandboxToken);
    return input;
  });
  return { actor, execution };
}

function params(url: string) {
  const reference = new URL(url, "http://localhost:3002").pathname
    .split("/")
    .at(-1);
  if (!reference) {
    throw new Error("API did not return an artifact reference");
  }
  return { reference };
}

async function prepare(request: Parameters<typeof uploads.prepare>[0]) {
  const response = await accept(uploads.prepare(request), [200]);
  if (!("uploadUrl" in response.body)) {
    throw new Error("Expected a direct upload URL");
  }
  return response.body;
}

async function store(
  staged: Awaited<ReturnType<typeof prepare>>,
  body: string,
) {
  const result = await fetch(staged.uploadUrl, {
    method: "PUT",
    headers: staged.uploadHeaders,
    body,
  });
  expect(result.status).toBe(200);
}

async function uploadPdf(actor: ApiTestUser) {
  const staged = await prepare({ headers: session(actor), body: pdfRequest });
  await store(staged, pdfContents);
  const completed = await accept(
    uploads.complete({
      headers: session(actor),
      body: { id: staged.id, contentType: staged.contentType },
    }),
    [200],
  );
  return params(completed.body.url);
}

async function share(actor: ApiTestUser, target: ReturnType<typeof params>) {
  const owned = await accept(
    references.ownerArtifact({
      headers: session(actor),
      params: target,
    }),
    [200],
  );
  const artifact = { artifactId: owned.body.artifactId };
  const visible = await accept(
    access.updateVisibility({
      headers: session(actor),
      params: artifact,
      body: { visibility: "public" },
    }),
    [200],
  );
  if (!visible.body.shareUrl) {
    throw new Error("A public PDF must have a share URL");
  }
  return { artifact, publicReference: params(visible.body.shareUrl) };
}

function expectPdfPreview(body: {
  filename: string;
  contentType: string;
  url: string;
}) {
  expect(body).toMatchObject({
    filename: "report.pdf",
    contentType: "application/pdf",
  });
  expect(new URL(body.url).protocol).toBe("https:");
}

test(
  "uploads-prepare-004 lets an active agent reserve a direct upload",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { execution } = await paidScene();
    const upload = await prepare({
      headers: bearer(okouTokenFromExecution(execution)),
      body: { filename: "hello.txt", contentType: "text/plain", size: 5 },
    });
    expect(new URL(upload.uploadUrl).protocol).toBe("https:");
    const file = new URL(upload.url, "http://localhost:3002");
    expect(file.origin).toBe("http://localhost:3002");
    expect(file.pathname).toMatch(/^\/artifacts\/[a-z0-9]{10}\.txt$/u);
    expect(upload.id).toMatch(/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/u);
  },
);

test(
  "uploads-prepare-023 rejects a sandbox credential when reserving an upload",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { execution } = await paidScene();
    const excluded = await accept(
      uploads.prepare({
        headers: bearer(execution.sandboxToken),
        body: { filename: "hello.txt", contentType: "text/plain", size: 5 },
      }),
      [403],
    );
    expect(excluded.body.error).toMatchObject({
      code: "FORBIDDEN",
      message: expect.stringContaining("not available for sandbox tokens"),
    });
  },
);

test(
  "uploads-complete-001 keeps a Run’s Markdown and PDF as separate catalog entries on replay",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, execution } = await paidScene(
      bdd.user({ orgId: createUniqueStaffOrgIdFixture() }),
    );
    const token = okouTokenFromExecution(execution);
    const filename = "private-report.md";
    const contentType = "text/markdown; charset=utf-8";
    const content = "# Release report\n\nDeployment approved.".padEnd(
      1234,
      " ",
    );
    const staged = await prepare({
      headers: bearer(token),
      body: {
        filename,
        contentType,
        size: Buffer.byteLength(content),
        purpose: "artifact",
      },
    });
    await store(staged, content);
    const completed = await accept(
      uploads.complete({
        headers: bearer(token),
        body: { id: staged.id, contentType },
      }),
      [200],
    );
    expect(completed.body).toMatchObject({ url: staged.url, contentType });
    const pdf = await prepare({ headers: bearer(token), body: pdfRequest });
    await store(pdf, pdfContents);
    await accept(
      uploads.complete({ headers: bearer(token), body: { id: pdf.id } }),
      [200],
    );
    const replay = await accept(
      uploads.complete({ headers: bearer(token), body: { id: staged.id } }),
      [200],
    );
    expect(replay.body).toStrictEqual(completed.body);
    const catalog = await chat.listArtifactCatalog(actor, { kind: "file" });
    expect(
      catalog.artifacts
        .map((entry) => {
          return entry.title;
        })
        .sort(),
    ).toStrictEqual([filename, pdfRequest.filename]);
    const item = catalog.artifacts.find((entry) => {
      return entry.title === filename;
    });
    if (!item) {
      throw new Error(
        "The completed Markdown artifact is missing from the catalog",
      );
    }
    await expect(
      chat.getArtifactCatalogEntry(actor, item.id),
    ).resolves.toMatchObject({
      kind: "file",
      file: { filename, contentType, url: staged.url },
    });
  },
);

test(
  "artifact-downloads-001 treats a PDF as one file and withdraws its old shared download",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, execution } = await paidScene();
    const target = await uploadPdf(actor);
    const read = await accept(
      references.read({ headers: session(actor), params: target }),
      [200],
    );
    const file = await accept(
      download.download({ headers: session(actor), params: target }),
      [200],
    );
    expectPdfPreview(read.body);
    expect(file.body).toStrictEqual({ kind: "file", ...read.body });
    await accept(
      download.files({
        headers: bearer(okouTokenFromExecution(execution)),
        params: target,
      }),
      [404],
    );
    const shared = await share(actor, target);
    const outsider = bdd.user({ orgId: null });
    const publicCopy = await accept(
      download.download({
        headers: session(outsider),
        params: shared.publicReference,
      }),
      [200],
    );
    if (publicCopy.body.kind !== "file") {
      throw new Error("Expected a public PDF to resolve as one file");
    }
    expectPdfPreview(publicCopy.body);
    const contents = await fetch(publicCopy.body.url);
    expect(contents.status).toBe(200);
    await expect(contents.text()).resolves.toBe(pdfContents);
    await accept(
      access.updateVisibility({
        headers: session(actor),
        params: shared.artifact,
        body: { visibility: "private" },
      }),
      [200],
    );
    const revoked = await accept(
      download.download({
        headers: session(outsider),
        params: shared.publicReference,
      }),
      [404],
    );
    expect(revoked.body).toStrictEqual({
      error: { code: "NOT_FOUND", message: expect.any(String) },
    });
  },
);

async function exercisePdfDownloads(plan: "free" | "pro") {
  const { actor, execution } =
    plan === "pro" ? await paidScene() : await freeScene();
  const target = await uploadPdf(actor);
  const preview = await accept(
    references.resolve({
      headers: session(actor),
      params: target,
      query: {},
    }),
    [200],
  );
  expectPdfPreview(preview.body);
  if (plan === "free") {
    expect(preview.body).toMatchObject({ downloadAllowed: false });
    const guarded = new URL(preview.body.downloadUrl);
    expect(guarded.origin).toBe("https://api.okou.ai");
    expect(guarded.pathname).toBe(
      `/api/artifact-references/${target.reference}/download`,
    );
    await accept(
      download.download({ headers: session(actor), params: target }),
      [402],
    );
  } else {
    expect(preview.body.downloadAllowed).toBeUndefined();
    const downloaded = await accept(
      download.download({ headers: session(actor), params: target }),
      [200],
    );
    expect(downloaded.body).toMatchObject({
      kind: "file",
      filename: "report.pdf",
      contentType: "application/pdf",
    });
  }
  const input = await accept(
    references.resolve({
      headers: bearer(okouTokenFromExecution(execution)),
      params: target,
      query: { kind: "file" },
    }),
    [200],
  );
  expectPdfPreview(input.body);
  expect(new URL(input.body.downloadUrl).protocol).toBe("https:");
  const shared = await share(actor, target);
  const publicPreview = await accept(
    references.publicUrl({ params: shared.publicReference }),
    [200],
  );
  expect(new URL(publicPreview.body.downloadUrl).protocol).toBe("https:");
  return publicPreview.body.preview;
}

test(
  "artifact-downloads-008 keeps free workspace previews and agent inputs available",
  { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(exercisePdfDownloads("free")).resolves.toMatchObject({
      filename: "report.pdf",
      contentType: "application/pdf",
    });
  },
);

test(
  "artifact-downloads-009 lets a Pro member download the PDF previewed by their agent",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    await expect(exercisePdfDownloads("pro")).resolves.toMatchObject({
      filename: "report.pdf",
      contentType: "application/pdf",
    });
  },
);

async function storedSnapshotFile(actor: ApiTestUser, filename: string) {
  const staged = await prepare({
    headers: session(actor),
    body: { ...pdfRequest, filename },
  });
  await store(staged, pdfContents);
  const response = await accept(
    uploads.complete({
      headers: session(actor),
      body: { id: staged.id, contentType: staged.contentType },
    }),
    [200],
  );
  return { staged, file: response.body };
}

test(
  "web-file-url-007 keeps a private file inaccessible to another member's Run",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, execution } = await paidScene();
    const peer = bdd.user({ orgId: actor.orgId, orgRole: "org:member" });
    const peerOwner = publicRunOwner(context, peer);
    await runs.createPersonalModelProvider(peer, {
      type: "claude-code-oauth-token",
      secret: "bdd-personal-claude-token",
    });
    const peerRun = await peerOwner.run(() => {
      return chat.sendAndLaunch(peer, {
        prompt: "Review a different report",
        model: "claude-fable-5-1",
      });
    });
    const peerExecution = await peerOwner.executionInput(peerRun.runId);

    const contents = "Private notes for the launch review";
    const staged = await prepare({
      headers: session(actor),
      body: {
        filename: "private_notes.md",
        contentType: "text/markdown",
        size: Buffer.byteLength(contents),
        purpose: "artifact",
      },
    });
    await store(staged, contents);
    const completed = await accept(
      uploads.complete({ headers: session(actor), body: { id: staged.id } }),
      [200],
    );
    const files = setupApp({ context, routes: webFileUrlRoutes })(
      webFilesContract,
    );
    const query = { file_id: completed.body.id };
    const authorized = await accept(
      files.fileUrl({
        headers: bearer(okouTokenFromExecution(execution)),
        query,
      }),
      [200],
    );
    expect(authorized.body.publicUrl).toBeNull();
    const object = await fetch(authorized.body.url);
    expect(object.status).toBe(200);
    await expect(object.text()).resolves.toBe(contents);
    const denied = await accept(
      files.fileUrl({
        headers: bearer(okouTokenFromExecution(peerExecution)),
        query,
      }),
      [404],
    );
    expect(denied.body.error.code).toBe("NOT_FOUND");
  },
);

test(
  "shared-thread-artifacts-009 prevents an organization recipient from republishing a short artifact link",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("APP_URL", "https://app.okou.ai");
    mockEnv("PUBLIC_ARTIFACT_SHARES_BASE_URL", "https://a.okou.io");
    const recipient = await publicChatActor(context);
    const author = bdd.user({
      orgId: recipient.actor.orgId,
      orgRole: "org:member",
    });
    installSharedThreadStorage(context);
    const { file } = await storedSnapshotFile(author, "launch-plan.pdf");
    const owned = await accept(
      references.ownerArtifact({
        headers: session(author),
        params: params(file.url),
      }),
      [200],
    );
    const published = await accept(
      access.updateVisibility({
        headers: session(author),
        params: { artifactId: owned.body.artifactId },
        body: { visibility: "organization" },
      }),
      [200],
    );
    const link = published.body.shortUrl;
    if (!link) {
      throw new Error(
        "Expected a short organization link from the artifact owner",
      );
    }
    expect(published.body.visibility).toBe("organization");
    await accept(
      references.resolve({
        headers: session(recipient.actor),
        params: params(link),
        query: {},
      }),
      [200],
    );

    const sent = await recipient.sendChatRun(recipient.actor, { prompt: link });
    await recipient.executionInput(sent.runId);
    const { events } = await chat.listThreadEvents(
      recipient.actor,
      sent.threadId,
    );
    const input = events.find((event) => {
      return event.eventType === "input.prompt" && event.runId === sent.runId;
    });
    if (!input) {
      throw new Error(
        "Expected the recipient's input containing the organization link",
      );
    }
    const snapshots = setupApp({ context, routes: sharedThreadRoutes })(
      sharedThreadsContract,
    );
    await accept(
      snapshots.create({
        headers: session(recipient.actor),
        params: { threadId: sent.threadId },
        body: { eventIds: [input.id] },
      }),
      [400],
    );
    const library = await chat.listArtifactCatalog(recipient.actor, {
      chatThreadId: sent.threadId,
      kind: "shared-thread",
    });
    expect(library).toStrictEqual({ artifacts: [], nextCursor: null });
  },
);

test(
  "shared-thread-artifacts-006 preserves a Run's shared video bytes until the parent share is revoked",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("APP_URL", "https://app.okou.ai");
    mockEnv("PUBLIC_ARTIFACT_SHARES_BASE_URL", "https://a.okou.io");
    const { actor, execution, threadId } = await paidScene();
    const token = okouTokenFromExecution(execution);
    const contentType = "video/mp4";
    const filename = "demo.mp4";
    const bytes = "Original video bytes";
    const staged = await prepare({
      headers: bearer(token),
      body: {
        filename,
        contentType,
        size: Buffer.byteLength(bytes),
        purpose: "artifact",
      },
    });
    await store(staged, bytes);
    const source = await accept(
      uploads.complete({
        headers: bearer(token),
        body: { id: staged.id, contentType },
      }),
      [200],
    );
    await completePublicClaudeRun(
      context,
      { threadId, runId: execution.runId },
      bearer(execution.sandboxToken),
      source.body.url,
    );

    const [sourceChat, library] = await Promise.all([
      chat.listThreadEvents(actor, threadId),
      chat.listArtifactCatalog(actor, { chatThreadId: threadId }),
    ]);
    const message = sourceChat.events.find((event) => {
      return (
        event.eventType === "output.message" && event.runId === execution.runId
      );
    });
    const [video] = library.artifacts;
    if (!message || !video) {
      throw new Error(
        "Expected both the Run's video catalog entry and its Chat message",
      );
    }
    expect(library.artifacts).toStrictEqual([
      expect.objectContaining({ id: video.id, kind: "file", title: filename }),
    ]);
    const videoDetail = await chat.getArtifactCatalogEntry(actor, video.id);
    expect(videoDetail).toMatchObject({ file: { filename, contentType } });

    const snapshots = setupApp({ context, routes: sharedThreadRoutes })(
      sharedThreadsContract,
    );
    const shared = await accept(
      snapshots.create({
        headers: session(actor),
        params: { threadId },
        body: { eventIds: [message.id] },
      }),
      [201],
    );
    const shareParams = { id: shared.body.id };
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const read = await accept(snapshots.get({ params: shareParams }), [200]);
    expect(read.body.messages).toHaveLength(1);
    const link = read.body.messages[0]?.content;
    if (!link) {
      throw new Error("Expected a shared video link");
    }
    const snapshot = params(link);
    const [resolved, publicView] = await Promise.all([
      accept(references.resolve({ params: snapshot, query: {} }), [200]),
      accept(references.publicUrl({ params: snapshot }), [200]),
    ]);
    expect(resolved.headers.get("cache-control")).toBe("private, no-store");
    expect(publicView.body).toMatchObject({
      downloadUrl: resolved.body.downloadUrl,
      preview: { filename, contentType },
      sharedThreadSnapshot: true,
    });
    const path = new URL(resolved.body.downloadUrl).pathname;
    expect(path).toContain(`/thread-shares/${shareParams.id}/`);
    const downloadRequest = context.mocks.s3.getSignedUrl.mock.calls
      .map(([, command]) => {
        return command;
      })
      .find((command) => {
        return (
          command instanceof GetObjectCommand &&
          command.input.Key &&
          path.endsWith(command.input.Key) &&
          command.input.ResponseContentDisposition
        );
      });
    expect(downloadRequest).toMatchObject({
      input: {
        ResponseContentDisposition: "attachment; filename*=UTF-8''demo.mp4",
        ResponseCacheControl: "private, no-store",
      },
    });

    await store(staged, "Revised source video");
    const changed = await fetch(resolved.body.downloadUrl);
    expect(changed.status).toBe(200);
    await expect(changed.text()).resolves.toBe(bytes);
    const catalog = setupApp({ context, routes: artifactCatalogRoutes })(
      artifactCatalogContract,
    );
    const deletedSource = await accept(
      catalog.delete({
        headers: session(actor),
        params: { artifactId: video.id },
      }),
      [200],
    );
    expect(deletedSource.body).toStrictEqual({ deleted: true });
    await accept(
      references.publicUrl({ params: params(source.body.url) }),
      [404],
    );
    const afterRemoval = await fetch(resolved.body.downloadUrl);
    expect(afterRemoval.status).toBe(200);
    await expect(afterRemoval.text()).resolves.toBe(bytes);

    await accept(
      snapshots.delete({ headers: session(actor), params: shareParams }),
      [204],
    );
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    await Promise.all([
      accept(references.resolve({ params: snapshot, query: {} }), [404]),
      accept(references.publicUrl({ params: snapshot }), [404]),
    ]);
  },
);

test(
  "shared-thread-artifacts-001 snapshots only the selected message's file and keeps its bytes",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("APP_URL", "https://app.okou.ai");
    mockEnv("PUBLIC_ARTIFACT_SHARES_BASE_URL", "https://a.okou.io");
    const ownedThread: { id?: string } = {};
    const owner = await publicChatActor(context, {
      async beforeRuns(actor) {
        if (ownedThread.id) {
          await chat.deleteThread(actor, ownedThread.id);
        }
      },
    });
    const { actor } = owner;
    installSharedThreadStorage(context);
    const [selectedFile, otherFile] = await Promise.all([
      storedSnapshotFile(actor, "selected.pdf"),
      storedSnapshotFile(actor, "omitted.pdf"),
    ]);

    const prompt = `Read ${selectedFile.file.url} and ${selectedFile.file.url}`;
    const sent = await owner.sendChatRun(actor, { prompt, model: owner.model });
    ownedThread.id = sent.threadId;
    await owner.executionInput(sent.runId);
    const omittedPrompt = `Keep private: ${otherFile.file.url}`;
    const omittedId = randomUUID();
    await owner.requestSendEvent(
      actor,
      {
        threadId: sent.threadId,
        clientEventId: omittedId,
        prompt: omittedPrompt,
      },
      [201],
    );
    const source = await chat.listThreadEvents(actor, sent.threadId);
    const message = source.events.find((event) => {
      return event.eventType === "input.prompt" && event.runId === sent.runId;
    });
    if (!message) {
      throw new Error("Expected a Run input in the source Chat");
    }
    expect(source.events).toContainEqual(
      expect.objectContaining({ id: omittedId }),
    );

    const snapshots = setupApp({ context, routes: sharedThreadRoutes })(
      sharedThreadsContract,
    );
    const created = await accept(
      snapshots.create({
        headers: session(actor),
        params: { threadId: sent.threadId },
        body: { eventIds: [message.id] },
      }),
      [201],
    );
    const copies = context.mocks.s3.send.mock.calls.flatMap(([command]) => {
      return command instanceof CopyObjectCommand
        ? [command.input.CopySource]
        : [];
    });
    expect(copies).toStrictEqual([
      expect.stringContaining(selectedFile.file.id),
    ]);

    await store(selectedFile.staged, pdfContents.replace("Release", "Revised"));
    context.mocks.clerk.authenticateRequest.mockResolvedValue({
      isAuthenticated: false,
    });
    const id = created.body.id;
    const [read, meta] = await Promise.all([
      accept(snapshots.get({ params: { id } }), [200]),
      accept(snapshots.meta({ params: { id } }), [200]),
    ]);
    expect(meta.headers.get("cache-control")).toBe("no-store");
    expect(read.body.messages).toHaveLength(1);
    const link = read.body.messages[0]?.content.split(" ")[1];
    if (!link) {
      throw new Error("Expected the shared message's snapshot URL");
    }
    expect(read.body.messages[0]?.content).toBe(`Read ${link} and ${link}`);
    expect(link).not.toBe(selectedFile.file.url);
    const snapshotUrl = new URL(link);
    expect(snapshotUrl.origin).toBe("https://app.okou.ai");
    expect(snapshotUrl.pathname).toMatch(/^\/artifacts\/[a-z0-9]{10}\.pdf$/u);
    expect(snapshotUrl.search).toBe("");
    expect(snapshotUrl.hash).toBe("");

    const resolved = await accept(
      references.resolve({
        params: params(link),
        query: {},
      }),
      [200],
    );
    const [copy, sourceAfter, original] = await Promise.all([
      fetch(resolved.body.url),
      chat.listThreadEvents(actor, sent.threadId),
      accept(
        references.ownerArtifact({
          headers: session(actor),
          params: params(selectedFile.file.url),
        }),
        [200],
      ),
    ]);
    expect(copy.status).toBe(200);
    await expect(copy.text()).resolves.toBe(pdfContents);
    expect(sourceAfter.events).toContainEqual(
      expect.objectContaining({
        id: message.id,
        userMessage: expect.objectContaining({
          parts: expect.arrayContaining([
            expect.objectContaining({ type: "text", text: prompt }),
          ]),
        }),
      }),
    );
    const visibility = await accept(
      access.getVisibility({
        headers: session(actor),
        params: { artifactId: original.body.artifactId },
      }),
      [200],
    );
    expect(visibility.body.visibility).toBe("private");
  },
);

test("counts the first presentation delivered by a run once across upload retries", async () => {
  const { actor, execution } = await paidScene();
  const token = okouTokenFromExecution(execution);
  useCreationRewards(context);
  const staged = await prepare({
    headers: bearer(token),
    body: {
      ...pdfRequest,
      filename: "slides.pptx",
      contentType:
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    },
  });
  await store(staged, pdfContents);
  for (let attempt = 0; attempt < 2; attempt++) {
    await accept(
      uploads.complete({
        headers: bearer(token),
        body: { id: staged.id, contentType: staged.contentType },
      }),
      [200],
    );
  }
  await expect(
    taskProgress(context, actor, "presentation"),
  ).resolves.toMatchObject({
    completedCount: 1,
    canEarnMore: false,
    rewardAmount: 200,
  });
  await expect(taskProgress(context, actor, "website")).resolves.toMatchObject({
    completedCount: 0,
  });
});
