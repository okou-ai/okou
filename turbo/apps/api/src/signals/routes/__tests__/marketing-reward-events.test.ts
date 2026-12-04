import { taskProgress } from "./helpers/get-started-progress";
import { randomUUID } from "node:crypto";

import { expect, test } from "vitest";
import { testContext } from "../../../__tests__/test-context";

import { flushWaitUntilForTest } from "../../context/wait-until";

import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockCustomConnectorOAuth2Provider,
  mockGitHubConnectorOAuth,
} from "./helpers/api-bdd-connectors";

import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { uniqueSlackUserId } from "./helpers/slack-public-install";

const context = testContext();
const bdd = createBddApi(context);
const connectors = createConnectorBddApi(context);
async function connectGitHub(actor: ApiTestUser) {
  mockGitHubConnectorOAuth();
  const start = await connectors.startOauth(actor, "github", "oauth");
  const state = new URL(start.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected OAuth state");
  }
  await connectors.completeOauthCallback("github", {
    code: randomUUID(),
    state,
  });
  return connectors.readDefaultBuiltinAccount(actor, "github");
}

test("keeps distinct builtin and custom authorizations as product progress without funding them", async () => {
  const actor = bdd.user();
  await connectGitHub(actor);
  const provider = mockCustomConnectorOAuth2Provider(context);
  context.mocks.dns.resolve4.mockResolvedValue(["8.8.8.8"]);
  context.mocks.dns.resolve6.mockResolvedValue([]);
  const custom = await connectors.createCustomConnector(actor, {
    displayName: "Campaign OAuth source",
    kind: "http",
    prefixTemplates: [`${new URL(provider.tokenUrl).origin}/`],
    authMode: "oauth",
    fields: [],
    queryInjections: [],
    headerInjections: [
      { name: "Authorization", valueTemplate: "Bearer {{oauth.access_token}}" },
    ],
    oauthConfig: {
      providerAdapter: "standard",
      clientId: "source-test-client",
      clientSecret: "source-test-client-secret",
      authorizationUrl: provider.authorizationUrl,
      tokenUrl: provider.tokenUrl,
      tokenEndpointAuthMethod: "client_secret_post",
      pkceMethod: "S256",
      scopes: ["read"],
      authorizationParams: {},
    },
  });
  const authorization = new URL(
    await connectors.startCustomConnectorOAuth2(actor, custom.id),
  );
  const state = authorization.searchParams.get("state");
  if (!state) {
    throw new Error("Expected custom OAuth state");
  }
  await connectors.completeCustomConnectorOAuth2Callback({
    code: "source-test-code",
    state,
  });
  await flushWaitUntilForTest();
  await expect(
    taskProgress(context, actor, "connector"),
  ).resolves.toMatchObject({
    completedCount: 2,
    claimedCount: 0,
    earnedCredits: 0,
  });
});
test("manual and declined authorizations do not complete the OAuth task", async () => {
  const actor = bdd.user();
  await connectors.connectManualGrant(actor, "openai", "api-token", {
    apiKey: "manual-test-key",
  });
  mockGitHubConnectorOAuth();
  const start = await connectors.startOauth(actor, "github", "oauth");
  const state = new URL(start.authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected OAuth state");
  }
  await connectors.completeOauthCallback("github", {
    error: "access_denied",
    state,
  });
  await flushWaitUntilForTest();
  await expect(
    taskProgress(context, actor, "connector"),
  ).resolves.toMatchObject({
    completedCount: 0,
    earnedCredits: 0,
  });
});
test("attributes Slack installation only when an administrator binds the workspace", async () => {
  const integrations = createBddIntegrationApi(context);
  integrations.configureSlackAppMocks();
  const installed = await integrations.installSlackWorkspace(null);
  const actor = bdd.user({ orgRole: "org:admin" });
  const binding = {
    workspaceId: installed.teamId,
    slackUserId: uniqueSlackUserId(),
  };
  await integrations.connectSlackUser(actor, binding);
  await flushWaitUntilForTest();
  await expect(taskProgress(context, actor, "slack")).resolves.toMatchObject({
    completedCount: 0,
    earnedCredits: 0,
  });
  await integrations.installSlackWorkspace(actor, {
    teamId: installed.teamId,
    installerSlackUserId: binding.slackUserId,
  });
  const owned = await integrations.requestSlackIntegrationStatus(actor, [200]);
  expect(owned.body).toMatchObject({ isInstalled: true });
  await flushWaitUntilForTest();
  await expect(taskProgress(context, actor, "slack")).resolves.toMatchObject({
    completedCount: 1,
    claimedCount: 0,
    earnedCredits: 0,
  });
  await expect(
    taskProgress(
      context,
      bdd.user({ orgRole: "org:member", orgId: actor.orgId }),
      "slack",
    ),
  ).resolves.toBeUndefined();
});
