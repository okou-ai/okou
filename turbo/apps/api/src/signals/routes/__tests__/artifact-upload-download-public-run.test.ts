import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { artifactDownloadsContract } from "@okouai/api-contracts/contracts/artifact-downloads";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { artifactAccessRoutes } from "../artifact-access";
import { artifactDownloadRoutes } from "../artifact-downloads";
import { artifactReferenceRoutes } from "../artifact-references";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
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

async function paidScene() {
  const member = await publicChatActor(context);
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
  const scoped = { ...actor, orgId: actor.orgId };
  const owner = publicRunOwner(context, actor, {
    continueAcceptedOperations: true,
    afterRuns() {
      return deleteFeatureSwitchesForUser(context, scoped);
    },
  });
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  context.mocks.ably.publish.mockResolvedValue(undefined);
  await runs.configureRunnerGroup();
  await owner.run(() => {
    return bdd.bootstrapLimitedFreeOnboarding(actor);
  });
  await updateFeatureSwitchesForUser(context, scoped, {
    [FeatureSwitchKey.FreePlanArtifactPaywall]: true,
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
  "uploads-prepare-023 requires file write capability to reserve an upload",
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
      message: expect.stringContaining("file:write"),
    });
  },
);

test(
  "uploads-complete-001 puts a Run’s finished Markdown file in the owner’s catalog",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { actor, execution } = await paidScene();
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
    const catalog = await chat.listArtifactCatalog(actor, { kind: "file" });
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
