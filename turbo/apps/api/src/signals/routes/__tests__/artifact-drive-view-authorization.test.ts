import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactGoogleDriveContract } from "@okouai/api-contracts/contracts/artifact-google-drive";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { artifactCatalogRoutes } from "../artifact-catalog";
import { artifactReferenceRoutes } from "../artifact-references";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatThreadsArtifactsSyncRoutes } from "../chat-threads-artifacts-sync";
import { connectorAccountRoutes } from "../connector-accounts";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGoogleDriveArtifactUpload,
  mockGoogleDriveConnectorOAuth,
  mockGoogleDriveFilesList,
} from "./helpers/api-bdd-connectors";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const runSelections = createRunConnectorSelectionHelper(context);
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
const driveUploads = setupApp({
  context,
  routes: chatThreadsArtifactsSyncRoutes,
})(artifactGoogleDriveContract);
const connectorAccounts = setupApp({
  context,
  routes: connectorAccountRoutes,
})(connectorAccountsContract);
const connectorAccess = setupApp({
  context,
  routes: chatConnectorAccessRoutes,
})(chatConnectorAccessContract);
const DRIVE_TARGET = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "google-drive" as const,
});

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

async function connectDrive(
  actor: ApiTestUser,
  label: string,
  connectorSlug = "google-drive",
  grantedScope?: string,
) {
  const email = `${label}@example.test`;
  mockGoogleDriveConnectorOAuth({
    userInfo: { id: label, email, name: label },
    grantedScope,
  });
  const started = await connections.startOauth(actor, connectorSlug, "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Google Drive OAuth state");
  }
  const result = await connections.completeOauthCallbackResult(connectorSlug, {
    code: label,
    state,
  });
  expect(result.body.status).toBe("success");
  const receipt = await accept(
    connectorAccounts.oauthCompletion({
      headers: session(actor),
      params: { attemptId: started.oauthAttemptId },
      query: { kind: "builtin", connectorSlug },
    }),
    [200],
  );
  return receipt.body.connectionId;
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

test("artifact-catalog-drive-002 (1/3) uses the view thread's selected Drive account for detail sync and upload while rejecting the unselected default account", async () => {
  const actor = bdd.user();
  installSharedThreadStorage(context);
  const file = await upload(session(actor), {
    filename: "report.csv",
    contentType: "text/csv",
    bytes: "Name,Attendance\nAda,12\n",
  });
  const entry = await accept(
    refs.ownerArtifact({ headers: session(actor), params: file.params }),
    [200],
  );
  const defaultId = await connectDrive(actor, "default-drive");
  const selectedId = await connectDrive(actor, "selected-drive");
  expect(selectedId).not.toBe(defaultId);

  const viewChat = await chat.createThread(actor, {
    title: "Selected Drive View",
  });
  await runSelections.select(actor, viewChat.id, {
    target: DRIVE_TARGET,
    connectionId: selectedId,
  });

  const listMock = mockGoogleDriveFilesList(() => {
    return {
      status: 200,
      files: [
        {
          id: "drive-synced-csv",
          name: "report.csv",
          mimeType: "text/csv",
          webViewLink: "https://drive.google.com/file/d/drive-synced-csv/view",
          appProperties: {
            vm0Artifact: "true",
            vm0FileId: file.fileId,
          },
        },
      ],
    };
  });

  const detail = await accept(
    catalog.get({
      headers: session(actor),
      params: { artifactId: entry.body.artifactId },
      query: { chatThreadId: viewChat.id },
    }),
    [200],
  );
  expect(detail.body).toMatchObject({
    id: entry.body.artifactId,
    googleDriveConnectionId: selectedId,
    googleDriveSync: {
      status: "synced",
      id: "drive-synced-csv",
      name: "report.csv",
    },
  });
  expect(listMock.authorizationHeaders).toStrictEqual([
    "Bearer drive-access-selected-drive",
  ]);
  expect(listMock.queries[0]).toContain(
    `appProperties has { key='vm0FileId' and value='${file.fileId}' }`,
  );

  const uploadMock = mockGoogleDriveArtifactUpload({
    id: "drive-never-uploaded",
    name: "report.csv",
  });

  // Requesting the unselected default account for this view thread is denied before calling Drive.
  const wrongAccount = await accept(
    driveUploads.uploadFromChat({
      headers: session(actor),
      params: { artifactId: entry.body.artifactId },
      body: {
        chatThreadId: viewChat.id,
        connectionId: defaultId,
        mode: "original",
      },
    }),
    [400],
  );
  expect(wrongAccount.body.error.code).toBe("BAD_REQUEST");
  expect(uploadMock.authorizationHeaders).toStrictEqual([]);
});

test("artifact-catalog-drive-002 (2/3) blocks detail sync and chat uploads when the view thread's Drive account is denied or disconnected", async () => {
  const actor = bdd.user();
  installSharedThreadStorage(context);
  const file = await upload(session(actor), {
    filename: "report.csv",
    contentType: "text/csv",
    bytes: "Name,Attendance\nAda,12\n",
  });
  const entry = await accept(
    refs.ownerArtifact({ headers: session(actor), params: file.params }),
    [200],
  );
  const accountId = await connectDrive(actor, "denied-or-disconnected-drive");
  const viewChat = await chat.createThread(actor, {
    title: "Unavailable Drive View",
  });

  await accept(
    connectorAccess.updateAccountPolicy({
      headers: session(actor),
      params: { connectionId: accountId },
      body: { target: DRIVE_TARGET, policy: "deny" },
    }),
    [200],
  );

  const listMock = mockGoogleDriveFilesList(() => {
    return { status: 200, files: [] };
  });
  const uploadMock = mockGoogleDriveArtifactUpload({
    id: "drive-never-uploaded",
    name: "report.csv",
  });

  const deniedDetail = await accept(
    catalog.get({
      headers: session(actor),
      params: { artifactId: entry.body.artifactId },
      query: { chatThreadId: viewChat.id },
    }),
    [200],
  );
  expect(deniedDetail.body).toMatchObject({
    id: entry.body.artifactId,
    googleDriveSync: {
      status: "disconnected",
      recovery: { action: "unavailable" },
    },
  });
  const deniedUpload = await accept(
    driveUploads.uploadFromChat({
      headers: session(actor),
      params: { artifactId: entry.body.artifactId },
      body: { chatThreadId: viewChat.id, mode: "original" },
    }),
    [400],
  );
  expect(deniedUpload.status).toBe(400);

  await accept(
    connectorAccounts.delete({
      headers: session(actor),
      params: { connectionId: accountId },
      body: { target: DRIVE_TARGET },
    }),
    [200],
  );
  const disconnectedDetail = await accept(
    catalog.get({
      headers: session(actor),
      params: { artifactId: entry.body.artifactId },
      query: { chatThreadId: viewChat.id },
    }),
    [200],
  );
  expect(disconnectedDetail.body).toMatchObject({
    id: entry.body.artifactId,
    googleDriveSync: {
      status: "disconnected",
      recovery: { action: "connect" },
    },
  });
  const disconnectedUpload = await accept(
    driveUploads.uploadFromChat({
      headers: session(actor),
      params: { artifactId: entry.body.artifactId },
      body: { chatThreadId: viewChat.id, mode: "original" },
    }),
    [400],
  );
  expect(disconnectedUpload.status).toBe(400);
  expect(listMock.authorizationHeaders).toStrictEqual([]);
  expect(uploadMock.authorizationHeaders).toStrictEqual([]);
});

test(
  "artifact-catalog-drive-002 (3/3) blocks stale or remediated Runs while allowing user-initiated uploads to the selected Drive account",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await runCsv();
    const selectedId = await scene.owner.run(() => {
      return connectDrive(scene.actor, "selected-run-drive");
    });
    const viewChat = await chat.createThread(scene.actor, {
      title: "Run Artifact Drive View",
    });
    await runSelections.select(
      scene.actor,
      viewChat.id,
      { target: DRIVE_TARGET, connectionId: selectedId },
      { bootstrapOrg: false },
    );

    const uploadMock = mockGoogleDriveArtifactUpload({
      id: "drive-run-csv",
      name: "report.csv",
    });
    const oldRunDenied = await accept(
      driveUploads.uploadFromChat({
        headers: scene.oldHeaders,
        params: { artifactId: scene.artifactId },
        body: { chatThreadId: viewChat.id, mode: "original" },
      }),
      [400],
    );
    expect(oldRunDenied.body.error.code).toBe("BAD_REQUEST");
    expect(uploadMock.authorizationHeaders).toStrictEqual([]);

    await connections.updateFeatureSwitches(scene.actor, {
      _googleDriveOAuthRemediation: true,
    });
    await runSelections.withThreadRun(
      scene.actor,
      viewChat.id,
      async ({ headers }) => {
        const params = { artifactId: scene.artifactId };
        const query = { chatThreadId: viewChat.id };
        const detail = await accept(
          catalog.get({ headers, params, query }),
          [200],
        );
        expect(detail.body).not.toHaveProperty("googleDriveSync");
        await accept(
          refs.driveStatus({
            headers,
            params: { publicationId: scene.fileId },
            query,
          }),
          [403],
        );
        const denied = await accept(
          driveUploads.uploadFromChat({
            headers,
            params,
            body: { ...query, mode: "original" },
          }),
          [403],
        );
        expect(denied.body.error.message).toContain(
          "google-workspace-drive-mcp",
        );
      },
    );
    expect(uploadMock.folderAuthorizationHeaders).toStrictEqual([]);
    expect(uploadMock.authorizationHeaders).toStrictEqual([]);

    const ownerUploaded = await accept(
      driveUploads.uploadFromChat({
        headers: session(scene.actor),
        params: { artifactId: scene.artifactId },
        body: { chatThreadId: viewChat.id, mode: "original" },
      }),
      [200],
    );
    expect(ownerUploaded.body).toMatchObject({ id: "drive-run-csv" });
    expect(uploadMock.authorizationHeaders).toStrictEqual([
      "Bearer drive-access-selected-run-drive",
    ]);
  },
);

async function workspaceDriveSave() {
  const actor = bdd.user();
  installSharedThreadStorage(context);
  await connections.updateFeatureSwitches(actor, {
    _googleDriveOAuthRemediation: true,
  });
  const file = await upload(session(actor), {
    filename: "report.csv",
    contentType: "text/csv",
    bytes: "Date,Cost\nApril,5\n",
  });
  const entry = await accept(
    refs.ownerArtifact({ headers: session(actor), params: file.params }),
    [200],
  );
  const params = { artifactId: entry.body.artifactId };
  const view = await chat.createThread(actor, { title: "Drive save" });
  const query = { chatThreadId: view.id };
  const status = async () => {
    const detail = await accept(
      catalog.get({ headers: session(actor), params, query }),
      [200],
    );
    return detail.body;
  };
  const save = (connectionId: string) => {
    return driveUploads.uploadFromChat({
      headers: session(actor),
      params,
      body: { ...query, connectionId, mode: "original" },
    });
  };
  return {
    actor,
    view,
    status,
    save,
    connectorSlug: "google-workspace-drive-mcp" as const,
  };
}

test("a read-only Drive grant cannot start an artifact upload or silently change accounts", async () => {
  const { actor, view, status, save, connectorSlug } =
    await workspaceDriveSave();
  const connectionId = await connectDrive(
    actor,
    "limited",
    connectorSlug,
    "https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/userinfo.email",
  );
  await connectDrive(actor, "other-writable");
  await runSelections.select(actor, view.id, {
    target: { kind: "builtin", connectorSlug },
    connectionId,
  });
  const provider = mockGoogleDriveArtifactUpload({
    id: "unreachable",
    name: "report.csv",
  });
  const recovery = { action: "reconnect", connectorSlug, connectionId };
  await expect(status()).resolves.toMatchObject({
    googleDriveSync: { status: "disconnected", recovery },
  });
  const denied = await accept(save(connectionId), [403]);
  expect(denied.body.recovery).toStrictEqual(recovery);
  expect(provider.folderAuthorizationHeaders).toStrictEqual([]);
  expect(provider.authorizationHeaders).toStrictEqual([]);
});

test("manual saves use a Workspace Drive connection without a second login and reject stale targets", async () => {
  const { actor, view, status, save, connectorSlug } =
    await workspaceDriveSave();
  await expect(status()).resolves.toMatchObject({
    googleDriveSync: {
      status: "disconnected",
      recovery: { action: "connect", connectorSlug },
    },
  });
  const workspace = await connectDrive(actor, "workspace", connectorSlug);
  const list = mockGoogleDriveFilesList(() => {
    return { status: 200, files: [] };
  });
  await expect(status()).resolves.toMatchObject({
    googleDriveConnectionId: workspace,
    googleDriveSync: { status: "not_synced" },
  });
  expect(list.authorizationHeaders).toStrictEqual([
    "Bearer drive-access-workspace",
  ]);
  const refused = mockGoogleDriveArtifactUpload(
    { id: "refused", name: "report.csv" },
    {
      sessionResponse: () => {
        return Response.json(
          { error: { errors: [{ reason: "insufficientPermissions" }] } },
          { status: 403 },
        );
      },
    },
  );
  const denied = await accept(save(workspace), [403]);
  expect(denied.body.recovery).toStrictEqual({
    action: "reconnect",
    connectorSlug,
    connectionId: workspace,
  });
  expect(refused.bodies).toStrictEqual([]);
  const provider = mockGoogleDriveArtifactUpload({
    id: "workspace-save",
    name: "report.csv",
  });
  await accept(save(workspace), [200]);
  const legacy = await connectDrive(actor, "legacy");
  await accept(save(workspace), [400]);
  await runSelections.select(actor, view.id, {
    target: { kind: "builtin", connectorSlug },
    connectionId: workspace,
  });
  await accept(save(legacy), [400]);
  await accept(save(workspace), [200]);
  await connections.updateFeatureSwitches(actor, {
    _googleDriveOAuthRemediation: false,
  });
  await accept(save(workspace), [400]);
  await accept(save(legacy), [200]);
  expect(provider.authorizationHeaders).toStrictEqual([
    "Bearer drive-access-workspace",
    "Bearer drive-access-workspace",
    "Bearer drive-access-legacy",
  ]);
});
