import { randomUUID } from "node:crypto";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import { chatThreadConnectorSelectionContract } from "@okouai/api-contracts/contracts/chat-threads";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { http, HttpResponse } from "msw";
import { beforeEach, expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatThreadConnectorSelectionRoutes } from "../chat-threads-connector-selections";
import { connectorAccountRoutes } from "../connector-accounts";
import { googleDrivePickerRoutes } from "../google-drive-picker";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { mockClerkMembership } from "./helpers/api-bdd-clerk";
import {
  createConnectorBddApi,
  mockGoogleDriveConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createRunExecutionCredentials } from "./helpers/run-execution-credentials";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const mocks = createRouteMocks(context);
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
const chat = createChatFilesBddApi(context);
const runCredentials = createRunExecutionCredentials(context);
const target = { kind: "builtin", connectorSlug: "google-drive" } as const;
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

function accounts() {
  return setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  );
}

function chatAccess() {
  return setupApp({ context, routes: chatConnectorAccessRoutes })(
    chatConnectorAccessContract,
  );
}

function chatSelections() {
  return setupApp({ context, routes: chatThreadConnectorSelectionRoutes })(
    chatThreadConnectorSelectionContract,
  );
}

async function pickerOwner() {
  const actor = { ...bdd.user(), orgId: `org_${randomUUID()}` };
  mocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  return actor;
}

async function connectDrive(actor: ApiTestUser, code = "picker") {
  const started = await connectors.startOauth(actor, "google-drive", "oauth");
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Missing OAuth state");
  }
  const callback = await connectors.completeOauthCallbackResult(
    "google-drive",
    {
      code,
      state,
    },
  );
  expect(callback.body.status).toBe("success");
  const completed = await accept(
    accounts().oauthCompletion({
      headers,
      params: { attemptId: started.oauthAttemptId },
      query: target,
    }),
    [200],
  );
  return await connectors.readBuiltinConnectorAccount(
    actor,
    "google-drive",
    completed.body.connectionId,
  );
}

beforeEach(() => {
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", browserConfig.clientId);
  mockOptionalEnv("GOOGLE_PICKER_APP_ID", browserConfig.appId);
  mockOptionalEnv("GOOGLE_PICKER_API_KEY", browserConfig.developerKey);
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", "test-confidential-secret");
});

test("requires an authenticated organization session without caching denials", async () => {
  const anonymous = await accept(client().getConfig(), [401]);
  expect(anonymous.headers.get("cache-control")).toBe("no-store");
  mocks.clerk.session(`user_${randomUUID()}`, null);
  const noOrganization = await accept(client().getConfig({ headers }), [401]);
  expect(noOrganization.headers.get("cache-control")).toBe("no-store");
});

test("hides the default-off demo and honors saved enable and disable overrides", async () => {
  const actor = session();
  const hidden = await accept(client().getConfig({ headers }), [404]);
  expect(hidden.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
  expect(hidden.headers.get("cache-control")).toBe("no-store");

  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  const enabled = await accept(client().getConfig({ headers }), [200]);
  expect(enabled.body).toStrictEqual(browserConfig);
  expect(enabled.headers.get("cache-control")).toBe("no-store");

  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  const disabled = await accept(client().getConfig({ headers }), [404]);
  expect(disabled.body).toStrictEqual(hidden.body);
});

test("keeps demo opt-in scoped to the session's user and organization", async () => {
  const actor = session();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  await accept(client().getConfig({ headers }), [200]);

  mocks.clerk.session(`user_${randomUUID()}`, actor.orgId, "org:member");
  const peer = await accept(client().getConfig({ headers }), [404]);
  mocks.clerk.session(actor.userId, `org_${randomUUID()}`, "org:member");
  const otherOrganization = await accept(
    client().getConfig({ headers }),
    [404],
  );
  expect([peer.status, otherOrganization.status]).toStrictEqual([404, 404]);
});

test.each([
  "GOOGLE_OAUTH_CLIENT_ID",
  "GOOGLE_PICKER_APP_ID",
  "GOOGLE_PICKER_API_KEY",
])("reports unavailable configuration when %s is missing", async (name) => {
  const actor = session();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  mockOptionalEnv(name, undefined);

  const missing = await accept(client().getConfig({ headers }), [503]);
  expect(missing.body).toStrictEqual({
    error: {
      code: "NOT_CONFIGURED",
      message: "Google Drive Picker is not configured",
    },
  });
  expect(missing.headers.get("cache-control")).toBe("no-store");

  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  const hidden = await accept(client().getConfig({ headers }), [404]);
  expect(hidden.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
});

test("keeps session authentication, organization and feature denials uncached", async () => {
  const anonymous = await accept(client().getSession({ body: {} }), [401]);
  expect(anonymous.headers.get("cache-control")).toBe("no-store");
  mocks.clerk.session(`user_${randomUUID()}`, null);
  const noOrganization = await accept(
    client().getSession({ headers, body: {} }),
    [401],
  );
  expect(noOrganization.headers.get("cache-control")).toBe("no-store");
  const actor = session();
  const hidden = await accept(
    client().getSession({ headers, body: {} }),
    [404],
  );
  expect(hidden.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
  expect(hidden.headers.get("cache-control")).toBe("no-store");
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  expect(
    (await accept(client().getSession({ headers, body: {} }), [200])).body,
  ).toStrictEqual({ kind: "connect" });
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  expect(
    (await accept(client().getSession({ headers, body: {} }), [404])).body,
  ).toStrictEqual(hidden.body);
});

test("offers connection only when the current owner has no saved Drive account", async () => {
  const actor = await pickerOwner();
  const empty = await accept(client().getSession({ headers, body: {} }), [200]);
  expect(empty.body).toStrictEqual({ kind: "connect" });
  expect(empty.headers.get("cache-control")).toBe("no-store");
  const thread = await chat.createThread(actor, { model: null });
  const ownedChat = await accept(
    client().getSession({ headers, body: { chatThreadId: thread.id } }),
    [200],
  );
  expect(ownedChat.body).toStrictEqual({ kind: "connect" });
  expect(ownedChat.headers.get("cache-control")).toBe("no-store");
});

test("rejects non-session credentials without publishing account credentials", async () => {
  const actor = await pickerOwner();
  const cli = await createRunsApi(context).createCliToken(actor);
  mockClerkMembership(context, actor, actor.orgRole ?? "org:member");
  const pat = await accept(
    client().getSession({
      headers: { authorization: `Bearer ${cli.token}` },
      body: {},
    }),
    [403],
  );
  expect(pat.body).toStrictEqual({
    error: {
      code: "FORBIDDEN",
      message: "This endpoint does not accept the provided credential type",
    },
  });
  expect(pat.headers.get("cache-control")).toBe("no-store");
  const execution = await runCredentials.forActor(actor);
  for (const token of [execution.token, execution.sandboxToken]) {
    const denied = await accept(
      client().getSession({
        headers: { authorization: `Bearer ${token}` },
        body: {},
      }),
      [403],
    );
    expect(denied.body).toStrictEqual({
      error: {
        code: "FORBIDDEN",
        message: "This endpoint is not available for sandbox tokens",
      },
    });
    expect(denied.headers.get("cache-control")).toBe("no-store");
  }
});

test.each([
  { chatThreadId: "invalid" },
  { connectionId: "invalid" },
  { extra: true },
])(
  "validates the strict session request without caching the error: %j",
  async (body) => {
    await pickerOwner();
    const raw = setupRawAppRequest({
      context,
      routes: googleDrivePickerRoutes,
    });
    const invalid = await raw("/api/google-drive-picker/session", {
      method: "POST",
      headers: { ...headers, "content-type": "application/json" },
      body: JSON.stringify(body),
    });
    expect(invalid.status).toBe(400);
    expect(invalid.body).toMatchObject({ error: { code: "BAD_REQUEST" } });
    expect(invalid.headers.get("cache-control")).toBe("no-store");
  },
);

test("reports unavailable session configuration without leaking saved credentials", async () => {
  const actor = await pickerOwner();
  mockGoogleDriveConnectorOAuth();
  await connectDrive(actor);
  mockOptionalEnv("GOOGLE_PICKER_API_KEY", undefined);
  const unavailable = await accept(
    client().getSession({ headers, body: {} }),
    [503],
  );
  expect(unavailable.body).toStrictEqual({
    error: {
      code: "NOT_CONFIGURED",
      message: "Google Drive Picker is not configured",
    },
  });
  expect(unavailable.headers.get("cache-control")).toBe("no-store");
});

test("uses the exact member default and the owned Chat's different current account", async () => {
  const actor = await pickerOwner();
  mockGoogleDriveConnectorOAuth({
    userInfo: {
      id: "picker-default",
      email: "default@example.test",
      name: "Default",
    },
  });
  const fallback = await connectDrive(actor, "default");
  mockGoogleDriveConnectorOAuth({
    userInfo: {
      id: "picker-current",
      email: "current@example.test",
      name: "Current",
    },
  });
  const current = await connectDrive(actor, "current");
  const thread = await chat.createThread(actor, { model: null });
  await accept(
    chatSelections().update({
      headers,
      params: { id: thread.id },
      body: { target, connectionId: current.id },
    }),
    [200],
  );
  const defaultSession = await accept(
    client().getSession({ headers, body: {} }),
    [200],
  );
  expect(defaultSession.body).toStrictEqual({
    kind: "ready",
    connectionId: fallback.id,
    accessToken: "drive-access-default",
    expiresAt: fallback.tokenExpiresAt,
  });
  const otherInChat = await accept(
    client().getSession({
      headers,
      body: { chatThreadId: thread.id, connectionId: fallback.id },
    }),
    [200],
  );
  expect(otherInChat.body).toStrictEqual(defaultSession.body);
  const otherInNewChat = await accept(
    client().getSession({ headers, body: { connectionId: current.id } }),
    [200],
  );
  const chatSession = await accept(
    client().getSession({ headers, body: { chatThreadId: thread.id } }),
    [200],
  );
  expect(chatSession.body).toStrictEqual({
    kind: "ready",
    connectionId: current.id,
    accessToken: "drive-access-current",
    expiresAt: current.tokenExpiresAt,
  });
  expect(otherInNewChat.body).toStrictEqual(chatSession.body);
  expect(otherInChat.headers.get("cache-control")).toBe("no-store");
  expect(chatSession.headers.get("cache-control")).toBe("no-store");
  const config = await accept(client().getConfig({ headers }), [200]);
  expect(config.body).toStrictEqual({
    ...browserConfig,
    clientId: "google-client-id",
  });
});

test("keeps saved but disabled Chat accounts distinct from no account", async () => {
  const actor = await pickerOwner();
  mockGoogleDriveConnectorOAuth();
  const account = await connectDrive(actor);
  const thread = await chat.createThread(actor, { model: null });
  await accept(
    chatAccess().updateAccountPolicy({
      headers,
      params: { connectionId: account.id },
      body: { target, policy: "deny" },
    }),
    [200],
  );
  const unresolved = await accept(
    client().getSession({ headers, body: { chatThreadId: thread.id } }),
    [200],
  );
  expect(unresolved.body).toStrictEqual({ kind: "account-required" });
  expect(unresolved.headers.get("cache-control")).toBe("no-store");
  const denied = await accept(
    client().getSession({
      headers,
      body: { chatThreadId: thread.id, connectionId: account.id },
    }),
    [403],
  );
  const missing = await accept(
    client().getSession({
      headers,
      body: { chatThreadId: thread.id, connectionId: randomUUID() },
    }),
    [403],
  );
  expect(denied.body).toStrictEqual(missing.body);
  expect(denied.headers.get("cache-control")).toBe("no-store");
  await expect(
    accept(client().getSession({ headers, body: {} }), [200]),
  ).resolves.toMatchObject({ body: { kind: "account-required" } });
});

test("denies another user's or organization's thread before resolving saved accounts", async () => {
  const actor = await pickerOwner();
  mockGoogleDriveConnectorOAuth();
  const account = await connectDrive(actor);
  const thread = await chat.createThread(actor, { model: null });
  for (const peer of [
    { ...actor, userId: `user_${randomUUID()}` },
    { ...actor, orgId: `org_${randomUUID()}` },
  ]) {
    mocks.clerk.session(peer.userId, peer.orgId, peer.orgRole);
    await updateFeatureSwitchesForUser(context, peer, {
      [FeatureSwitchKey.GoogleDrivePicker]: true,
    });
    const denied = await accept(
      client().getSession({
        headers,
        body: { chatThreadId: thread.id, connectionId: account.id },
      }),
      [404],
    );
    const missing = await accept(
      client().getSession({ headers, body: { chatThreadId: randomUUID() } }),
      [404],
    );
    expect(denied.body).toStrictEqual(missing.body);
    expect(denied.body).toStrictEqual({
      error: {
        code: "CHAT_THREAD_NOT_FOUND",
        message: "Chat thread not found",
      },
    });
    expect(denied.headers.get("cache-control")).toBe("no-store");
    await expect(
      accept(
        client().getSession({ headers, body: { connectionId: account.id } }),
        [403],
      ),
    ).resolves.toMatchObject({
      body: {
        error: {
          code: "FORBIDDEN",
          message: "Google Drive account is unavailable",
        },
      },
    });
    expect(
      (await accept(client().getSession({ headers, body: {} }), [200])).body,
    ).toStrictEqual({ kind: "connect" });
  }
});

test.each(["drive", "drive.readonly", "drive.file"])(
  "accepts a live OAuth token with the %s scope",
  async (scope) => {
    const actor = await pickerOwner();
    mockGoogleDriveConnectorOAuth();
    server.use(
      http.post("https://oauth2.googleapis.com/token", () => {
        return HttpResponse.json({
          access_token: "scoped-picker-access",
          refresh_token: "scoped-picker-refresh",
          expires_in: 3600,
          scope: `https://www.googleapis.com/auth/${scope}`,
        });
      }),
    );
    const account = await connectDrive(actor);
    const ready = await accept(
      client().getSession({ headers, body: {} }),
      [200],
    );
    expect(ready.body).toStrictEqual({
      kind: "ready",
      connectionId: account.id,
      accessToken: "scoped-picker-access",
      expiresAt: account.tokenExpiresAt,
    });
    expect(ready.headers.get("cache-control")).toBe("no-store");
  },
);

test("reauthorizes the exact saved account when its granted scope cannot open Picker", async () => {
  const actor = await pickerOwner();
  mockGoogleDriveConnectorOAuth();
  server.use(
    http.post("https://oauth2.googleapis.com/token", () => {
      return HttpResponse.json({
        access_token: "unusable-picker-access",
        refresh_token: "unusable-picker-refresh",
        expires_in: 3600,
        scope: "https://www.googleapis.com/auth/userinfo.email",
      });
    }),
  );
  const account = await connectDrive(actor);
  const authorize = await accept(
    client().getSession({ headers, body: {} }),
    [200],
  );
  expect(authorize.body).toStrictEqual({
    kind: "authorize",
    connectionId: account.id,
    authMethod: "oauth",
  });
  expect(authorize.headers.get("cache-control")).toBe("no-store");
});

test.each([3_600_001, 3_570_000])(
  "refreshes and persists an expired or nearly expired exact account after %i ms",
  async (elapsed) => {
    const actor = await pickerOwner();
    const issuedAt = now();
    mockNow(issuedAt);
    mockGoogleDriveConnectorOAuth({
      refreshOutcome: { type: "ok", accessToken: "refreshed-picker-access" },
    });
    const account = await connectDrive(actor);
    mockNow(issuedAt + elapsed);
    const expected = {
      kind: "ready",
      connectionId: account.id,
      accessToken: "refreshed-picker-access",
      expiresAt: new Date(now() + 3_600_000).toISOString(),
    };
    const refreshed = await accept(
      client().getSession({ headers, body: {} }),
      [200],
    );
    expect(refreshed.body).toStrictEqual(expected);
    expect(refreshed.headers.get("cache-control")).toBe("no-store");
    const saved = await connectors.readBuiltinConnectorAccount(
      actor,
      "google-drive",
      account.id,
    );
    expect(saved.tokenExpiresAt).toBe(expected.expiresAt);
    expect(
      (await accept(client().getSession({ headers, body: {} }), [200])).body,
    ).toStrictEqual(expected);
  },
);

test("reuses the published winner when concurrent sessions refresh the same account", async () => {
  const actor = await pickerOwner();
  const issuedAt = now();
  mockNow(issuedAt);
  mockGoogleDriveConnectorOAuth();
  const account = await connectDrive(actor);
  mockNow(issuedAt + 3_600_001);
  const firstStarted = createDeferredPromise<void>(context.signal);
  const bothStarted = createDeferredPromise<void>(context.signal);
  const releaseLoser = createDeferredPromise<void>(context.signal);
  let refreshRequests = 0;
  server.use(
    http.post("https://oauth2.googleapis.com/token", async () => {
      const requestNumber = ++refreshRequests;
      if (requestNumber === 1) {
        firstStarted.resolve();
        await bothStarted.promise;
      } else if (requestNumber === 2) {
        if (!bothStarted.settled()) {
          bothStarted.resolve();
        }
        await releaseLoser.promise;
      } else {
        throw new Error("Picker must not retry a losing provider refresh");
      }
      return HttpResponse.json({
        access_token:
          requestNumber === 1
            ? "winning-picker-access"
            : "losing-picker-access",
        expires_in: 3600,
      });
    }),
  );
  const first = client().getSession({ headers, body: {} });
  const requests = [first];
  const coordinated = await settleIncludingAbort(async () => {
    const beforeFirst = await Promise.race([firstStarted.promise, first]);
    if (beforeFirst) {
      throw new Error(
        `First Picker session returned ${String(beforeFirst.status)} before refreshing`,
      );
    }
    const second = client().getSession({ headers, body: {} });
    requests.push(second);
    const beforeBoth = await Promise.race([bothStarted.promise, first, second]);
    if (beforeBoth) {
      throw new Error(
        `Picker session returned ${String(beforeBoth.status)} before both refreshes started`,
      );
    }
    return { winner: await accept(first, [200]), second };
  });
  if (!bothStarted.settled()) {
    bothStarted.resolve();
  }
  if (!releaseLoser.settled()) {
    releaseLoser.resolve();
  }
  await Promise.allSettled(requests);
  if (!coordinated.ok) {
    throw coordinated.error;
  }
  const { winner, second } = coordinated.value;
  const expected = {
    kind: "ready",
    connectionId: account.id,
    accessToken: "winning-picker-access",
    expiresAt: new Date(now() + 3_600_000).toISOString(),
  };
  const loser = await accept(second, [200]);
  expect(winner.body).toStrictEqual(expected);
  expect(winner.headers.get("cache-control")).toBe("no-store");
  expect(loser.body).toStrictEqual(expected);
  expect(loser.headers.get("cache-control")).toBe("no-store");
  expect(refreshRequests).toBe(2);
});

test.each(["missing-refresh", "revoked"] as const)(
  "returns exact-account reauthorization for %s without releasing credentials",
  async (reason) => {
    const actor = await pickerOwner();
    const issuedAt = now();
    mockNow(issuedAt);
    mockGoogleDriveConnectorOAuth({
      omitRefreshToken: reason === "missing-refresh",
    });
    const account = await connectDrive(actor);
    mockNow(issuedAt + 3_600_001);
    const expected = {
      kind: "authorize",
      connectionId: account.id,
      authMethod: "oauth",
    };
    expect(
      (await accept(client().getSession({ headers, body: {} }), [200])).body,
    ).toStrictEqual(expected);
    if (reason === "revoked") {
      // Even a formerly live token must not escape after provider revocation is recorded.
      mockNow(issuedAt + 1000);
      const reconnect = await accept(
        client().getSession({ headers, body: {} }),
        [200],
      );
      expect(reconnect.body).toStrictEqual(expected);
      expect(reconnect.headers.get("cache-control")).toBe("no-store");
    }
  },
);

test("keeps transient provider or client-configuration failures unavailable rather than reconnecting", async () => {
  const actor = await pickerOwner();
  const issuedAt = now();
  mockNow(issuedAt);
  mockGoogleDriveConnectorOAuth({ refreshOutcome: { type: "server-error" } });
  await connectDrive(actor);
  mockNow(issuedAt + 3_600_001);
  const provider = await accept(
    client().getSession({ headers, body: {} }),
    [503],
  );
  expect(provider.body).toStrictEqual({
    error: {
      code: "PROVIDER_UNAVAILABLE",
      message: "Google Drive authorization is temporarily unavailable",
    },
  });
  expect(provider.headers.get("cache-control")).toBe("no-store");
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", undefined);
  const unconfigured = await accept(
    client().getSession({ headers, body: {} }),
    [503],
  );
  expect(unconfigured.body).toStrictEqual({
    error: {
      code: "NOT_CONFIGURED",
      message: "Google Drive OAuth is not configured",
    },
  });
  expect(unconfigured.headers.get("cache-control")).toBe("no-store");
  mockGoogleDriveConnectorOAuth({
    refreshOutcome: { type: "ok", accessToken: "recovered-picker-access" },
  });
  expect(
    (await accept(client().getSession({ headers, body: {} }), [200])).body,
  ).toMatchObject({ kind: "ready", accessToken: "recovered-picker-access" });
});

test("does not publish unknown-lifetime tokens and can refresh them into a known valid session", async () => {
  const actor = await pickerOwner();
  const issuedAt = now();
  mockNow(issuedAt);
  mockGoogleDriveConnectorOAuth();
  const account = await connectDrive(actor);
  mockNow(issuedAt + 3_600_001);
  server.use(
    http.post("https://oauth2.googleapis.com/token", () => {
      return HttpResponse.json({
        access_token: "unknown-lifetime-picker-access",
      });
    }),
  );
  const authorize = await accept(
    client().getSession({ headers, body: {} }),
    [200],
  );
  expect(authorize.body).toStrictEqual({
    kind: "authorize",
    connectionId: account.id,
    authMethod: "oauth",
  });
  expect(authorize.headers.get("cache-control")).toBe("no-store");
  const saved = await connectors.readBuiltinConnectorAccount(
    actor,
    "google-drive",
    account.id,
  );
  expect(saved.tokenExpiresAt).toBeNull();
  mockGoogleDriveConnectorOAuth({
    refreshOutcome: { type: "ok", accessToken: "known-lifetime-picker-access" },
  });
  const ready = await accept(client().getSession({ headers, body: {} }), [200]);
  expect(ready.body).toStrictEqual({
    kind: "ready",
    connectionId: account.id,
    accessToken: "known-lifetime-picker-access",
    expiresAt: new Date(now() + 3_600_000).toISOString(),
  });
});

test.each(["switch-current", "delete", "disable", "disable-explicit"] as const)(
  "does not publish an awaited refresh after the account is changed: %s",
  async (change) => {
    const actor = await pickerOwner();
    const issuedAt = now();
    mockNow(issuedAt);
    mockGoogleDriveConnectorOAuth({
      userInfo: {
        id: "refresh-fallback",
        email: "fallback@example.test",
        name: "Fallback",
      },
    });
    const fallback = await connectDrive(actor, "fallback");
    mockGoogleDriveConnectorOAuth({
      userInfo: {
        id: "refresh-selected",
        email: "selected@example.test",
        name: "Selected",
      },
    });
    const selected = await connectDrive(actor, "selected");
    const thread = await chat.createThread(actor, { model: null });
    await accept(
      chatSelections().update({
        headers,
        params: { id: thread.id },
        body: { target, connectionId: selected.id },
      }),
      [200],
    );
    mockNow(issuedAt + 3_600_001);
    const entered = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<void>(context.signal);
    server.use(
      http.post("https://oauth2.googleapis.com/token", async () => {
        entered.resolve();
        await release.promise;
        return HttpResponse.json({
          access_token: "obsolete-picker-access",
          expires_in: 3600,
        });
      }),
    );
    const pending = client().getSession({
      headers,
      body: {
        chatThreadId: thread.id,
        ...(change === "disable-explicit" ? { connectionId: selected.id } : {}),
      },
    });
    await entered.promise;
    if (change === "switch-current") {
      await accept(
        chatSelections().update({
          headers,
          params: { id: thread.id },
          body: { target, connectionId: fallback.id },
        }),
        [200],
      );
    } else if (change === "delete") {
      await accept(
        accounts().delete({
          headers,
          params: { connectionId: selected.id },
          body: { target },
        }),
        [200],
      );
    } else {
      await accept(
        chatAccess().updateAccountPolicy({
          headers,
          params: { connectionId: selected.id },
          body: { target, policy: "deny" },
        }),
        [200],
      );
    }
    release.resolve();
    const denied = await accept(pending, [403]);
    expect(denied.body).toStrictEqual({
      error: {
        code: "FORBIDDEN",
        message: "Google Drive account is unavailable",
      },
    });
    expect(denied.headers.get("cache-control")).toBe("no-store");
  },
);
