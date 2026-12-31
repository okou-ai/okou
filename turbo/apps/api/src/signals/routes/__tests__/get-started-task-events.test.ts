import { startOAuth } from "./helpers/connector-oauth-client";
import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/contracts/get-started";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { randomUUID } from "node:crypto";
import { customConnectorOAuth2Contract } from "@okouai/api-contracts/contracts/custom-connectors";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow } from "../../../lib/time";
import { customConnectorOAuth2Routes } from "../custom-connectors-oauth2";
import {
  createAgentPhoneBddApi,
  uniquePhoneHandle,
} from "./helpers/api-bdd-agentphone";
import type { ApiTestUser } from "./helpers/api-bdd";
import {
  createConnectorBddApi,
  mockCustomConnectorOAuth2Provider,
} from "./helpers/api-bdd-connectors";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import {
  taskProgress,
  useCreationRewards,
} from "./helpers/get-started-progress";
import { createRouteMocks } from "./helpers/route-test";
import { uniqueSlackUserId } from "./helpers/slack-public-install";

const context = testContext();
const integrations = createBddIntegrationApi(context);
const agentPhone = createAgentPhoneBddApi(context);
const connectors = createConnectorBddApi(context);

/** A Slack workspace installed anonymously; an org admin is ready to bind their Slack user. */
async function anonymousSlackWorkspace() {
  integrations.configureSlackAppMocks();
  const { teamId } = await integrations.installSlackWorkspace(null);
  const admin = integrations.user({ orgRole: "org:admin" });
  return { admin, teamId, slackUserId: uniqueSlackUserId() };
}

async function connectSlackUser(
  admin: ApiTestUser,
  workspaceId: string,
  slackUserId: string,
) {
  await integrations.connectSlackUser(admin, { workspaceId, slackUserId });
}

describe("Get Started task events", () => {
  it("get-started-task-events-004 preserves local iMessage task completion through repeated requests, switching and source deletion", async () => {
    integrations.configureAgentPhoneProvider();
    integrations.configureAgentPhoneWebhook();
    const capture = agentPhone.captureAgentPhoneSends();
    const occurredAt = "2026-01-01T08:00:00.000Z";
    mockNow(new Date(occurredAt));
    const member = integrations.user({ orgRole: "org:member" });
    const firstPhone = uniquePhoneHandle();
    const secondPhone = uniquePhoneHandle();
    const firstProof = await agentPhone.requestConnectLink(firstPhone, capture);
    const secondProof = await agentPhone.requestConnectLink(
      secondPhone,
      capture,
    );

    await integrations.requestConnectAgentPhone(member, firstProof, [200]);
    await integrations.requestConnectAgentPhone(member, firstProof, [200]);
    const afterFirstConnects = await taskProgress(context, member, "imessage");
    await integrations.requestConnectAgentPhone(member, secondProof, [409]);
    const switchBody = { ...secondProof, replacePhoneHandle: firstPhone };
    await integrations.requestConnectAgentPhone(member, switchBody, [200]);
    await integrations.requestConnectAgentPhone(member, switchBody, [200]);
    await integrations.requestUnlinkAgentPhone(member, [204]);
    const link = await integrations.getAgentPhoneLinkStatus(member);
    // Four eligibility changes and one progress refresh per new source fact.
    const channel = `user:${member.userId}`;
    expect(
      channelsPublishedTo(context.mocks, GET_STARTED_REWARDS_CHANGED_EVENT),
    ).toStrictEqual([channel, channel, channel, channel, channel, channel]);
    const afterUnlink = await taskProgress(context, member, "imessage");

    expect(afterFirstConnects).toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
    });
    expect(link.linked).toBeFalsy();
    expect(afterUnlink).toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
    });
  });

  it("get-started-task-events-002 records custom OAuth connection progress without funding credits", async () => {
    const refreshToken = `refresh-${randomUUID()}`;
    const clientSecret = `secret-${randomUUID()}`;
    const provider = mockCustomConnectorOAuth2Provider(context, {
      initialRefreshToken: refreshToken,
    });
    const member = integrations.user({ orgRole: "org:admin" });
    const connector = await connectors.createCustomConnector(member, {
      displayName: "Task Custom OAuth",
      prefixTemplates: [`https://custom-${randomUUID()}.example.test/`],
      fields: [],
      headerInjections: [
        {
          name: "Authorization",
          valueTemplate: "Bearer {{oauth.access_token}}",
        },
      ],
      queryInjections: [],
      authMode: "oauth",
      oauthConfig: {
        providerAdapter: "standard",
        clientId: "task-custom-client-id",
        clientSecret,
        authorizationUrl: provider.authorizationUrl,
        tokenUrl: provider.tokenUrl,
        tokenEndpointAuthMethod: "client_secret_post",
        pkceMethod: "S256",
        scopes: ["read"],
        authorizationParams: {},
      },
    });

    createRouteMocks(context).clerk.session(
      member.userId,
      member.orgId,
      member.orgRole,
    );
    const started = await accept(
      startOAuth(context, ({ extraHeaders, completion }) => {
        return setupApp({ context, routes: customConnectorOAuth2Routes })(
          customConnectorOAuth2Contract,
        ).start({
          extraHeaders,
          params: { id: connector.id },
          headers: { authorization: "Bearer clerk-session" },
          body: { completion, account: { intent: "add" } },
        });
      }),
      [200],
    );
    if (started.body.result !== "authorization") {
      throw new Error("Expected a custom OAuth authorization redirect");
    }
    const state = new URL(started.body.authorizationUrl).searchParams.get(
      "state",
    );
    if (!state) {
      throw new Error("Expected OAuth state");
    }
    const callback =
      await connectors.completeCustomConnectorOAuth2CallbackResult({
        state,
        code: `code-${randomUUID()}`,
      });
    expect(callback.body.status).toBe("success");

    expect(
      channelsPublishedTo(context.mocks, GET_STARTED_REWARDS_CHANGED_EVENT),
    ).toStrictEqual([`user:${member.userId}`]);
    await expect(
      taskProgress(context, member, "connector"),
    ).resolves.toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
    });
  });

  it("get-started-task-events-006 (1/3) records no Slack task completion when the admin binds their Slack user before admin authorization", async () => {
    const { admin, teamId, slackUserId } = await anonymousSlackWorkspace();

    await connectSlackUser(admin, teamId, slackUserId);

    await expect(taskProgress(context, admin, "slack")).resolves.toMatchObject({
      completedCount: 0,
      claimedCount: 0,
      earnedCredits: 0,
    });
  });

  it("get-started-task-events-006 (2/3) records Slack task completion after administrator authorization", async () => {
    const { admin, teamId, slackUserId } = await anonymousSlackWorkspace();
    await connectSlackUser(admin, teamId, slackUserId);

    await integrations.installSlackWorkspace(admin, {
      teamId,
      installerSlackUserId: slackUserId,
    });
    const status = await integrations.requestSlackIntegrationStatus(
      admin,
      [200],
    );

    expect(
      channelsPublishedTo(context.mocks, GET_STARTED_REWARDS_CHANGED_EVENT),
    ).toStrictEqual([
      `user:${admin.userId}`,
      `org:${admin.orgId}`,
      `user:${admin.userId}`,
    ]);
    expect(status.body).toMatchObject({ isInstalled: true });
    await expect(taskProgress(context, admin, "slack")).resolves.toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
    });
  });

  it("get-started-task-events-006 (3/3) preserves a single Slack task completion when the Slack user reconnects", async () => {
    integrations.configureSlackAppMocks();
    const admin = integrations.user({ orgRole: "org:admin" });
    const slackUserId = uniqueSlackUserId();
    const { teamId } = await integrations.installSlackWorkspace(admin, {
      installerSlackUserId: slackUserId,
    });
    const afterAuthorization = await taskProgress(context, admin, "slack");

    await connectSlackUser(admin, teamId, slackUserId);

    expect(afterAuthorization).toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
    });
    await expect(taskProgress(context, admin, "slack")).resolves.toMatchObject({
      completedCount: 1,
      claimedCount: 0,
      earnedCredits: 0,
    });
  });

  it("counts only the installer’s Slack connection towards their single messaging step", async () => {
    integrations.configureSlackAppMocks();
    integrations.configureAgentPhoneProvider();
    const admin = integrations.user({ orgRole: "org:admin" });
    await integrations.installSlackWorkspace(admin, {
      installerSlackUserId: uniqueSlackUserId(),
    });
    useCreationRewards(context);
    await expect(taskProgress(context, admin, "slack")).resolves.toMatchObject({
      completedCount: 1,
      canEarnMore: false,
    });
    await expect(
      taskProgress(context, admin, "imessage"),
    ).resolves.toBeUndefined();
    const colleague = integrations.user({
      orgId: admin.orgId,
      orgRole: "org:admin",
    });
    const personal = await taskProgress(context, colleague, "imessage");
    expect(personal).toMatchObject({ completedCount: 0, canEarnMore: true });
    expect(personal?.offersSlackAlternative).toBeUndefined();
  });
});
