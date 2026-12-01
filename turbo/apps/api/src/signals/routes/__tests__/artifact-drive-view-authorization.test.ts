import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactReferenceRoutes } from "../artifact-references";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGoogleDriveConnectorOAuth,
  mockGoogleDriveFilesList,
} from "./helpers/api-bdd-connectors";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const connections = createConnectorBddApi(context);
const catalog = setupApp({ context, routes: artifactCatalogRoutes })(
  artifactCatalogContract,
);
const refs = setupApp({ context, routes: artifactReferenceRoutes })(
  artifactReferencesContract,
);
const uploads = setupApp({
  context,
  routes: [...uploadsCompleteRoutes, ...uploadsPrepareRoutes],
})(uploadsContract);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

function bearer(token: string) {
  return { authorization: `Bearer ${token}` };
}

function referenceParams(url: string) {
  const reference = new URL(url, "https://app.okou.ai").pathname
    .split("/")
    .at(-1);
  if (!reference) {
    throw new Error("Expected a published artifact reference");
  }
  return { reference };
}

async function upload(
  headers: ReturnType<typeof bearer>,
  file: { filename: string; contentType: string; bytes: string },
) {
  const prepared = await accept(
    uploads.prepare({
      headers,
      body: {
        filename: file.filename,
        contentType: file.contentType,
        size: Buffer.byteLength(file.bytes),
        purpose: "artifact",
      },
    }),
    [200],
  );
  if (!("uploadUrl" in prepared.body)) {
    throw new Error("Expected a direct object upload");
  }
  const staged = prepared.body;
  const stored = await fetch(staged.uploadUrl, {
    method: "PUT",
    headers: staged.uploadHeaders,
    body: file.bytes,
  });
  expect(stored.status).toBe(200);
  const completed = await accept(
    uploads.complete({
      headers,
      body: { id: staged.id, contentType: staged.contentType },
    }),
    [200],
  );
  return { params: referenceParams(completed.body.url), fileId: staged.id };
}

async function connectDrive(actor: ApiTestUser, label: string) {
  const email = `${label}@example.test`;
  mockGoogleDriveConnectorOAuth({
    userInfo: { id: label, email, name: label },
  });
  const started = await connections.startOauth(actor, "google-drive", "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Google Drive OAuth state");
  }
  const result = await connections.completeOauthCallbackResult("google-drive", {
    code: label,
    state,
  });
  expect(result.body.status).toBe("success");
}

async function runCsv() {
  const owner = await publicChatActor(context, {
    optionalEnvironmentNames: [
      "GOOGLE_OAUTH_CLIENT_ID",
      "GOOGLE_OAUTH_CLIENT_SECRET",
    ],
  });
  const { actor } = owner;
  installSharedThreadStorage(context);
  const run = await owner.sendChatRun(actor, {
    prompt: "Create the attendance spreadsheet.",
  });
  const execution = await owner.executionInput(run.runId);
  const oldHeaders = bearer(okouTokenFromExecution(execution));
  const file = await upload(oldHeaders, {
    filename: "report.csv",
    contentType: "text/csv",
    bytes: "Name,Attendance\nAda,12\n",
  });
  const entry = await accept(
    refs.ownerArtifact({ headers: session(actor), params: file.params }),
    [200],
  );
  return {
    owner,
    actor,
    run,
    oldHeaders,
    artifactId: entry.body.artifactId,
    fileId: file.fileId,
  };
}

test(
  "artifact-catalog-drive-004 denies a private Drive detail before contacting the provider",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await runCsv();
    await scene.owner.run(() => {
      return connectDrive(scene.actor, "report-owner");
    });
    const peer = bdd.user({ orgId: scene.actor.orgId, orgRole: "org:member" });
    const outsider = bdd.user();
    const peerChat = await chat.createThread(peer, { title: "Peer's notes" });
    const provider = mockGoogleDriveFilesList(() => {
      return {
        status: 200,
        files: [],
      };
    });
    const params = { artifactId: scene.artifactId };
    for (const thread of [
      peerChat.id,
      "00000000-0000-4000-8000-000000000000",
    ]) {
      const denied = await accept(
        catalog.get({
          headers: session(scene.actor),
          params,
          query: { chatThreadId: thread },
        }),
        [404],
      );
      expect(denied.body.error.code).toBe("NOT_FOUND");
    }
    await accept(
      catalog.get({
        headers: session(peer),
        params,
        query: { chatThreadId: peerChat.id },
      }),
      [404],
    );
    await accept(
      catalog.get({
        headers: session(outsider),
        params,
        query: { chatThreadId: scene.run.threadId },
      }),
      [404],
    );
    expect(provider.queries).toStrictEqual([]);
  },
);
