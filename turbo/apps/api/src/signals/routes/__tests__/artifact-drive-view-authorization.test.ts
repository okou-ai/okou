import {
  captureDriveUploads,
  workerHost,
} from "../../../__tests__/worker-host";
import { chatActionChangedEvent } from "@okouai/api-contracts/validators/realtime";
import {
  chatActionsContract,
  type ChatActionDecision,
} from "@okouai/api-contracts/contracts/chat-actions";
import { chatActionsRoutes } from "../chat-actions";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import { artifactCatalogContract } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactGoogleDriveContract } from "@okouai/api-contracts/contracts/artifact-google-drive";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import AdmZip from "adm-zip";
import { http, HttpResponse } from "msw";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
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
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createConnectorBddApi,
  mockGoogleDriveArtifactUpload,
  mockGoogleDriveConnectorOAuth,
  mockGoogleDriveFilesList,
  mockGoogleWorkspaceReadback,
} from "./helpers/api-bdd-connectors";
import { installArtifactStorageHttp } from "./helpers/artifact-storage-http";
import { okouTokenFromExecution } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const runs = createRunExecutionCredentials(context);
const actions = setupApp({ context, routes: chatActionsRoutes })(
  chatActionsContract,
);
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
  options: { grantedScope?: string; subject?: string; expiresIn?: number } = {},
) {
  const subject = options.subject ?? label;
  const email = `${subject}@example.test`;
  mockGoogleDriveConnectorOAuth({
    userInfo: { id: subject, email, name: label },
    grantedScope: options.grantedScope,
    expiresIn: options.expiresIn,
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
      _googleOAuthRemediation: true,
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

    await accept(
      driveUploads.uploadFromChat({
        headers: session(scene.actor),
        params: { artifactId: scene.artifactId },
        body: { chatThreadId: viewChat.id, mode: "original" },
      }),
      [400],
    );
    expect(uploadMock.authorizationHeaders).toStrictEqual([]);
    await connections.updateFeatureSwitches(scene.actor, {
      _googleOAuthRemediation: false,
    });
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

async function privateReportDuringReferenceOutage() {
  const actor = bdd.user();
  installArtifactStorageHttp(context);
  const bytes = "Date,Cost\nApril,5\n";
  const file = await upload(session(actor), {
    filename: "report.csv",
    contentType: "text/csv",
    bytes,
  });
  const entry = await accept(
    refs.ownerArtifact({ headers: session(actor), params: file.params }),
    [200],
  );
  const view = await chat.createThread(actor, { title: "Private report" });
  const connectionId = await connectDrive(actor, "report-owner");
  const save = (artifactId: string, mode: "google" | "original") => {
    return driveUploads.uploadFromChat({
      headers: session(actor),
      params: { artifactId },
      body: { chatThreadId: view.id, connectionId, mode },
    });
  };
  server.use(
    http.get("*/test-hosted-sites/artifact-references/*", () => {
      return HttpResponse.xml("<Error><Code>InternalError</Code></Error>", {
        status: 500,
      });
    }),
  );
  return {
    actor,
    save,
    bytes,
    fileId: file.fileId,
    artifactId: entry.body.artifactId,
  };
}

test("private file and catalog IDs stay scoped to the owner and workspace during a reference outage", async () => {
  const { actor, fileId, artifactId } =
    await privateReportDuringReferenceOutage();
  const drive = mockGoogleDriveArtifactUpload({
    id: "unexpected-copy",
    name: "report.csv",
  });
  for (const other of [
    bdd.user({ orgId: actor.orgId, orgRole: "org:member" }),
    bdd.user({ userId: actor.userId }),
  ]) {
    const view = await chat.createThread(other, { title: "Other view" });
    for (const id of [fileId, artifactId]) {
      await accept(
        driveUploads.uploadFromChat({
          headers: session(other),
          params: { artifactId: id },
          body: { chatThreadId: view.id, mode: "original" },
        }),
        [404],
      );
    }
  }
  expect(drive.folderAuthorizationHeaders).toStrictEqual([]);
  expect(drive.authorizationHeaders).toStrictEqual([]);
});

test("converts a private catalog file when the reference store is unavailable", async () => {
  const { save, artifactId } = await privateReportDuringReferenceOutage();
  const sheet = {
    id: "converted-report",
    name: "report",
    mimeType: "application/vnd.google-apps.spreadsheet",
  };
  const drive = mockGoogleDriveArtifactUpload(sheet);
  const readback = mockGoogleWorkspaceReadback(sheet);
  const saved = await accept(save(artifactId, "google"), [200]);
  expect(saved.body.id).toBe(sheet.id);
  expect(drive.bodies).toHaveLength(1);
  const workbook = new AdmZip(Buffer.from(drive.bodies[0]!));
  const cells = workbook.readAsText("xl/worksheets/sheet1.xml");
  expect(cells).toContain(">April</t>");
  expect(cells).toContain(">5</t>");
  expect(readback.readFileIds).toStrictEqual([sheet.id]);
});

test("stops before Drive when private file metadata fails and accepts a later explicit retry", async () => {
  const { save, fileId, bytes } = await privateReportDuringReferenceOutage();
  const drive = mockGoogleDriveArtifactUpload({
    id: "original-report",
    name: "report.csv",
  });
  let unavailable = true;
  server.use(
    http.head("*/test-private-artifacts/*", () => {
      if (unavailable) {
        return new HttpResponse(null, { status: 503 });
      }
    }),
  );
  const failed = await accept(save(fileId, "original"), [503]);
  expect(failed.body.error.code).toBe("GOOGLE_DRIVE_UPLOAD_UNAVAILABLE");
  expect(drive.folderAuthorizationHeaders).toStrictEqual([]);
  expect(drive.authorizationHeaders).toStrictEqual([]);
  unavailable = false;
  await accept(save(fileId, "original"), [200]);
  expect(drive.bodies).toStrictEqual([new Uint8Array(Buffer.from(bytes))]);
});

async function workspaceDriveSave(bytes = "Date,Cost\nApril,5\n") {
  const actor = bdd.user();
  installArtifactStorageHttp(context);
  await connections.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: true,
  });
  const file = await upload(session(actor), {
    filename: "report.csv",
    contentType: "text/csv",
    bytes,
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
  const save = (
    connectionId: string,
    extra: {
      authorizedConnectionId?: string;
      answer?: { requestId: string; choice: string };
      mode?: "google";
    } = {},
  ) => {
    return driveUploads.uploadFromChat({
      headers: session(actor),
      params,
      body: { ...query, connectionId, mode: "original", ...extra },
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
  const connectionId = await connectDrive(actor, "limited", connectorSlug, {
    grantedScope:
      "https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/userinfo.email",
  });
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

function driveProvider(
  options: { deny?: boolean; malformed?: boolean; reviewFolder?: boolean } = {},
) {
  const calls: {
    token: string | null;
    name: string;
    arguments: Record<string, unknown>;
    requestState?: string;
    inputResponses?: unknown;
  }[] = [];
  server.use(
    http.post("https://drivemcp.googleapis.com/mcp/v1", async ({ request }) => {
      const { id, params } = (await request.json()) as {
        id: string;
        params: Omit<(typeof calls)[number], "token">;
      };
      calls.push({ ...params, token: request.headers.get("authorization") });
      const result = (value: Record<string, unknown>) => {
        return HttpResponse.json({ id, jsonrpc: "2.0", result: value });
      };
      const complete = (structuredContent: Record<string, unknown>) => {
        return result({ structuredContent });
      };
      if (options.deny) {
        return result({ isError: true });
      }
      if (options.malformed) {
        return complete({ unexpected: true });
      }
      if (params.name === "get_file_metadata") {
        return complete({
          id: "team-folder",
          title: "Project files",
          mimeType: "application/vnd.google-apps.folder",
        });
      }
      if (params.name === "search_files") {
        return complete({ files: [] });
      }
      const input = params.arguments;
      if (
        input.contentMimeType === "application/vnd.google-apps.folder" &&
        (!options.reviewFolder || params.requestState)
      ) {
        return complete({
          id: "okou-folder",
          title: input.title,
          mimeType: input.contentMimeType,
        });
      }
      if (!params.requestState) {
        return result({
          resultType: "input_required",
          requestState: "drive-pending",
          inputRequests: {
            approval_choice: {
              method: "elicitation/create",
              params: {
                mode: "form",
                message: "Save report to Google Drive?",
                requestedSchema: {
                  type: "object",
                  properties: {
                    approval_choice: {
                      type: "string",
                      enum: ["ALLOW_ONCE", "DENY_ONCE"],
                    },
                  },
                  required: ["approval_choice"],
                },
              },
            },
          },
        });
      }
      return complete({
        id: "workspace-save",
        title: input.title,
        mimeType: input.disableConversionToGoogleType
          ? input.contentMimeType
          : "application/vnd.google-apps.spreadsheet",
        viewUrl: "https://drive.google.com/file/d/workspace-save/view",
      });
    }),
  );
  return calls;
}

test("a temporary Google token refresh failure stops the save without disconnecting the account", async () => {
  const { actor, save, connectorSlug } = await workspaceDriveSave();
  const workspace = await connectDrive(actor, "expiring", connectorSlug, {
    expiresIn: 30,
  });
  const calls = driveProvider();
  const failedRefresh = mockGoogleDriveConnectorOAuth({
    refreshOutcome: { type: "server-error" },
  });
  const failed = await accept(save(workspace), [503]);
  expect(failed.body.error.code).toBe("GOOGLE_DRIVE_UPLOAD_UNAVAILABLE");
  expect(failedRefresh.refreshBodies).toHaveLength(1);
  expect(calls).toStrictEqual([]);

  mockGoogleDriveConnectorOAuth({
    refreshOutcome: { type: "ok", accessToken: "renewed" },
  });
  const retried = await accept(save(workspace), [403]);
  expect(retried.body.approval?.toolName).toBe("create_file");
  expect(calls.at(-1)?.token).toBe("Bearer renewed");
});

test("member saves and table exports use Drive MCP, resume exactly once and keep the legacy path when disabled", async () => {
  const { actor, status, save, connectorSlug } = await workspaceDriveSave();
  const legacy = await connectDrive(actor, "legacy");
  await expect(status()).resolves.toMatchObject({
    googleDriveSync: {
      status: "disconnected",
      recovery: { action: "connect", connectorSlug },
    },
  });
  const workspace = await connectDrive(actor, "workspace", connectorSlug);
  const rest = mockGoogleDriveArtifactUpload({
    id: "legacy-save",
    name: "report.csv",
  });
  const calls = driveProvider();
  await expect(status()).resolves.toMatchObject({
    googleDriveConnectionId: workspace,
    googleDriveSync: { status: "not_synced" },
  });
  await accept(save(legacy), [400]);
  const prompt = await accept(save(workspace), [403]);
  expect(prompt.body.approval).toMatchObject({
    email: "workspace@example.test",
    toolName: "create_file",
  });
  const requestId = prompt.body.approval?.requestId;
  if (!requestId) {
    throw new Error("Expected Drive confirmation");
  }
  expect(calls.at(-1)?.arguments).toMatchObject({
    title: "report.csv",
    parentId: "okou-folder",
    disableConversionToGoogleType: true,
    base64Content: Buffer.from("Date,Cost\nApril,5\n").toString("base64"),
    addAppProperties: expect.any(Array),
  });
  const answer = { requestId, choice: "ALLOW_ONCE" };
  await accept(save(workspace, { answer, mode: "google" }), [400]);
  await accept(
    save(workspace, { answer: { requestId, choice: "ALLOW_TOOL_ALWAYS" } }),
    [400],
  );
  const before = calls.length;
  const saved = await accept(save(workspace, { answer }), [200]);
  expect(saved.body.id).toBe("workspace-save");
  await accept(save(workspace, { answer }), [400]);
  expect(calls).toHaveLength(before + 1);
  expect(calls.at(-1)).toMatchObject({
    name: "create_file",
    requestState: "drive-pending",
    inputResponses: {
      approval_choice: {
        action: "accept",
        content: { approval_choice: "ALLOW_ONCE" },
      },
    },
  });
  const conversion = await accept(save(workspace, { mode: "google" }), [403]);
  const secondId = conversion.body.approval?.requestId;
  if (!secondId) {
    throw new Error("Expected table confirmation");
  }
  const proposed = calls.at(-1)?.arguments;
  expect(proposed?.disableConversionToGoogleType).toBeFalsy();
  expect(proposed?.base64Content).toBeTypeOf("string");
  mockNow(now() + 60_000);
  await accept(
    save(workspace, {
      mode: "google",
      answer: { requestId: secondId, choice: "ALLOW_ONCE" },
    }),
    [200],
  );
  expect(calls.at(-1)?.arguments.base64Content).toBe(proposed?.base64Content);
  expect(
    new Set(
      calls.map((call) => {
        return call.token;
      }),
    ),
  ).toStrictEqual(new Set(["Bearer drive-access-workspace"]));
  expect(rest.folderAuthorizationHeaders).toStrictEqual([]);
  expect(rest.authorizationHeaders).toStrictEqual([]);
  await connections.updateFeatureSwitches(actor, {
    _googleOAuthRemediation: false,
  });
  await accept(save(workspace), [400]);
  await accept(save(legacy), [200]);
  expect(rest.authorizationHeaders).toStrictEqual([
    "Bearer drive-access-legacy",
  ]);
});

test("a refused or malformed MCP search never writes or switches to REST", async () => {
  const { actor, save, connectorSlug } = await workspaceDriveSave();
  const workspace = await connectDrive(actor, "workspace", connectorSlug);
  const regular = await connectDrive(actor, "member", "google-drive", {
    subject: "workspace",
  });
  const rest = mockGoogleDriveArtifactUpload({
    id: "unexpected",
    name: "report.csv",
  });
  const denied = driveProvider({ deny: true });
  await accept(save(workspace), [400]);
  expect(denied).toHaveLength(1);
  const malformed = driveProvider({ malformed: true });
  await accept(save(workspace), [503]);
  await accept(save(workspace, { authorizedConnectionId: regular }), [400]);
  expect(malformed).toHaveLength(1);
  expect(rest.folderAuthorizationHeaders).toStrictEqual([]);
  expect(rest.authorizationHeaders).toStrictEqual([]);
});

test("large uploads require explicit ordinary OAuth consent bound to the same Google subject", async () => {
  const { actor, save, connectorSlug } = await workspaceDriveSave(
    "a".repeat(4 * 1024 * 1024 + 1),
  );
  const workspace = await connectDrive(actor, "workspace", connectorSlug);
  const other = await connectDrive(actor, "different");
  const rest = mockGoogleDriveArtifactUpload({
    id: "large",
    name: "report.csv",
  });
  const calls = driveProvider({ reviewFolder: true });
  const first = await accept(save(workspace), [403]);
  expect(first.body.oauth).toStrictEqual({
    action: "connect",
    email: "workspace@example.test",
  });
  await accept(save(workspace, { authorizedConnectionId: other }), [400]);
  const grant = await connectDrive(actor, "member", "google-drive", {
    subject: "workspace",
  });
  const confirm = await accept(save(workspace), [403]);
  expect(confirm.body.oauth).toStrictEqual({
    action: "confirm",
    connectionId: grant,
    email: "workspace@example.test",
  });
  await accept(save(workspace, { authorizedConnectionId: other }), [400]);
  expect(rest.authorizationHeaders).toStrictEqual([]);
  expect(rest.folderAuthorizationHeaders).toStrictEqual([]);
  expect(calls).toHaveLength(0);
  const folder = await accept(
    save(workspace, { authorizedConnectionId: grant }),
    [403],
  );
  const requestId = folder.body.approval?.requestId;
  if (!requestId) {
    throw new Error("Expected folder approval");
  }
  expect(rest.authorizationHeaders).toStrictEqual([]);
  const answer = { requestId, choice: "ALLOW_ONCE" };
  await accept(
    save(workspace, { authorizedConnectionId: other, answer }),
    [400],
  );
  await accept(
    save(workspace, { authorizedConnectionId: grant, answer }),
    [200],
  );
  await accept(
    save(workspace, { authorizedConnectionId: grant, answer }),
    [400],
  );
  expect(calls.at(-1)).toMatchObject({
    token: "Bearer drive-access-workspace",
    requestState: "drive-pending",
  });
  expect(
    calls.map((call) => {
      return call.name;
    }),
  ).toStrictEqual([
    "search_files",
    "search_files",
    "create_file",
    "create_file",
  ]);
  expect(rest.folderAuthorizationHeaders).toStrictEqual([]);
  expect(rest.authorizationHeaders).toStrictEqual([
    "Bearer drive-access-member",
  ]);
});

function driveReply(revision: number, fields: Record<string, string> = {}) {
  return {
    choice: "respond" as const,
    answer: { action: "accept" as const, content: { revision, ...fields } },
  };
}

async function driveCard(folderId = "team-folder") {
  const actor = bdd.user();
  const run = await runs.forActor(actor);
  return prepareDriveCard(actor, run, folderId);
}

async function prepareDriveCard(
  actor: ApiTestUser,
  run: { token: string; threadId: string },
  folderId: string,
) {
  const storage = installArtifactStorageHttp(context);
  const enable = (enabled: boolean) => {
    return connections.updateFeatureSwitches(actor, {
      _googleOAuthRemediation: true,
      driveUploadReview: enabled,
    });
  };
  await enable(true);
  const connectionId = await connectDrive(
    actor,
    "workspace",
    "google-workspace-drive-mcp",
  );
  const headers = session(actor);
  const agent = bearer(run.token);
  const small = await upload(headers, {
    filename: "plan.csv",
    contentType: "text/csv",
    bytes: "Item,Price\nA,12\n",
  });
  const issue = (
    fileIds: string[],
    identity = agent,
    resumePrompt?: string,
  ) => {
    return actions.create({
      headers: identity,
      body: {
        schemaVersion: 1,
        resumePrompt,
        request: {
          actionType: "drive.upload",
          arguments: { connectionId, folderId, fileIds },
        },
      },
    });
  };
  const create = async (fileIds: string[], resumePrompt?: string) => {
    const created = await accept(issue(fileIds, agent, resumePrompt), [201]);
    return { actionId: created.body.actionId };
  };
  return {
    actor,
    agent,
    headers,
    small: small.fileId,
    connectionId,
    threadId: run.threadId,
    issue,
    create,
    preview: driveProvider(),
    enable,
    storage,
  };
}

test("a delegated Drive batch can only request delivery without a callback", async () => {
  const owner = await publicChatActor(context, {
    optionalEnvironmentNames: [
      "GOOGLE_OAUTH_CLIENT_ID",
      "GOOGLE_OAUTH_CLIENT_SECRET",
    ],
  });
  const { actor } = owner;
  const parent = await owner.sendChatRun(actor, {
    prompt: "Delegate the delivery",
  });
  const source = await owner.executionInput(parent.runId);
  const child = await chat.createThread(actor, {});
  await owner.requestSendEventWithBearer(
    okouTokenFromExecution(source),
    { threadId: child.id, prompt: "Prepare the Drive delivery" },
    [201],
  );
  const execution = await createRunsApi(context).nextReceivedExecution(
    owner.runnerGroup,
  );
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  owner.ownsFeatureSwitches();
  const { small, agent, headers, issue } = await prepareDriveCard(
    actor,
    { token: okouTokenFromExecution(execution), threadId: child.id },
    "root",
  );
  const created = await accept(issue([small]), [201]);
  const review = await getCard(headers, created.body);
  expect(review.body.dialog.driveUpload?.files).toMatchObject([{ id: small }]);
  await accept(issue([small], agent, "Notify me after delivery."), [409]);
});

test("a Drive card binds the member, originals and folder, and never writes on issue, read or cancellation", async () => {
  const { agent, headers, small, issue, create, enable, preview } =
    await driveCard();
  await enable(false);
  await accept(issue([small]), [409]);
  await enable(true);
  await accept(issue([small], headers), [409]);
  const params = await create([small]);
  const review = await accept(
    actions.get({ headers, params, query: { details: "grouped" } }),
    [200],
  );
  expect(review.body.dialog.driveUpload).toMatchObject({
    email: "workspace@example.test",
    folderId: "team-folder",
    folderName: "Project files",
    files: [{ id: small, name: "plan.csv", resumable: false }],
  });
  // Clients with a generic approval dialog must open the full review.
  expect(review.body.request).toStrictEqual({
    actionType: "mcp.elicitation",
    arguments: {
      elicitationId: params.actionId,
      payload: { v: 1, confirmation: "member" },
    },
  });
  await accept(actions.toolConfirmation({ headers, params }), [404]);
  await accept(
    actions.decide({
      headers,
      params,
      body: { choice: "respond", answer: { action: "decline" } },
    }),
    [409],
  );
  expect(review.body.dialog.actions).toStrictEqual([
    { id: "respond" },
    { id: "deny" },
  ]);
  await accept(
    actions.decide({ headers, params, body: { choice: "approve" } }),
    [409],
  );
  await accept(
    actions.decide({ headers, params, body: driveReply(0, { fileId: small }) }),
    [409],
  );
  const body = driveReply(0);
  await accept(actions.decide({ headers, params, body: driveReply(1) }), [409]);
  await accept(
    actions.decide({
      headers,
      params,
      body: driveReply(0, { authorizedConnectionId: crypto.randomUUID() }),
    }),
    [409],
  );
  await enable(false);
  await accept(actions.decide({ headers, params, body }), [404]);
  await enable(true);
  expect((await actions.decide({ headers: agent, params, body })).status).toBe(
    403,
  );
  const denial = await submitDriveDecision(headers, params, { choice: "deny" });
  await denial.deliver();
  expect(context.mocks.ably.publish).toHaveBeenCalledWith(
    chatActionChangedEvent(params.actionId),
    null,
  );
  const cancelled = await accept(
    actions.decide({ headers, params, body }),
    [200],
  );
  expect(cancelled.body.status).toBe("denied");
  expect(preview).toMatchObject([
    {
      token: "Bearer drive-access-workspace",
      name: "get_file_metadata",
      arguments: { fileId: "team-folder", excludeContentSnippets: true },
    },
  ]);
});

test("a Drive review never labels the destination with a different folder's name", async () => {
  const { headers, small, create } = await driveCard("another-folder");
  const { body } = await getCard(headers, await create([small]));
  expect(body.dialog.driveUpload?.folderId).toBe("another-folder");
  expect(body.dialog.driveUpload?.folderName).toBeUndefined();
});

test("a Drive review keeps its destination link when Google denies metadata access", async () => {
  const { headers, small, create } = await driveCard();
  const calls = driveProvider({ deny: true });
  const { body } = await getCard(headers, await create([small]));
  expect(body.dialog.driveUpload?.folderId).toBe("team-folder");
  expect(body.dialog.driveUpload?.folderName).toBeUndefined();
  expect(calls).toMatchObject([{ name: "get_file_metadata" }]);
});

test("a Drive review of My Drive needs no metadata lookup", async () => {
  const { headers, small, create, preview } = await driveCard("root");
  const { body } = await getCard(headers, await create([small]));
  expect(body.dialog.driveUpload?.folderId).toBe("root");
  expect(preview).toHaveLength(0);
});

function driveDecision(
  headers: ReturnType<typeof session>,
  params: { actionId: string },
  body: ChatActionDecision,
) {
  const host = workerHost();
  const trace = captureDriveUploads();
  const path = chatActionsContract.decide.path.replace(
    ":actionId",
    params.actionId,
  );
  return {
    post() {
      return host.request(path, {
        method: "POST",
        headers: { ...headers, "Content-Type": "application/json" },
        body: JSON.stringify(body),
      });
    },
    deliver() {
      return host.tail([trace]);
    },
  };
}

async function submitDriveDecision(
  headers: ReturnType<typeof session>,
  params: { actionId: string },
  body: ChatActionDecision,
) {
  const decision = driveDecision(headers, params, body);
  const response = await decision.post();
  expect(response.status).toBe(200);
  return { response, deliver: decision.deliver };
}

function getCard(
  headers: ReturnType<typeof session>,
  params: { actionId: string },
) {
  return accept(
    actions.get({ headers, params, query: { details: "grouped" } }),
    [200],
  );
}

test("a Drive card hands the entire batch to the server and resumes only the matching Google challenge", async () => {
  const { actor, headers, small, create, threadId } = await driveCard();
  const bytes = "a".repeat(4 * 1024 * 1024 + 1);
  const large = await upload(headers, {
    filename: "large.csv",
    contentType: "text/csv",
    bytes,
  });
  const followup = "Summarize the delivery once the transfer is complete.";
  const params = await create([small, large.fileId], followup);
  const calls = driveProvider();
  const rest = mockGoogleDriveArtifactUpload({
    id: "large",
    name: "large.csv",
  });
  const approved = await submitDriveDecision(headers, params, driveReply(0));
  await expect(approved.response.json()).resolves.toMatchObject({
    status: "pending",
    continued: false,
    dialog: { actions: [], driveProgress: { files: {} } },
  });
  expect(calls).toHaveLength(0);
  expect(rest.bodies).toHaveLength(0);

  await approved.deliver();
  const prompt = await getCard(headers, params);
  const review = prompt.body.dialog.driveProgress;
  if (!review?.review?.oauth) {
    throw new Error("Expected a matching account challenge");
  }
  expect(review.review.oauth).toMatchObject({
    action: "connect",
    email: "workspace@example.test",
  });
  expect(calls).toHaveLength(0);
  expect(rest.bodies).toHaveLength(0);
  const grant = await connectDrive(actor, "member", "google-drive", {
    subject: "workspace",
  });
  const resume = driveReply(review.revision, { authorizedConnectionId: grant });
  const resumed = await submitDriveDecision(headers, params, resume);
  await accept(actions.decide({ headers, params, body: resume }), [409]);
  await resumed.deliver();
  const checkpoint = await getCard(headers, params);
  const next = checkpoint.body.dialog.driveProgress;
  expect(next?.files[large.fileId]).toBe("uploaded");
  expect(checkpoint.body.continued).toBeFalsy();
  expect(rest.authorizationHeaders).toStrictEqual([
    "Bearer drive-access-member",
  ]);
  expect(rest.metadata[0]).toContain('"parents":["team-folder"]');
  expect(rest.bodies[0]).toHaveLength(bytes.length);
  const requestId = next?.review?.approval?.requestId;
  if (!next || !requestId) {
    throw new Error("Expected Google confirmation");
  }
  expect(calls[0]).toMatchObject({
    name: "create_file",
    arguments: { parentId: "team-folder" },
  });
  const answer = driveReply(next.revision, { requestId, choice: "ALLOW_ONCE" });
  const confirmed = await submitDriveDecision(headers, params, answer);
  await confirmed.deliver();
  await confirmed.deliver();
  const final = await getCard(headers, params);
  expect(final.body).toMatchObject({ status: "completed", continued: true });
  const events = await chat.listThreadEventRows(actor, threadId);
  expect(
    events.filter((event) => {
      return JSON.stringify(event).includes(followup);
    }),
  ).toHaveLength(1);
  expect(calls).toHaveLength(2);
  expect(rest.bodies).toHaveLength(1);
});

test("a Drive card blocks an original replaced after approval with another of equal size", async () => {
  const { storage, headers, small, create } = await driveCard();
  const params = await create([small]);
  const calls = driveProvider();
  const approved = await submitDriveDecision(headers, params, driveReply(0));
  const target = storage.signedPuts[0];
  if (!target) {
    throw new Error("Expected the stored original");
  }
  const replaced = await fetch(target.url, {
    method: "PUT",
    headers: { "Content-Type": "text/csv" },
    body: "Item,Price\nB,13\n",
  });
  expect(replaced.status).toBe(200);
  await approved.deliver();
  const result = await getCard(headers, params);
  expect(result.body.dialog.driveProgress?.files[small]).toBe("refused");
  expect(calls).toHaveLength(0);
});

test("a Drive card never replays an unconfirmed create after competing approvals and duplicate delivery", async () => {
  const { headers, small, create } = await driveCard();
  const params = await create([small]);
  const calls = driveProvider({ malformed: true });
  const { post, deliver } = driveDecision(headers, params, driveReply(0));
  const responses = await Promise.all([post(), post()]);
  expect(
    responses
      .map((response) => {
        return response.status;
      })
      .sort(),
  ).toStrictEqual([200, 409]);
  await Promise.all([deliver(), deliver()]);
  const receipt = await getCard(headers, params);
  expect(receipt.body.dialog.driveProgress?.files[small]).toBe("unconfirmed");
  expect((await post()).status).toBe(409);
  expect(calls).toHaveLength(1);
});

test("a Drive card completes multiple originals without a mounted browser or a second decision", async () => {
  const { actor, headers, create } = await driveCard();
  await connectDrive(actor, "member", "google-drive", { subject: "workspace" });
  const files = [];
  for (const filename of ["cut.mp4", "credits.mp4"]) {
    const item = await upload(headers, {
      filename,
      contentType: "video/mp4",
      bytes: "x".repeat(4 * 1024 * 1024 + 1),
    });
    files.push(item.fileId);
  }
  const params = await create(files);
  const rest = mockGoogleDriveArtifactUpload({ id: "video", name: "cut.mp4" });
  const approved = await submitDriveDecision(headers, params, driveReply(0));
  expect(rest.bodies).toHaveLength(0);
  await approved.deliver();
  await approved.deliver();
  const final = await getCard(headers, params);
  expect(final.body).toMatchObject({ status: "completed", continued: false });
  expect(rest.bodies).toHaveLength(2);
});

test("a Drive card checks the selected account again if access is revoked after confirmation", async () => {
  const { headers, create, small, connectionId } = await driveCard();
  const params = await create([small]);
  const calls = driveProvider();
  const approved = await submitDriveDecision(headers, params, driveReply(0));
  await accept(
    actions.decide({ headers, params, body: { choice: "deny" } }),
    [409],
  );
  await accept(
    connectorAccess.updateAccountPolicy({
      headers,
      params: { connectionId },
      body: {
        target: {
          kind: "builtin",
          connectorSlug: "google-workspace-drive-mcp",
        },
        policy: "deny",
      },
    }),
    [200],
  );
  await approved.deliver();
  const current = await getCard(headers, params);
  expect(current.body.dialog.driveProgress?.files[small]).toBe("refused");
  expect(current.body.dialog.actions).toStrictEqual([]);
  expect(calls).toHaveLength(0);
});

test("a Drive card retries a failed session setup only on a fresh member decision", async () => {
  const { actor, headers, create } = await driveCard();
  await connectDrive(actor, "member", "google-drive", { subject: "workspace" });
  const { fileId } = await upload(headers, {
    filename: "clip.mp4",
    contentType: "video/mp4",
    bytes: "v".repeat(4 * 1024 * 1024 + 1),
  });
  const params = await create([fileId]);
  const saved = { id: "video", name: "clip.mp4" };
  const first = mockGoogleDriveArtifactUpload(saved, {
    sessionResponse: () => {
      return new HttpResponse(null, { status: 200 });
    },
  });
  const approved = await submitDriveDecision(headers, params, driveReply(0));
  await approved.deliver();
  const current = await getCard(headers, params);
  const progress = current.body.dialog.driveProgress;
  if (!progress) {
    throw new Error("Missing upload progress");
  }
  expect(progress.files[fileId]).toBe("failed");
  expect(first.bodies).toHaveLength(0);
  const rest = mockGoogleDriveArtifactUpload(saved);
  await approved.deliver();
  expect(rest.metadata).toHaveLength(0);
  const retry = driveReply(progress.revision);
  await accept(
    actions.decide({
      headers,
      params,
      body: driveReply(progress.revision - 1),
    }),
    [409],
  );
  const retried = await submitDriveDecision(headers, params, retry);
  await accept(actions.decide({ headers, params, body: retry }), [409]);
  await retried.deliver();
  expect((await getCard(headers, params)).body.status).toBe("completed");
  expect(rest.bodies).toHaveLength(1);
});
