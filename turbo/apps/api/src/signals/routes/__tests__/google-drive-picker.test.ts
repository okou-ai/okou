import { randomUUID } from "node:crypto";
import { chatConnectorAccessContract } from "@okouai/api-contracts/contracts/chat-connector-access";
import {
  chatThreadConnectorSelectionContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { connectorAccountsContract } from "@okouai/api-contracts/contracts/connector-accounts";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { googleDrivePickerContract } from "@okouai/api-contracts/contracts/google-drive-picker";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { afterEach, beforeEach, expect, test } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { chatConnectorAccessRoutes } from "../chat-connector-access";
import { chatThreadConnectorSelectionRoutes } from "../chat-threads-connector-selections";
import { chatThreadCreateRoutes } from "../chat-threads-create";
import { connectorAccountRoutes } from "../connector-accounts";
import { featureSwitchesRoutes } from "../feature-switches";
import { googleDrivePickerRoutes } from "../google-drive-picker";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockGoogleDriveConnectorOAuth,
} from "./helpers/api-bdd-connectors";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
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

test("pf-317 clears Picker access when the enabled member loses their organization session", async () => {
  const actor = session();
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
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

test("pf-318 keeps the saved Picker preference and the browser configuration in sync", async () => {
  const actor = session();
  const picker = client();
  const preferences = setupApp({ context, routes: featureSwitchesRoutes })(
    featureSwitchesContract,
  );
  const initial = await accept(picker.getConfig({ headers }), [200]);
  expect(initial.body).toStrictEqual(browserConfig);
  expect(initial.headers.get("cache-control")).toBe("no-store");
  const hiddenBody = {
    error: { code: "NOT_FOUND", message: "Not found" },
  };

  for (const enabled of [true, false]) {
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.GoogleDrivePicker]: enabled,
    });
    const saved = await accept(preferences.get({ headers }), [200]);
    expect(saved.body.switches[FeatureSwitchKey.GoogleDrivePicker]).toBe(
      enabled,
    );
    expect(
      saved.body.effectiveSwitches[FeatureSwitchKey.GoogleDrivePicker],
    ).toBe(enabled);
    const config = await accept(picker.getConfig({ headers }), [
      enabled ? 200 : 404,
    ]);
    expect(config.body).toStrictEqual(enabled ? browserConfig : hiddenBody);
    expect(config.headers.get("cache-control")).toBe("no-store");
  }

  await accept(preferences.delete({ headers }), [200]);
  const reset = await accept(preferences.get({ headers }), [200]);
  expect(reset.body.switches).not.toHaveProperty(
    FeatureSwitchKey.GoogleDrivePicker,
  );
  expect(reset.body.effectiveSwitches).toMatchObject({
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  expect(
    (await accept(picker.getConfig({ headers }), [200])).body,
  ).toStrictEqual(browserConfig);
});

test("pf-319 keeps independent Picker settings for a peer and for a second organization", async () => {
  const owner = session();
  const peer = { userId: `user_${randomUUID()}`, orgId: owner.orgId };
  const other = { userId: owner.userId, orgId: `org_${randomUUID()}` };
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  const picker = client();
  expect(
    (await accept(picker.getConfig({ headers }), [200])).body,
  ).toStrictEqual(browserConfig);

  for (const actor of [peer, other]) {
    mocks.clerk.session(actor.userId, actor.orgId, "org:member");
    expect(
      (await accept(picker.getConfig({ headers }), [200])).body,
    ).toStrictEqual(browserConfig);
  }
  await updateFeatureSwitchesForUser(context, other, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  await updateFeatureSwitchesForUser(context, peer, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  expect(
    (await accept(picker.getConfig({ headers }), [200])).body,
  ).toStrictEqual(browserConfig);

  mocks.clerk.session(owner.userId, owner.orgId, "org:member");
  expect(
    (await accept(picker.getConfig({ headers }), [200])).body,
  ).toStrictEqual(browserConfig);
  mocks.clerk.session(other.userId, other.orgId, "org:member");
  const configInOtherOrganization = await accept(
    picker.getConfig({ headers }),
    [404],
  );
  expect(configInOtherOrganization.body).toStrictEqual({
    error: { code: "NOT_FOUND", message: "Not found" },
  });
});

test.each([
  ["GOOGLE_OAUTH_CLIENT_ID", browserConfig.clientId],
  ["GOOGLE_PICKER_APP_ID", browserConfig.appId],
  ["GOOGLE_PICKER_API_KEY", browserConfig.developerKey],
] as const)(
  "pf-320 recovers Picker config on the same session after %s is restored",
  async (name, value) => {
    const actor = session();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.GoogleDrivePicker]: true,
    });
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

    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.GoogleDrivePicker]: false,
    });
    mockOptionalEnv(name, undefined);
    const hidden = await accept(picker.getConfig({ headers }), [404]);
    expect(hidden.body).toStrictEqual({
      error: { code: "NOT_FOUND", message: "Not found" },
    });
    expect(hidden.headers.get("cache-control")).toBe("no-store");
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
      ...chatThreadConnectorSelectionRoutes,
      ...chatConnectorAccessRoutes,
      ...connectorAccountRoutes,
    ],
  });
  return {
    picker: app(googleDrivePickerContract),
    threads: app(chatThreadsContract),
    selections: app(chatThreadConnectorSelectionContract),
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
) {
  const bddUser: ApiTestUser = {
    userId: actor.userId,
    email: `${label}@example.test`,
    orgId: actor.orgId,
    orgRole: "org:member",
  };
  mockGoogleDriveConnectorOAuth({
    userInfo: { id: randomUUID(), email: `${label}@example.test`, name: label },
  });
  const started = await apis.connectors.startOauth(
    bddUser,
    "google-drive",
    "oauth",
  );
  const state = new URL(started.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected Google Drive OAuth state");
  }
  const callback = await apis.connectors.completeOauthCallbackResult(
    "google-drive",
    { code: label, state },
  );
  expect(callback.body.status).toBe("success");
  const receipt = await accept(
    apis.accounts.oauthCompletion({
      headers: asUser(actor),
      params: { attemptId: started.oauthAttemptId },
      query: { kind: "builtin", connectorSlug: "google-drive" },
    }),
    [200],
  );
  return receipt.body.connectionId;
}

test("pf-345 (1/3) reuses the exact Google Drive connector account per default and Chat selection", async () => {
  const apis = pickerSessionApis();
  const owner = session();
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });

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

  const thread = await accept(
    apis.threads.create({
      headers: asUser(owner),
      body: { title: "Picker Account Thread" },
    }),
    [201],
  );
  await accept(
    apis.selections.update({
      headers: asUser(owner),
      params: { id: thread.body.id },
      body: { target: DRIVE_TARGET, connectionId: chatAccountId },
    }),
    [200],
  );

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

test("pf-345 (2/3) gates Picker sessions by switch, member isolation, and Chat account policy", async () => {
  const apis = pickerSessionApis();
  const owner = session();
  const peer = { userId: `user_${randomUUID()}`, orgId: owner.orgId };

  // Feature switch gates session access.
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.GoogleDrivePicker]: false,
  });
  const disabled = await accept(
    apis.picker.getSession({ headers: asUser(owner), body: {} }),
    [404],
  );
  expect(disabled.headers.get("cache-control")).toBe("no-store");

  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });
  await updateFeatureSwitchesForUser(context, peer, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });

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
  await updateFeatureSwitchesForUser(context, owner, {
    [FeatureSwitchKey.GoogleDrivePicker]: true,
  });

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
