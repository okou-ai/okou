import { randomUUID } from "node:crypto";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { http, HttpResponse } from "msw";
import { server } from "../../../mocks/server";
import { afterEach, beforeEach, expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { connectorAccountRoutes } from "../connector-accounts";
import { googleDrivePickerRoutes } from "../google-drive-picker";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockGoogleDriveConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createRouteMocks } from "./helpers/route-test";
import { createRunConnectorSelectionHelper } from "./helpers/run-connector-selection";

const context = testContext();
const runSelections = createRunConnectorSelectionHelper(context);
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const browserConfig = Object.freeze({
  clientId: "picker-test-client",
  appId: "123456789012",
  developerKey: "picker-test-browser-key",
});

function client() {
  return setupApp({ context, routes: googleDrivePickerRoutes })(
    googleDrivePickerContract,
  );
}

function session() {
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  mocks.clerk.session(actor.userId, actor.orgId, "org:member");
  return actor;
}

beforeEach(() => {
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", browserConfig.clientId);
  mockOptionalEnv("GOOGLE_PICKER_APP_ID", browserConfig.appId);
  mockOptionalEnv("GOOGLE_PICKER_API_KEY", browserConfig.developerKey);
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "test-confidential-secret");
});

afterEach(() => {
  clearMockNow();
});

test("pf-317 clears Picker access when a member loses their organization session", async () => {
  const actor = session();
  const picker = client();
  const signedIn = await accept(picker.getConfig({ headers }), [200]);
  expect(signedIn.body).toStrictEqual(browserConfig);

  mocks.clerk.session(actor.userId, null);
  const noOrganization = await accept(picker.getConfig({ headers }), [401]);
  const anonymous = await accept(picker.getConfig(), [401]);
  for (const denial of [noOrganization, anonymous]) {
    expect(denial.headers.get("cache-control")).toBe("no-store");
    expect(JSON.stringify(denial.body)).not.toContain(
      browserConfig.developerKey,
    );
  }

  mocks.clerk.session(actor.userId, actor.orgId, "org:member");
  const signedInAgain = await accept(picker.getConfig({ headers }), [200]);
  expect(signedInAgain.body).toStrictEqual(signedIn.body);
});

test.each([
  ["GOOGLE_OAUTH_CLIENT_ID", browserConfig.clientId],
  ["GOOGLE_PICKER_APP_ID", browserConfig.appId],
  ["GOOGLE_PICKER_API_KEY", browserConfig.developerKey],
] as const)(
  "pf-320 recovers Picker config on the same session after %s is restored",
  async (name, value) => {
    session();
    const picker = client();
    mockOptionalEnv(name, undefined);

    const missing = await accept(picker.getConfig({ headers }), [503]);
    expect(missing.body).toStrictEqual({
      error: {
        code: "NOT_CONFIGURED",
        message: "Google Drive Picker is not configured",
      },
    });
    expect(missing.headers.get("cache-control")).toBe("no-store");

    mockOptionalEnv(name, value);
    const restored = await accept(picker.getConfig({ headers }), [200]);
    expect(restored.body).toStrictEqual(browserConfig);
    expect(restored.headers.get("cache-control")).toBe("no-store");
  },
);

const DRIVE_TARGET = Object.freeze({
  kind: "builtin" as const,
  connectorSlug: "google-drive" as const,
});

function pickerSessionApis() {
  const app = setupApp({
    context,
    routes: [
      ...googleDrivePickerRoutes,
      ...chatThreadCreateRoutes,
      ...chatConnectorAccessRoutes,
      ...connectorAccountRoutes,
    ],
  });
  return {
    picker: app(googleDrivePickerContract),
    threads: app(chatThreadsContract),
    access: app(chatConnectorAccessContract),
    accounts: app(connectorAccountsContract),
    connectors: createConnectorBddApi(context),
  };
}

function asUser(actor: { readonly userId: string; readonly orgId: string }) {
  mocks.clerk.session(actor.userId, actor.orgId, "org:member");
  return headers;
}

async function connectGoogleDriveAccount(
  apis: ReturnType<typeof pickerSessionApis>,
  actor: { readonly userId: string; readonly orgId: string },
  label: string,
  connectorSlug = "google-drive",
  subject = randomUUID(),
) {
  const bddUser: ApiTestUser = {
    userId: actor.userId,
    email: `${label}@example.test`,
    orgId: actor.orgId,
    orgRole: "org:member",
  };
  mockGoogleDriveConnectorOAuth({
    userInfo: { id: subject, email: `${label}@example.test`, name: label },
    grantedScope:
      connectorSlug === "google-workspace-slides-mcp"
        ? "https://www.googleapis.com/auth/presentations https://www.googleapis.com/auth/userinfo.email"
        : undefined,
  });
  const started = await apis.connectors.startOauth(
    bddUser,
    connectorSlug,
    "oauth",
  );
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Google Drive OAuth state");
  }
  const callback = await apis.connectors.completeOauthCallbackResult(
    connectorSlug,
    { code: label, state },
  );
  expect(callback.body.status).toBe("success");
  const receipt = await accept(
    apis.accounts.oauthCompletion({
      headers: asUser(actor),
      params: { attemptId: started.oauthAttemptId },
      query: { kind: "builtin", connectorSlug },
    }),
    [200],
  );
  return receipt.body.connectionId;
}

test("pf-345 (1/3) reuses the exact Google Drive connector account per default and Chat selection", async () => {
  const apis = pickerSessionApis();
  const owner = session();

  // Default account serves standalone sessions; explicit Chat selection serves that Chat only.
  const defaultId = await connectGoogleDriveAccount(
    apis,
    owner,
    "picker-default",
  );
  const chatAccountId = await connectGoogleDriveAccount(
    apis,
    owner,
    "picker-chat-selected",
  );
  expect(chatAccountId).not.toBe(defaultId);
  await apis.connectors.updateFeatureSwitches(
    { ...owner, orgRole: "org:member", email: "picker-default@example.test" },
    { _googleDriveOAuthRemediation: true },
  );

  const thread = await accept(
    apis.threads.create({
      headers: asUser(owner),
      body: { title: "Picker Account Thread" },
    }),
    [201],
  );
  await runSelections.select(owner, thread.body.id, {
    target: DRIVE_TARGET,
    connectionId: chatAccountId,
  });

  const chatReady = await accept(
    apis.picker.getSession({
      headers: asUser(owner),
      body: { chatThreadId: thread.body.id },
    }),
    [200],
  );
  expect(chatReady.body).toMatchObject({
    kind: "ready",
    connectionId: chatAccountId,
    accessToken: "drive-access-picker-chat-selected",
  });
  expect(chatReady.headers.get("cache-control")).toBe("no-store");

  const defaultReady = await accept(
    apis.picker.getSession({ headers: asUser(owner), body: {} }),
    [200],
  );
  expect(defaultReady.body).toMatchObject({
    kind: "ready",
    connectionId: defaultId,
    accessToken: "drive-access-picker-default",
  });
  expect(defaultReady.headers.get("cache-control")).toBe("no-store");
});

test("pf-345 (2/3) gates Picker sessions by member isolation and Chat account policy", async () => {
  const apis = pickerSessionApis();
  const owner = session();
  const peer = { userId: `user_${randomUUID()}`, orgId: owner.orgId };

  const needsConnect = await accept(
    apis.picker.getSession({ headers: asUser(owner), body: {} }),
    [200],
  );
  expect(needsConnect.body).toStrictEqual({ kind: "connect" });
  expect(needsConnect.headers.get("cache-control")).toBe("no-store");

  const connectionId = await connectGoogleDriveAccount(
    apis,
    owner,
    "picker-isolated",
  );
  const thread = await accept(
    apis.threads.create({
      headers: asUser(owner),
      body: { title: "Owner Picker Thread" },
    }),
    [201],
  );

  // Another org member cannot resolve the owner's thread or borrow the owner's Drive credential.
  const peerThreadDenied = await accept(
    apis.picker.getSession({
      headers: asUser(peer),
      body: { chatThreadId: thread.body.id },
    }),
    [404],
  );
  expect(JSON.stringify(peerThreadDenied.body)).not.toContain("drive-access-");
  const peerStandalone = await accept(
    apis.picker.getSession({ headers: asUser(peer), body: {} }),
    [200],
  );
  expect(peerStandalone.body).toStrictEqual({ kind: "connect" });

  // Denying the owner's Drive account for Chat execution returns account-required.
  await accept(
    apis.access.updateAccountPolicy({
      headers: asUser(owner),
      params: { connectionId },
      body: { target: DRIVE_TARGET, policy: "deny" },
    }),
    [200],
  );
  const chatBlocked = await accept(
    apis.picker.getSession({
      headers: asUser(owner),
      body: { chatThreadId: thread.body.id },
    }),
    [200],
  );
  expect(chatBlocked.body).toStrictEqual({ kind: "account-required" });
});

test("pf-345 (3/3) refreshes expiring Picker credentials and falls back to authorize on invalid_grant", async () => {
  const apis = pickerSessionApis();
  const owner = session();

  const baseTime = now();
  mockNow(baseTime);
  const connectionId = await connectGoogleDriveAccount(
    apis,
    owner,
    "picker-refresh",
  );

  // Move inside the 60s expiry skew window to trigger credential refresh.
  mockNow(baseTime + 3550 * 1000);
  mockGoogleDriveConnectorOAuth({ refreshOutcome: { type: "server-error" } });
  const transientFailure = await accept(
    apis.picker.getSession({ headers: asUser(owner), body: {} }),
    [503],
  );
  expect(transientFailure.headers.get("cache-control")).toBe("no-store");
  expect(JSON.stringify(transientFailure.body)).not.toContain("drive-refresh-");

  const recorder = mockGoogleDriveConnectorOAuth({
    refreshOutcome: { type: "ok", accessToken: "picker-refreshed-access" },
  });
  const refreshed = await accept(
    apis.picker.getSession({ headers: asUser(owner), body: {} }),
    [200],
  );
  expect(recorder.refreshBodies).toHaveLength(1);
  expect(refreshed.body).toMatchObject({
    kind: "ready",
    connectionId,
    accessToken: "picker-refreshed-access",
  });

  // A subsequent terminal invalid_grant after expiry prompts re-authorization.
  mockNow(baseTime + 7100 * 1000);
  mockGoogleDriveConnectorOAuth({ refreshOutcome: { type: "invalid-grant" } });
  const needsAuth = await accept(
    apis.picker.getSession({ headers: asUser(owner), body: {} }),
    [200],
  );
  expect(needsAuth.body).toStrictEqual({
    kind: "authorize",
    connectionId,
    authMethod: "oauth",
  });
});

test("picker requires a separate OAuth connection and refreshes it with its issuing client after rollback", async () => {
  const apis = pickerSessionApis();
  const actor = {
    ...session(),
    orgRole: "org:member",
    email: "picker@example.test",
  } satisfies ApiTestUser;
  const baseTime = now();
  mockNow(baseTime);
  await apis.connectors.updateFeatureSwitches(actor, {
    _googleDriveOAuthRemediation: true,
    _googleSlidesOAuthRemediation: true,
  });
  const drive = await connectGoogleDriveAccount(
    apis,
    actor,
    "workspace",
    "google-workspace-drive-mcp",
  );
  const slides = await connectGoogleDriveAccount(
    apis,
    actor,
    "slides",
    "google-workspace-slides-mcp",
  );
  const pick = (connectionId?: string) => {
    return apis.picker.getSession({
      headers: asUser(actor),
      body: { connectionId },
    });
  };
  const standalone = await accept(pick(), [200]);
  expect(standalone.body).toStrictEqual({ kind: "connect" });
  await accept(pick(drive), [403]);
  await accept(pick(slides), [403]);
  const legacy = await connectGoogleDriveAccount(apis, actor, "legacy");
  const selected = await accept(pick(), [200]);
  expect(selected.headers.get("cache-control")).toBe("no-store");
  expect(selected.body).toMatchObject({
    kind: "ready",
    connectionId: legacy,
    accessToken: "drive-access-legacy",
  });
  await apis.connectors.updateFeatureSwitches(actor, {
    _googleDriveOAuthRemediation: false,
  });
  mockNow(baseTime + 3550 * 1000);
  const recorder = mockGoogleDriveConnectorOAuth({
    refreshOutcome: { type: "ok", accessToken: "refreshed-user" },
  });
  const original = await accept(pick(legacy), [200]);
  expect(original.body).toMatchObject({
    kind: "ready",
    connectionId: legacy,
    accessToken: "refreshed-user",
  });
  expect(
    recorder.refreshBodies.map((body) => {
      return [body.get("refresh_token"), body.get("client_id")];
    }),
  ).toStrictEqual([["drive-refresh-legacy", "google-user-client-id"]]);
});
test("picker reads through Drive MCP only for the same account and never retries a refusal via REST", async () => {
  const apis = pickerSessionApis();
  const actor = {
    ...session(),
    orgRole: "org:member",
    email: "picker@example.test",
  } satisfies ApiTestUser;
  await apis.connectors.updateFeatureSwitches(actor, {
    _googleDriveOAuthRemediation: true,
  });
  const subject = randomUUID();
  const regular = await connectGoogleDriveAccount(
    apis,
    actor,
    "regular",
    "google-drive",
    subject,
  );
  const thread = await accept(
    apis.threads.create({
      headers: asUser(actor),
      body: { title: "Review picks" },
    }),
    [201],
  );
  const download = (connectionId: string, fileId = "presentation") => {
    return apis.picker.download({
      body: {
        connectionId,
        chatThreadId: thread.body.id,
        fileId,
        exportMimeType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      },
      headers: asUser(actor),
    });
  };
  const calls: unknown[] = [];
  server.use(
    http.post("https://drivemcp.googleapis.com/mcp/v1", async ({ request }) => {
      const { id, params } = (await request.json()) as {
        id: string;
        params: { name: string; arguments: { fileId: string } };
      };
      calls.push({
        token: request.headers.get("authorization"),
        name: params.name,
        input: params.arguments,
      });
      const result =
        params.arguments.fileId === "denied"
          ? { isError: true }
          : { structuredContent: { content: "ZmlsZQ==" } };
      return HttpResponse.json({ id, jsonrpc: "2.0", result });
    }),
  );
  const noChatGrant = await accept(download(regular), [200]);
  expect(noChatGrant.body).toStrictEqual({ kind: "picker" });
  const workspace = await connectGoogleDriveAccount(
    apis,
    actor,
    "workspace",
    "google-workspace-drive-mcp",
    subject,
  );
  const different = await connectGoogleDriveAccount(apis, actor, "other");
  await accept(download(workspace), [403]);
  const mismatch = await accept(download(different), [200]);
  expect(mismatch.body).toStrictEqual({ kind: "picker" });
  expect(calls).toHaveLength(0);
  const response = await accept(download(regular), [200]);
  expect(response.body).toStrictEqual({ kind: "file", content: "ZmlsZQ==" });
  expect(response.headers.get("cache-control")).toBe("no-store");
  expect(calls).toStrictEqual([
    {
      token: "Bearer drive-access-workspace",
      name: "download_file_content",
      input: {
        fileId: "presentation",
        exportMimeType:
          "application/vnd.openxmlformats-officedocument.presentationml.presentation",
      },
    },
  ]);
  await accept(download(regular, "denied"), [403]);
  expect(calls).toHaveLength(2);
});
