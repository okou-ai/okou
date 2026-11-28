import { randomUUID } from "node:crypto";

import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";
import type { RunFailureReasonToken } from "@okouai/api-contracts/contracts/run-failure-reasons";
import { chatThreadRoutes } from "../chat-threads";
import {
  integrationsPhoneDownloadFileContract,
  integrationsPhoneMessageContract,
} from "@okouai/api-contracts/contracts/integrations";
import { integrationsAgentPhoneContract } from "@okouai/api-contracts/contracts/integrations-agentphone";
import { integrationsPhoneMessageRoutes } from "../integrations-phone-message";
import { integrationsPhoneDownloadFileRoutes } from "../integrations-phone-download-file";
import { integrationsAgentPhoneGroupRoutes } from "../integrations-agentphone-groups";
import { mockClerkUsers } from "./helpers/clerk-users";
import { webFileUrlRoutes } from "../web-file-url";
import { addRecoverySubscription } from "./helpers/subscription-recovery";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { installWorkflowVolumeS3Fixture } from "./helpers/workflow-volume-s3";
import { billingUsagePackCreditsContract } from "@okouai/api-contracts/contracts/billing";
import { GET_STARTED_REWARDS_CHANGED_EVENT } from "@okouai/api-contracts/contracts/get-started";
import { HttpResponse, http } from "msw";
import { beforeAll, describe, expect, it, onTestFinished } from "vitest";

import { createApiTestKmsClient } from "../../../__tests__/secret-kms";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { clearMockedEnv, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { setSecretKmsClientForTests } from "../../../lib/secret-kms-client";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { billingUsagePackCreditsRoutes } from "../billing-usage-pack-credits";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  AGENTPHONE_BDD_AGENT_ID,
  AGENTPHONE_BDD_PHONE_NUMBER,
  bddGroupId,
  createAgentPhoneBddApi,
  uniqueConversationId,
  uniquePhoneHandle,
  type AgentPhoneSendCapture,
} from "./helpers/api-bdd-agentphone";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import {
  marketingRewardConsumer,
  settleMarketingRequest,
} from "./helpers/marketing-reward-consumer";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createRouteMocks } from "./helpers/route-test";
import {
  generatedStripeCustomerId,
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
} from "./helpers/stripe-billing-webhook";

const context = testContext();

const AGENTPHONE_API_BASE_URL = "https://api.agentphone.test";
const AUTH_HEADERS = Object.freeze({ authorization: "Bearer clerk-session" });

function expectProp<T extends object, K extends string>(
  body: T,
  key: K,
): Extract<T, Record<K, unknown>> {
  if (!(key in body)) {
    throw new Error(`Expected property ${key} on response body`);
  }
  const hasKey = (value: T): value is Extract<T, Record<K, unknown>> => {
    return key in value;
  };
  if (!hasKey(body)) {
    throw new Error(`Expected property ${key} on response body`);
  }
  return body;
}

function expectErrorBody(body: object): {
  readonly error: { readonly message: string; readonly code: string };
} {
  if (
    !("error" in body) ||
    typeof body.error !== "object" ||
    body.error === null ||
    !("code" in body.error) ||
    typeof body.error.code !== "string" ||
    !("message" in body.error) ||
    typeof body.error.message !== "string"
  ) {
    throw new Error("Expected error body");
  }
  return { error: { code: body.error.code, message: body.error.message } };
}

function expectLinkedPhoneHandle(
  status:
    | { readonly linked: true; readonly phoneHandle: string }
    | { readonly linked: false },
): string {
  if (!status.linked) {
    throw new Error("Expected linked AgentPhone status");
  }
  return status.phoneHandle;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null;
}

function firstHttpsUrl(text: string | undefined): URL {
  if (!text) {
    throw new Error("Expected message text containing an HTTPS URL");
  }
  const token = text.split(/\s+/u).find((part) => {
    return part.startsWith("https://");
  });
  if (!token) {
    throw new Error(`Expected an HTTPS URL in: ${text}`);
  }
  return new URL(token);
}

function connectRequestFromPrompt(text: string | undefined) {
  const url = firstHttpsUrl(text);
  const timestamp = Number(url.searchParams.get("ts") ?? "");
  if (!Number.isFinite(timestamp)) {
    throw new Error("Expected finite ts query parameter in connect URL");
  }
  return {
    phoneHandle: url.searchParams.get("handle") ?? "",
    agentphoneAgentId: url.searchParams.get("agent") ?? "",
    timestamp,
    signature: url.searchParams.get("sig") ?? "",
    channel: url.searchParams.get("channel") ?? undefined,
  };
}

function setupAgentPhoneSuite() {
  onTestFinished(() => {
    clearMockNow();
  });
  return createAgentPhoneSuite();
}

function createAgentPhoneSuite() {
  mockEnv("APP_URL", "https://app.okou.test");
  mockEnv("ENV", "development");
  const bdd = createBddApi(context);
  const integrations = createBddIntegrationApi(context);
  const agentPhone = createAgentPhoneBddApi(context);
  integrations.configureAgentPhoneProvider();
  integrations.configureAgentPhoneWebhook();
  const sends = agentPhone.captureAgentPhoneSends();
  const reactions = agentPhone.captureAgentPhoneReactions();

  async function linkWithCode(
    actor: ApiTestUser,
    handle: string,
    channel: "imessage" | "sms" = "imessage",
  ) {
    const issued = await integrations.requestCreateAgentPhoneLinkCode(
      actor,
      [200],
    );
    await agentPhone.postAgentPhoneInboundMessage({
      channel,
      from: handle,
      body: issued.body.code,
    });
    return issued.body;
  }

  function overrideConversationRoster(
    conversationId: string,
    participants: readonly string[],
  ): void {
    server.use(
      http.get(
        `${AGENTPHONE_API_BASE_URL}/v1/conversations/:id`,
        ({ params }) => {
          if (String(params.id) !== conversationId) {
            return HttpResponse.json({ participants: [] });
          }
          return HttpResponse.json({
            participants: participants.map((identifier) => {
              return { identifier, name: null };
            }),
          });
        },
      ),
    );
  }

  function mockWorkspaceName(actor: ApiTestUser, name: string): void {
    context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
      id: actor.orgId,
      slug: `org-${(actor.orgId ?? "ws").slice(-8)}`,
      name,
      createdBy: actor.userId,
    });
  }

  async function provisionProMember(
    actor: ApiTestUser,
    workspaceName?: string,
  ): Promise<void> {
    if (!actor.orgId) {
      throw new Error("Expected organization on Pro member");
    }
    await postSubscriptionInvoicePaid(context.signal, {
      orgId: actor.orgId,
      userId: actor.userId,
      tier: "pro",
      customerId: generatedStripeCustomerId(),
      subscriptionId: generatedStripeSubscriptionId(),
      currentPeriodEnd: new Date(now() + 30 * 24 * 60 * 60 * 1000),
    });
    if (workspaceName) {
      mockWorkspaceName(actor, workspaceName);
    }
  }

  return {
    bdd,
    integrations,
    agentPhone,
    sends,
    reactions,
    linkWithCode,
    overrideConversationRoster,
    mockWorkspaceName,
    provisionProMember,
  };
}

function expectThreePartWelcome(
  messages: AgentPhoneSendCapture["messages"],
  toHandle: string,
  firstReplyToMessageId?: string,
): void {
  expect(messages).toHaveLength(3);
  const [first, second, third] = messages;
  expect(first?.toNumber).toBe(toHandle);
  expect(first?.conversationId).toBeUndefined();
  expect(first?.mediaUrl).toBeUndefined();
  expect(first?.mediaUrls).toStrictEqual([]);
  expect(first?.body).toContain("Your phone number is now connected to Okou.");
  if (firstReplyToMessageId !== undefined) {
    expect(first?.replyToMessageId).toBe(firstReplyToMessageId);
  }
  expect(second?.toNumber).toBe(toHandle);
  expect(second?.conversationId).toBeUndefined();
  expect(second?.replyToMessageId).toBeUndefined();
  expect(second?.mediaUrl).toBeUndefined();
  expect(second?.mediaUrls).toStrictEqual([]);
  expect(second?.body).toBeTruthy();
  expect(third?.toNumber).toBe(toHandle);
  expect(third?.conversationId).toBeUndefined();
  expect(third?.replyToMessageId).toBeUndefined();
  expect(third?.mediaUrl).toBeUndefined();
  expect(third?.mediaUrls).toStrictEqual([]);
  expect(third?.body).toContain("What would you like to start with?");
}

describe("INT-03: AgentPhone linked-run lifecycle through public APIs", () => {
  it("agentphone.bdd-059 links an AgentPhone user through the provider connect prompt", async () => {
    const suite = setupAgentPhoneSuite();
    const owner = suite.bdd.user();
    const phone = uniquePhoneHandle();

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "hi",
    });
    const prompt = suite.sends.messages.at(-1);
    const connectBody = connectRequestFromPrompt(prompt?.body);
    await suite.integrations.requestConnectAgentPhone(
      owner,
      connectBody,
      [200],
    );

    expect(suite.sends.messages.at(-1)?.toNumber).toBe(phone);
    expect(suite.sends.messages.at(-1)?.agentId).toBe(AGENTPHONE_BDD_AGENT_ID);
    const status = await suite.integrations.getAgentPhoneLinkStatus(owner);
    expect(status.linked).toBeTruthy();
    expect(expectLinkedPhoneHandle(status)).toBe(phone);
  });

  it("agentphone.bdd-005 lets a recipient add an iMessage reaction to a group message received before connecting", async () => {
    const suite = setupAgentPhoneSuite();
    const firstUser = suite.bdd.user();
    const secondUser = suite.bdd.user();
    const firstPhone = uniquePhoneHandle();
    const secondPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      firstUser,
      firstPhone,
      suite.sends,
    );
    const messageId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: firstPhone,
      body: "The launch went well",
      conversationId,
      isGroup: true,
      participants: [
        { identifier: firstPhone },
        { identifier: secondPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      secondUser,
      secondPhone,
      suite.sends,
    );

    const response = await suite.integrations.requestSendPhoneReaction(
      secondUser,
      { messageId, reaction: "love" },
      [200],
    );
    expect(expectProp(response.body, "ok").ok).toBeTruthy();
    expect(suite.reactions).toStrictEqual([{ messageId, reaction: "love" }]);
  });

  it("agentphone.bdd-006 denies iMessage reactions to another account's dm", async () => {
    const suite = setupAgentPhoneSuite();
    const owner = suite.bdd.user();
    const sameOrgPeer = suite.bdd.user({ orgId: owner.orgId });
    const foreignOrgOwner = suite.bdd.user({ userId: owner.userId });
    const ownerPhone = uniquePhoneHandle();
    const peerPhone = uniquePhoneHandle();

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      owner,
      ownerPhone,
      suite.sends,
    );
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      sameOrgPeer,
      peerPhone,
      suite.sends,
    );
    const messageId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: ownerPhone,
      body: "/help",
    });

    await suite.integrations.requestSendPhoneReaction(
      sameOrgPeer,
      { messageId, reaction: "like" },
      [404],
    );
    await suite.integrations.requestSendPhoneReaction(
      foreignOrgOwner,
      { messageId, reaction: "like" },
      [404],
    );
    await suite.integrations.requestSendPhoneReaction(
      null,
      { messageId, reaction: "like" },
      [401],
    );
    expect(suite.reactions).toHaveLength(0);
  });

  it("agentphone.bdd-007 denies iMessage reactions to another account's group", async () => {
    const suite = setupAgentPhoneSuite();
    const owner = suite.bdd.user();
    const sameOrgPeer = suite.bdd.user({ orgId: owner.orgId });
    const foreignOrgOwner = suite.bdd.user({ userId: owner.userId });
    const ownerPhone = uniquePhoneHandle();
    const peerPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      owner,
      ownerPhone,
      suite.sends,
    );
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      sameOrgPeer,
      peerPhone,
      suite.sends,
    );
    const messageId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: ownerPhone,
      body: "/help",
      conversationId,
      isGroup: true,
      participants: [
        { identifier: ownerPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });

    await suite.integrations.requestSendPhoneReaction(
      sameOrgPeer,
      { messageId, reaction: "like" },
      [404],
    );
    await suite.integrations.requestSendPhoneReaction(
      foreignOrgOwner,
      { messageId, reaction: "like" },
      [404],
    );
    await suite.integrations.requestSendPhoneReaction(
      null,
      { messageId, reaction: "like" },
      [401],
    );
    expect(suite.reactions).toHaveLength(0);
  });

  it("agentphone.bdd-008 denies an iMessage reaction for a departed member", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const memberPhone = uniquePhoneHandle();
    const otherPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      memberPhone,
      suite.sends,
    );
    const messageId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: memberPhone,
      body: "Ordinary group update",
      conversationId,
      isGroup: true,
      participants: [
        { identifier: memberPhone },
        { identifier: otherPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });
    suite.overrideConversationRoster(conversationId, [
      otherPhone,
      AGENTPHONE_BDD_PHONE_NUMBER,
    ]);

    await suite.integrations.requestSendPhoneReaction(
      member,
      { messageId, reaction: "like" },
      [404],
    );
    expect(suite.reactions).toHaveLength(0);
  });

  it("agentphone.bdd-010 rejects an iMessage reaction to sms", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const phone = uniquePhoneHandle();

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      phone,
      suite.sends,
    );
    const messageId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "/help",
    });

    const response = await suite.integrations.requestSendPhoneReaction(
      member,
      { messageId, reaction: "like" },
      [400],
    );
    expect(expectErrorBody(response.body).error.code).toBe(
      "UNSUPPORTED_CHANNEL",
    );
    expect(suite.reactions).toHaveLength(0);
  });

  it("agentphone.bdd-019 lets a recipient read history and send with a phone connected later", async () => {
    const suite = setupAgentPhoneSuite();
    const firstUser = suite.bdd.user();
    const secondUser = suite.bdd.user();
    const firstPhone = uniquePhoneHandle();
    const secondPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      firstUser,
      firstPhone,
      suite.sends,
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: firstPhone,
      body: "Group history from before the member connected",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: firstPhone },
        { identifier: secondPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });

    await suite.linkWithCode(secondUser, secondPhone, "imessage");

    const beforeSend = await suite.integrations.requestAgentPhoneGroupHistory(
      secondUser,
      { groupId, limit: 100 },
      [200],
    );
    expect(
      expectProp(beforeSend.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["Group history from before the member connected"]);

    const sent = await suite.integrations.requestSendAgentPhoneGroupMessage(
      secondUser,
      { groupId, text: "Hello from the newly connected member" },
      [200],
    );
    expect(expectProp(sent.body, "ok").ok).toBeTruthy();
    expect(expectProp(sent.body, "toNumber").toNumber).toBe(groupId);
    expect(suite.sends.messages.at(-1)?.toNumber).toBe(groupId);
    expect(suite.sends.messages.at(-1)?.body).toBe(
      "Hello from the newly connected member",
    );

    const afterSend = await suite.integrations.requestAgentPhoneGroupHistory(
      secondUser,
      { groupId, limit: 100 },
      [200],
    );
    expect(
      expectProp(afterSend.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual([
      "Group history from before the member connected",
      "Hello from the newly connected member",
    ]);
  });

  it("agentphone.bdd-020 lets a recipient read history and send with a email connected later", async () => {
    const suite = setupAgentPhoneSuite();
    const firstUser = suite.bdd.user();
    const secondUser = suite.bdd.user();
    const firstPhone = uniquePhoneHandle();
    const secondEmail = `imessage-${randomUUID()}@example.test`;
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      firstUser,
      firstPhone,
      suite.sends,
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: firstPhone,
      body: "Group history from before the member connected",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: firstPhone },
        { identifier: secondEmail },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });

    await suite.linkWithCode(secondUser, secondEmail, "imessage");

    const beforeSend = await suite.integrations.requestAgentPhoneGroupHistory(
      secondUser,
      { groupId, limit: 100 },
      [200],
    );
    expect(
      expectProp(beforeSend.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["Group history from before the member connected"]);

    const sent = await suite.integrations.requestSendAgentPhoneGroupMessage(
      secondUser,
      { groupId, text: "Hello from the newly connected member" },
      [200],
    );
    expect(expectProp(sent.body, "ok").ok).toBeTruthy();
    expect(expectProp(sent.body, "toNumber").toNumber).toBe(groupId);
    expect(suite.sends.messages.at(-1)?.toNumber).toBe(groupId);
    expect(suite.sends.messages.at(-1)?.body).toBe(
      "Hello from the newly connected member",
    );

    const afterSend = await suite.integrations.requestAgentPhoneGroupHistory(
      secondUser,
      { groupId, limit: 100 },
      [200],
    );
    expect(
      expectProp(afterSend.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual([
      "Group history from before the member connected",
      "Hello from the newly connected member",
    ]);
  });

  it("agentphone.bdd-021 rejects an explicit group send for a unknown group", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const phone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      phone,
      suite.sends,
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "Group context",
      conversationId,
      isGroup: true,
      participants: [
        { identifier: phone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });
    const beforeCount = suite.sends.messages.length;

    const response = await suite.integrations.requestSendAgentPhoneGroupMessage(
      member,
      {
        groupId: `grp_unknown_${randomUUID().slice(0, 8)}`,
        text: "This must not be sent",
      },
      [404],
    );
    expect(expectErrorBody(response.body).error.code).toBe("NOT_FOUND");
    expect(suite.sends.messages.slice(beforeCount)).toHaveLength(0);
  });

  it("agentphone.bdd-022 rejects an explicit group send for a foreign workspace", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const foreignOrgMember = suite.bdd.user({ userId: member.userId });
    const phone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      phone,
      suite.sends,
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "Group context",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: phone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });
    const beforeCount = suite.sends.messages.length;

    const response = await suite.integrations.requestSendAgentPhoneGroupMessage(
      foreignOrgMember,
      { groupId, text: "This must not be sent" },
      [404],
    );
    expect(expectErrorBody(response.body).error.code).toBe("NOT_FOUND");
    expect(suite.sends.messages.slice(beforeCount)).toHaveLength(0);
  });

  it("agentphone.bdd-023 rejects an explicit group send for a unrelated user", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const unrelatedUser = suite.bdd.user({ orgId: member.orgId });
    const memberPhone = uniquePhoneHandle();
    const unrelatedPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      memberPhone,
      suite.sends,
    );
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      unrelatedUser,
      unrelatedPhone,
      suite.sends,
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: memberPhone,
      body: "Group context",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: memberPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });
    const beforeCount = suite.sends.messages.length;

    const response = await suite.integrations.requestSendAgentPhoneGroupMessage(
      unrelatedUser,
      { groupId, text: "This must not be sent" },
      [404],
    );
    expect(expectErrorBody(response.body).error.code).toBe("NOT_FOUND");
    expect(suite.sends.messages.slice(beforeCount)).toHaveLength(0);
  });

  it("agentphone.bdd-024 rejects an explicit group send for a unlinked phone", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const phone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      phone,
      suite.sends,
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "Group context",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: phone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });
    await suite.integrations.requestUnlinkAgentPhone(member, [204]);
    const beforeCount = suite.sends.messages.length;

    const response = await suite.integrations.requestSendAgentPhoneGroupMessage(
      member,
      { groupId, text: "This must not be sent" },
      [404],
    );
    expect(expectErrorBody(response.body).error.code).toBe("NOT_FOUND");
    expect(suite.sends.messages.slice(beforeCount)).toHaveLength(0);
  });

  it("agentphone.bdd-025 rejects an explicit group send for a departed member", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const phone = uniquePhoneHandle();
    const unrelatedPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      phone,
      suite.sends,
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "Group context",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: phone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });
    suite.overrideConversationRoster(conversationId, [
      unrelatedPhone,
      AGENTPHONE_BDD_PHONE_NUMBER,
    ]);
    const beforeCount = suite.sends.messages.length;

    const response = await suite.integrations.requestSendAgentPhoneGroupMessage(
      member,
      { groupId, text: "This must not be sent" },
      [404],
    );
    expect(expectErrorBody(response.body).error.code).toBe("NOT_FOUND");
    expect(suite.sends.messages.slice(beforeCount)).toHaveLength(0);
  });

  it("agentphone.bdd-050 links a direct-message sender with a one-time connection code", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const firstPhone = uniquePhoneHandle();
    const secondPhone = uniquePhoneHandle();
    const issuedAt = now();

    const issued = await suite.integrations.requestCreateAgentPhoneLinkCode(
      member,
      [200],
    );
    expect(/^\d{8}$/u.test(issued.body.code)).toBeTruthy();
    expect(Date.parse(issued.body.expiresAt) - issuedAt).toBeGreaterThan(
      9 * 60 * 1000,
    );

    const codeMessageId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: firstPhone,
      body: issued.body.code,
    });
    expectThreePartWelcome(suite.sends.messages, firstPhone, codeMessageId);

    const linkedStatus =
      await suite.integrations.getAgentPhoneLinkStatus(member);
    expect(linkedStatus.linked).toBeTruthy();
    expect(expectLinkedPhoneHandle(linkedStatus)).toBe(firstPhone);

    const beforeReuse = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: secondPhone,
      body: issued.body.code,
    });
    const reuseReplies = suite.sends.messages.slice(beforeReuse);
    expect(reuseReplies).toHaveLength(1);
    expect(reuseReplies[0]?.toNumber).toBe(secondPhone);
    expect(reuseReplies[0]?.body).toContain("invalid or expired");
    const unchangedStatus =
      await suite.integrations.getAgentPhoneLinkStatus(member);
    expect(expectLinkedPhoneHandle(unchangedStatus)).toBe(firstPhone);
  });

  it("agentphone.bdd-051 binds one sender and settles one reward when a connection code is consumed concurrently", async () => {
    const suite = setupAgentPhoneSuite();
    const consumer = marketingRewardConsumer();
    const member = suite.bdd.user({ orgRole: "org:member" });
    const phoneOne = uniquePhoneHandle();
    const phoneTwo = uniquePhoneHandle();
    const issued = await suite.integrations.requestCreateAgentPhoneLinkCode(
      member,
      [200],
    );

    await Promise.all([
      suite.agentPhone.postAgentPhoneInboundMessage({
        channel: "imessage",
        from: phoneOne,
        body: issued.body.code,
      }),
      suite.agentPhone.postAgentPhoneInboundMessage({
        channel: "imessage",
        from: phoneTwo,
        body: issued.body.code,
      }),
    ]);

    const status = await suite.integrations.getAgentPhoneLinkStatus(member);
    expect(status.linked).toBeTruthy();
    expect([phoneOne, phoneTwo]).toContain(expectLinkedPhoneHandle(status));
    const winner = expectLinkedPhoneHandle(status);
    const loser = winner === phoneOne ? phoneTwo : phoneOne;

    const winnerMessages = suite.sends.messages.filter((message) => {
      return message.toNumber === winner;
    });
    const loserMessages = suite.sends.messages.filter((message) => {
      return message.toNumber === loser;
    });
    expectThreePartWelcome(winnerMessages, winner ?? "");
    expect(loserMessages).toHaveLength(1);
    expect(loserMessages[0]?.body).toContain("invalid or expired");

    const linkedFacts = consumer.received.filter((event) => {
      return event.type === "imessage.identity-linked";
    });
    expect(linkedFacts).toHaveLength(1);
    const fact = linkedFacts[0];
    if (fact?.type !== "imessage.identity-linked") {
      throw new Error("Expected imessage.identity-linked fact");
    }

    await settleMarketingRequest(context, {
      version: 1,
      environment: fact.environment,
      policy: "get-started-v1",
      sourceEventId: fact.id,
      questKey: "imessage",
      sourceKey: "agentphone-link",
      rewardKey: `imessage:${member.userId}:agentphone-link`,
      orgId: fact.orgId,
      actorUserId: fact.userId,
      beneficiaryUserId: fact.userId,
      rewardTarget: "user",
      rewardAmount: 1000,
      completedAt: fact.occurredAt,
    });

    createRouteMocks(context).clerk.session(
      member.userId,
      member.orgId,
      member.orgRole,
    );
    const credits = await accept(
      setupApp({ context, routes: billingUsagePackCreditsRoutes })(
        billingUsagePackCreditsContract,
      ).get({ headers: AUTH_HEADERS }),
      [200],
    );
    expect(credits.body.bonusCredits).toBe(1000);
    const bonusGrants = credits.body.creditGrants.filter((grant) => {
      return grant.grantType === "bonus";
    });
    expect(bonusGrants).toHaveLength(1);
    expect(bonusGrants[0]?.remaining).toBe(1000);
    const finalStatus =
      await suite.integrations.getAgentPhoneLinkStatus(member);
    expect(expectLinkedPhoneHandle(finalStatus)).toBe(winner);
  });

  it("agentphone.bdd-052 sends proactive messages and private files to an email-linked iMessage handle", async () => {
    const suite = setupAgentPhoneSuite();
    const storage = suite.agentPhone.acceptAgentPhoneObjectStorage();
    const member = suite.bdd.user();
    const otherUser = suite.bdd.user({ orgId: member.orgId });
    const otherOrgMember = suite.bdd.user({ userId: member.userId });
    const emailHandle = `proactive-${randomUUID()}@example.test`;

    await suite.linkWithCode(member, emailHandle, "imessage");
    const status = await suite.integrations.getAgentPhoneLinkStatus(member);
    expect(status.linked).toBeTruthy();
    expect(expectLinkedPhoneHandle(status)).toBe(emailHandle);

    const sentText = await suite.integrations.requestSendPhoneMessage(
      member,
      {
        text: "proactive hello",
        agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID,
      },
      [200],
    );
    expect(expectProp(sentText.body, "toNumber").toNumber).toBe(emailHandle);
    expect(suite.sends.messages.at(-1)?.body).toBe("proactive hello");

    const beforeForeign = suite.sends.messages.length;
    const foreignAgent = await suite.integrations.requestSendPhoneMessage(
      member,
      { text: "nope", agentphoneAgentId: "agt-foreign-agent" },
      [404],
    );
    expect(expectErrorBody(foreignAgent.body).error.code).toBe("NOT_FOUND");
    expect(suite.sends.messages.slice(beforeForeign)).toHaveLength(0);

    const init = await suite.integrations.requestPhoneUploadInit(
      member,
      { filename: "note.txt", contentType: "text/plain", length: 11 },
      [200],
    );
    storage.addArtifactObject({
      uploadId: expectProp(init.body, "uploadId").uploadId,
      filename: "note.txt",
      size: 11,
    });
    const completed = await suite.integrations.requestPhoneUploadComplete(
      member,
      {
        uploadId: expectProp(init.body, "uploadId").uploadId,
        caption: "proactive file",
        agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID,
      },
      [200],
    );
    expect(expectProp(completed.body, "toNumber").toNumber).toBe(emailHandle);
    const fileUrlPath = new URL(
      expectProp(completed.body, "url").url,
      "https://app.okou.test",
    ).pathname;
    expect(fileUrlPath.startsWith("/artifacts/")).toBeTruthy();
    expect(fileUrlPath.endsWith(".txt")).toBeTruthy();
    expect(
      fileUrlPath.slice("/artifacts/".length, -".txt".length),
    ).toHaveLength(10);
    const providerFileSend = suite.sends.messages.at(-1);
    expect(providerFileSend?.toNumber).toBe(emailHandle);
    expect(providerFileSend?.body).toBe("proactive file");
    expect(providerFileSend?.mediaUrl).toContain(
      expectProp(init.body, "uploadId").uploadId,
    );

    createRouteMocks(context).clerk.session(
      member.userId,
      member.orgId,
      member.orgRole,
    );
    const ownerDownload = await suite.agentPhone.downloadPhoneFileRaw(
      "clerk-session",
      expectProp(completed.body, "messageId").messageId,
    );
    expect(ownerDownload.status).toBe(302);
    expect(ownerDownload.headers.get("cache-control")).toBe(
      "private, no-store",
    );
    expect(ownerDownload.headers.get("x-file-name")).toBe("note.txt");
    expect(ownerDownload.headers.get("x-file-mimetype")).toBe("text/plain");
    expect(ownerDownload.headers.get("x-file-size")).toBe("11");
    expect(ownerDownload.headers.get("location")).toContain(
      expectProp(init.body, "uploadId").uploadId,
    );

    createRouteMocks(context).clerk.session(
      otherUser.userId,
      otherUser.orgId,
      otherUser.orgRole,
    );
    const otherUserDownload = await suite.agentPhone.downloadPhoneFileRaw(
      "clerk-session",
      expectProp(completed.body, "messageId").messageId,
    );
    expect(otherUserDownload.status).toBe(404);

    createRouteMocks(context).clerk.session(
      otherOrgMember.userId,
      otherOrgMember.orgId,
      otherOrgMember.orgRole,
    );
    const otherOrgDownload = await suite.agentPhone.downloadPhoneFileRaw(
      "clerk-session",
      expectProp(completed.body, "messageId").messageId,
    );
    expect(otherOrgDownload.status).toBe(404);

    suite.agentPhone.acceptAgentPhoneObjectStorage();
    createRouteMocks(context).clerk.session(
      member.userId,
      member.orgId,
      member.orgRole,
    );
    const missingDownload = await suite.agentPhone.downloadPhoneFileRaw(
      "clerk-session",
      expectProp(completed.body, "messageId").messageId,
    );
    expect(missingDownload.status).toBe(404);
  });

  it("agentphone.bdd-053 uses linked inbound identity for proactive text and files without an explicit agent id", async () => {
    const suite = setupAgentPhoneSuite();
    const storage = suite.agentPhone.acceptAgentPhoneObjectStorage();
    const member = suite.bdd.user();
    const emailHandle = `linked-id-${randomUUID()}@example.test`;

    await suite.linkWithCode(member, emailHandle, "imessage");
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: emailHandle,
      body: "/help",
    });

    const sentText = await suite.integrations.requestSendPhoneMessage(
      member,
      { text: "hello from linked identity" },
      [200],
    );
    expect(expectProp(sentText.body, "toNumber").toNumber).toBe(emailHandle);
    expect(suite.sends.messages.at(-1)?.agentId).toBe(AGENTPHONE_BDD_AGENT_ID);
    expect(suite.sends.messages.at(-1)?.body).toBe(
      "hello from linked identity",
    );

    const init = await suite.integrations.requestPhoneUploadInit(
      member,
      { filename: "linked.txt", contentType: "text/plain", length: 5 },
      [200],
    );
    storage.addArtifactObject({
      uploadId: expectProp(init.body, "uploadId").uploadId,
      filename: "linked.txt",
      size: 5,
    });
    const completed = await suite.integrations.requestPhoneUploadComplete(
      member,
      {
        uploadId: expectProp(init.body, "uploadId").uploadId,
        caption: "linked file caption",
      },
      [200],
    );
    expect(expectProp(completed.body, "toNumber").toNumber).toBe(emailHandle);
    expect(expectProp(completed.body, "filename").filename).toBe("linked.txt");
    expect(expectProp(completed.body, "mimetype").mimetype).toBe("text/plain");
    expect(expectProp(completed.body, "size").size).toBe(5);
    expect(expectProp(completed.body, "url").url).toContain("/artifacts/");

    const providerSend = suite.sends.messages.at(-1);
    expect(providerSend?.agentId).toBe(AGENTPHONE_BDD_AGENT_ID);
    expect(providerSend?.body).toBe("linked file caption");
    expect(providerSend?.mediaUrl).toContain(
      expectProp(init.body, "uploadId").uploadId,
    );
    expect(providerSend?.mediaUrl).not.toBe(
      expectProp(completed.body, "url").url,
    );
  });

  it("agentphone.bdd-054 invalidates a previous connection code when a new one is issued", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const phone = uniquePhoneHandle();

    const first = await suite.integrations.requestCreateAgentPhoneLinkCode(
      member,
      [200],
    );
    const second = await suite.integrations.requestCreateAgentPhoneLinkCode(
      member,
      [200],
    );

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: first.body.code,
    });
    expect(suite.sends.messages.at(-1)?.body).toContain("invalid or expired");
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(member)).linked,
    ).toBeFalsy();

    const beforeSecond = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: second.body.code,
    });
    expectThreePartWelcome(suite.sends.messages.slice(beforeSecond), phone);
    const status = await suite.integrations.getAgentPhoneLinkStatus(member);
    expect(status.linked).toBeTruthy();
    expect(expectLinkedPhoneHandle(status)).toBe(phone);
  });

  it("agentphone.bdd-055 rewards the Get started iMessage quest once per user", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user({ orgRole: "org:member" });
    const firstPhone = uniquePhoneHandle();
    const secondPhone = uniquePhoneHandle();

    const firstCode = await suite.integrations.requestCreateAgentPhoneLinkCode(
      member,
      [200],
    );
    const firstMsgId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: firstPhone,
      body: firstCode.body.code,
    });
    expectThreePartWelcome(suite.sends.messages, firstPhone, firstMsgId);
    expect(
      channelsPublishedTo(context.mocks, GET_STARTED_REWARDS_CHANGED_EVENT),
    ).toContain(`user:${member.userId}`);

    await suite.integrations.requestUnlinkAgentPhone(member, [204]);

    const beforeSecond = suite.sends.messages.length;
    const secondCode = await suite.integrations.requestCreateAgentPhoneLinkCode(
      member,
      [200],
    );
    const secondMsgId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: secondPhone,
      body: secondCode.body.code,
    });
    expectThreePartWelcome(
      suite.sends.messages.slice(beforeSecond),
      secondPhone,
      secondMsgId,
    );
  });

  it("agentphone.bdd-056 rejects an expired connection code", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const phone = uniquePhoneHandle();
    const start = now();
    mockNow(start);

    const issued = await suite.integrations.requestCreateAgentPhoneLinkCode(
      member,
      [200],
    );
    mockNow(Date.parse(issued.body.expiresAt) + 1);

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: issued.body.code,
    });

    expect(suite.sends.messages.at(-1)?.body).toContain("invalid or expired");
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(member)).linked,
    ).toBeFalsy();
  });

  it("agentphone.bdd-063 handles a first-contact link restriction when the plain-text greeting is rejected", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    await suite.provisionProMember(member);
    const newPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);
    const privateAttempts: {
      readonly toNumber: string | undefined;
      readonly body: string | undefined;
      readonly replyToMessageId: string | undefined;
    }[] = [];
    const delivered: {
      readonly toNumber: string | undefined;
      readonly body: string | undefined;
      readonly replyToMessageId: string | undefined;
    }[] = [];

    server.use(
      http.post(
        `${AGENTPHONE_API_BASE_URL}/v1/messages`,
        async ({ request }) => {
          const raw: unknown = await request.json();
          const record = isRecord(raw) ? raw : {};
          const toNumber =
            typeof record.to_number === "string" ? record.to_number : undefined;
          const body =
            typeof record.body === "string" ? record.body : undefined;
          const replyToMessageId =
            typeof record.reply_to_message_id === "string"
              ? record.reply_to_message_id
              : undefined;
          if (toNumber === newPhone) {
            privateAttempts.push({ toNumber, body, replyToMessageId });
            if (privateAttempts.length === 1) {
              return HttpResponse.json(
                {
                  error: {
                    code: "CONVERSATION_CONTENT_RESTRICTED",
                    message: "Links are restricted on first contact",
                  },
                },
                { status: 422 },
              );
            }
            return HttpResponse.json(
              {
                error: {
                  code: "INBOUND_ONLY",
                  message: "Inbound only",
                },
              },
              { status: 422 },
            );
          }
          delivered.push({ toNumber, body, replyToMessageId });
          return HttpResponse.json({
            id: `apmsg_${randomUUID()}`,
            status: "sent",
            channel: "imessage",
            from_number: AGENTPHONE_BDD_PHONE_NUMBER,
            to_number: toNumber ?? null,
            media_urls: [],
          });
        },
      ),
    );

    const groupMessageId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: newPhone,
      body: "@Okou hello",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: newPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });

    expect(privateAttempts).toHaveLength(2);
    expect(privateAttempts[0]?.body).toContain("/settings/agentphone?");
    expect(privateAttempts[1]?.replyToMessageId).toBeUndefined();
    expect(delivered).toHaveLength(1);
    expect(delivered[0]?.toNumber).toBe(groupId);
    expect(delivered[0]?.replyToMessageId).toBe(groupMessageId);
    expect(delivered[0]?.body).toBe(
      "Please message this number directly to get your connection link.",
    );
    expect(delivered[0]?.body).not.toContain("/settings/agentphone?");
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(member)).linked,
    ).toBeFalsy();
  });

  it("agentphone.bdd-085 offers role-aware recovery for a depleted workspace (org:admin, group=false)", async () => {
    const suite = setupAgentPhoneSuite();
    const start = now();
    mockNow(start);
    const admin = suite.bdd.user({ orgRole: "org:admin" });
    const otherUser = suite.bdd.user();
    const phone = uniquePhoneHandle();

    await suite.bdd.provisionWorkspace(admin);
    suite.mockWorkspaceName(admin, "Original Phone Workspace");
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      admin,
      phone,
      suite.sends,
    );

    mockNow(start + 90 * 24 * 60 * 60 * 1000);
    suite.mockWorkspaceName(admin, "Original Phone Workspace");
    const beforeHelp = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "@Okou help me with this report",
    });

    const recoveryReplies = suite.sends.messages.slice(beforeHelp);
    expect(recoveryReplies).toHaveLength(1);
    const recoveryText = recoveryReplies[0]?.body ?? "";
    expect(recoveryText).toContain("Original Phone Workspace");
    expect(recoveryText).toContain("send /switch");
    expect(recoveryText).toContain("Upgrade to Pro");
    expect(recoveryText).toContain("/?settings=billing&billingView=plans");

    const beforeSwitch = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "/switch",
    });
    const switchReplies = suite.sends.messages.slice(beforeSwitch);
    expect(switchReplies).toHaveLength(1);
    expect(switchReplies[0]?.body).toContain(
      "Your phone has been disconnected",
    );
    expect(switchReplies[0]?.body).toContain("/settings/agentphone?");
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(admin)).linked,
    ).toBeFalsy();

    const newConnectBody = connectRequestFromPrompt(switchReplies[0]?.body);
    await suite.integrations.requestConnectAgentPhone(
      otherUser,
      newConnectBody,
      [200],
    );
    const otherStatus =
      await suite.integrations.getAgentPhoneLinkStatus(otherUser);
    expect(otherStatus.linked).toBeTruthy();
    expect(expectLinkedPhoneHandle(otherStatus)).toBe(phone);
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(admin)).linked,
    ).toBeFalsy();
  });

  it("agentphone.bdd-086 offers role-aware recovery for a depleted workspace (org:member, group=false)", async () => {
    const suite = setupAgentPhoneSuite();
    const start = now();
    mockNow(start);
    const member = suite.bdd.user({ orgRole: "org:member" });
    const otherUser = suite.bdd.user();
    const phone = uniquePhoneHandle();

    await suite.bdd.provisionWorkspace(member);
    suite.mockWorkspaceName(member, "Original Phone Workspace");
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      phone,
      suite.sends,
    );

    mockNow(start + 90 * 24 * 60 * 60 * 1000);
    suite.mockWorkspaceName(member, "Original Phone Workspace");
    const beforeHelp = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "@Okou help me with this report",
    });

    const recoveryReplies = suite.sends.messages.slice(beforeHelp);
    expect(recoveryReplies).toHaveLength(1);
    const recoveryText = recoveryReplies[0]?.body ?? "";
    expect(recoveryText).toContain("Original Phone Workspace");
    expect(recoveryText).toContain("send /switch");
    expect(recoveryText).toContain("Ask a workspace admin");
    expect(recoveryText).not.toContain("?settings=billing");

    const beforeSwitch = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "/switch",
    });
    const switchReplies = suite.sends.messages.slice(beforeSwitch);
    expect(switchReplies).toHaveLength(1);
    expect(switchReplies[0]?.body).toContain(
      "Your phone has been disconnected",
    );
    expect(switchReplies[0]?.body).toContain("/settings/agentphone?");
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(member)).linked,
    ).toBeFalsy();

    const newConnectBody = connectRequestFromPrompt(switchReplies[0]?.body);
    await suite.integrations.requestConnectAgentPhone(
      otherUser,
      newConnectBody,
      [200],
    );
    const otherStatus =
      await suite.integrations.getAgentPhoneLinkStatus(otherUser);
    expect(otherStatus.linked).toBeTruthy();
    expect(expectLinkedPhoneHandle(otherStatus)).toBe(phone);
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(member)).linked,
    ).toBeFalsy();
  });

  it("agentphone.bdd-087 (1/2) offers role-aware upgrade recovery for a depleted workspace admin in an iMessage group", async () => {
    const suite = setupAgentPhoneSuite();
    const start = now();
    mockNow(start);
    const admin = suite.bdd.user({ orgRole: "org:admin" });
    const phone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.bdd.provisionWorkspace(admin);
    suite.mockWorkspaceName(admin, "Original Phone Workspace");
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      admin,
      phone,
      suite.sends,
    );

    mockNow(start + 90 * 24 * 60 * 60 * 1000);
    const beforeHelp = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "@Okou help me with this report",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: phone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });

    const recoveryReplies = suite.sends.messages.slice(beforeHelp);
    expect(recoveryReplies).toHaveLength(1);
    const recoveryText = recoveryReplies[0]?.body ?? "";
    expect(recoveryText).toContain("Upgrade to Pro");
    expect(recoveryText).toContain("/?settings=billing&billingView=plans");
    expect(recoveryText).not.toContain("Original Phone Workspace");
    expect(recoveryText).not.toContain("/switch");
  });

  it("agentphone.bdd-087 (2/2) tells the depleted workspace admin to message directly on group /switch and keeps them linked", async () => {
    const suite = setupAgentPhoneSuite();
    const start = now();
    mockNow(start);
    const admin = suite.bdd.user({ orgRole: "org:admin" });
    const phone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.bdd.provisionWorkspace(admin);
    suite.mockWorkspaceName(admin, "Original Phone Workspace");
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      admin,
      phone,
      suite.sends,
    );

    mockNow(start + 90 * 24 * 60 * 60 * 1000);
    const beforeSwitch = suite.sends.messages.length;
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phone,
      body: "/switch @Okou",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: phone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });
    const switchReplies = suite.sends.messages.slice(beforeSwitch);
    expect(switchReplies).toHaveLength(1);
    expect(switchReplies[0]?.body).toContain("message this number directly");
    expect(switchReplies[0]?.body).not.toContain("/settings/agentphone?");
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(admin)).linked,
    ).toBeTruthy();
  });

  it("agentphone.bdd-106 answers help, connect, disconnect, and switch commands over SMS", async () => {
    const suite = setupAgentPhoneSuite();
    const member = suite.bdd.user();
    const phone = uniquePhoneHandle();
    await suite.provisionProMember(member, "Operations workspace");
    await suite.agentPhone.linkViaWebhookConnectPrompt(
      member,
      phone,
      suite.sends,
    );
    suite.mockWorkspaceName(member, "Operations workspace");

    const smsWarning =
      "Note: SMS and MMS replies may not be delivered reliably.";

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "/help",
    });
    const helpReply = suite.sends.messages.at(-1)?.body ?? "";
    expect(helpReply).toContain("/connect");
    expect(helpReply).toContain("/help");
    expect(helpReply).toContain("/disconnect");
    expect(helpReply).toContain("/switch");
    expect(helpReply).toContain(smsWarning);

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "/connect",
    });
    const connectReply = suite.sends.messages.at(-1)?.body ?? "";
    expect(connectReply).toContain("You are already connected");
    expect(connectReply).toContain("Operations workspace");
    expect(connectReply).toContain("/switch");
    expect(connectReply).toContain(smsWarning);

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "/disconnect",
    });
    expect(
      (await suite.integrations.getAgentPhoneLinkStatus(member)).linked,
    ).toBeFalsy();

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "/disconnect",
    });
    expect(suite.sends.messages.at(-1)?.body).toContain(
      "Error: This phone number is not connected.",
    );

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "/switch",
    });
    const switchReply = suite.sends.messages.at(-1)?.body ?? "";
    expect(switchReply).toContain("/settings/agentphone?");
    expect(switchReply).toContain(smsWarning);

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "sms",
      from: phone,
      body: "hello again",
    });
    const unlinkedReply = suite.sends.messages.at(-1)?.body ?? "";
    expect(unlinkedReply).toContain(
      "Click the link below to start using Okou.",
    );
    expect(unlinkedReply).toContain("/settings/agentphone?");
    expect(unlinkedReply).not.toContain("AgentPhone");
    expect(unlinkedReply).not.toContain(smsWarning);
  });

  it("agentphone.bdd-109 uses message-time participants for history and media regardless of when they connect", async () => {
    const suite = setupAgentPhoneSuite();
    const userOne = suite.bdd.user();
    const userTwo = suite.bdd.user();
    const userThree = suite.bdd.user();
    const newcomer = suite.bdd.user();
    const phoneOne = uniquePhoneHandle();
    const phoneTwo = uniquePhoneHandle();
    const phoneThree = uniquePhoneHandle();
    const newcomerPhone = uniquePhoneHandle();
    const rosterlessConversation = uniqueConversationId();
    const rosterlessGroup = bddGroupId(rosterlessConversation);
    const stableConversation = uniqueConversationId();
    const stableGroup = bddGroupId(stableConversation);
    const preLinkConversation = uniqueConversationId();
    const preLinkGroup = bddGroupId(preLinkConversation);
    const photoUrl = "https://cdn.agentphone.test/media/group-photo.jpg";
    const start = now();
    mockNow(start);

    server.use(
      http.get(photoUrl, () => {
        return new HttpResponse(new Uint8Array([0xff, 0xd8, 0xff, 0xd9]), {
          status: 200,
          headers: { "content-type": "image/jpeg", "content-length": "4" },
        });
      }),
    );

    await suite.linkWithCode(userOne, phoneOne, "imessage");
    await suite.linkWithCode(userTwo, phoneTwo, "imessage");

    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phoneOne,
      body: "rosterless note",
      conversationId: rosterlessConversation,
      isGroup: true,
      groupId: rosterlessGroup,
      participants: [],
      receivedAt: new Date(start + 1000).toISOString(),
    });
    await suite.agentPhone.postAgentPhoneInboundMessage(
      {
        channel: "imessage",
        from: phoneOne,
        body: "missing timestamp note",
        conversationId: stableConversation,
        isGroup: true,
        groupId: stableGroup,
        participants: [
          { identifier: phoneOne },
          { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
        ],
        receivedAt: null,
      },
      [500],
    );
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phoneThree,
      body: "pre-link own message",
      conversationId: preLinkConversation,
      isGroup: true,
      groupId: preLinkGroup,
      participants: [
        { identifier: phoneThree },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
      receivedAt: new Date(start + 2000).toISOString(),
    });
    const firstNoteId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phoneOne,
      body: "first group note",
      conversationId: stableConversation,
      isGroup: true,
      groupId: stableGroup,
      mediaUrl: photoUrl,
      participants: [
        { identifier: phoneOne },
        { identifier: phoneTwo },
        { identifier: phoneThree },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
      receivedAt: new Date(start + 3000).toISOString(),
    });

    mockNow(start + 4000);
    await suite.linkWithCode(userThree, phoneThree, "imessage");
    await suite.linkWithCode(newcomer, newcomerPhone, "imessage");

    const delayedNoteId = await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phoneOne,
      body: "delayed group note",
      conversationId: stableConversation,
      isGroup: true,
      groupId: stableGroup,
      participants: [
        { identifier: phoneOne },
        { identifier: phoneTwo },
        { identifier: phoneThree },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
      receivedAt: new Date(start + 5000).toISOString(),
    });
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phoneOne,
      messageId: delayedNoteId,
      body: "delayed group note",
      conversationId: stableConversation,
      isGroup: true,
      groupId: stableGroup,
      participants: [
        { identifier: phoneOne },
        { identifier: phoneTwo },
        { identifier: phoneThree },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
      receivedAt: new Date(start + 5000).toISOString(),
    });
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: phoneOne,
      body: "second group note",
      conversationId: stableConversation,
      isGroup: true,
      groupId: stableGroup,
      participants: [
        { identifier: phoneOne },
        { identifier: phoneThree },
        { identifier: newcomerPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
      receivedAt: new Date(start + 6000).toISOString(),
    });

    const rosterlessHistory =
      await suite.integrations.requestAgentPhoneGroupHistory(
        userOne,
        { groupId: rosterlessGroup, limit: 100 },
        [200],
      );
    expect(
      expectProp(rosterlessHistory.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["rosterless note"]);

    const preLinkHistory =
      await suite.integrations.requestAgentPhoneGroupHistory(
        userThree,
        { groupId: preLinkGroup, limit: 100 },
        [200],
      );
    expect(
      expectProp(preLinkHistory.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["pre-link own message"]);

    const firstHistory = await suite.integrations.requestAgentPhoneGroupHistory(
      userOne,
      { groupId: stableGroup, limit: 100 },
      [200],
    );
    expect(
      expectProp(firstHistory.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual([
      "first group note",
      "delayed group note",
      "second group note",
    ]);

    const secondHistory =
      await suite.integrations.requestAgentPhoneGroupHistory(
        userTwo,
        { groupId: stableGroup, limit: 100 },
        [200],
      );
    expect(
      expectProp(secondHistory.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["first group note", "delayed group note"]);

    const thirdHistory = await suite.integrations.requestAgentPhoneGroupHistory(
      userThree,
      { groupId: stableGroup, limit: 100 },
      [200],
    );
    expect(
      expectProp(thirdHistory.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual([
      "first group note",
      "delayed group note",
      "second group note",
    ]);

    const newcomerHistory =
      await suite.integrations.requestAgentPhoneGroupHistory(
        newcomer,
        { groupId: stableGroup, limit: 100 },
        [200],
      );
    expect(
      expectProp(newcomerHistory.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["second group note"]);

    createRouteMocks(context).clerk.session(
      userTwo.userId,
      userTwo.orgId,
      userTwo.orgRole,
    );
    expect(
      (
        await suite.agentPhone.downloadPhoneFileRaw(
          "clerk-session",
          firstNoteId,
        )
      ).status,
    ).toBe(200);
    createRouteMocks(context).clerk.session(
      userThree.userId,
      userThree.orgId,
      userThree.orgRole,
    );
    expect(
      (
        await suite.agentPhone.downloadPhoneFileRaw(
          "clerk-session",
          firstNoteId,
        )
      ).status,
    ).toBe(200);
    createRouteMocks(context).clerk.session(
      newcomer.userId,
      newcomer.orgId,
      newcomer.orgRole,
    );
    expect(
      (
        await suite.agentPhone.downloadPhoneFileRaw(
          "clerk-session",
          firstNoteId,
        )
      ).status,
    ).toBe(404);

    const queried = await suite.integrations.requestAgentPhoneGroupHistory(
      userOne,
      { groupId: stableGroup, query: "second", limit: 100 },
      [200],
    );
    expect(
      expectProp(queried.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["second group note"]);

    const pageOne = await suite.integrations.requestAgentPhoneGroupHistory(
      userOne,
      { groupId: stableGroup, limit: 1 },
      [200],
    );
    expect(expectProp(pageOne.body, "hasMore").hasMore).toBeTruthy();
    expect(expectProp(pageOne.body, "nextCursor").nextCursor).toBeTruthy();
    const pageTwo = await suite.integrations.requestAgentPhoneGroupHistory(
      userOne,
      {
        groupId: stableGroup,
        limit: 1,
        cursor: expectProp(pageOne.body, "nextCursor").nextCursor ?? undefined,
      },
      [200],
    );
    expect(
      expectProp(pageTwo.body, "messages").messages.map((message) => {
        return message.body;
      }),
    ).toStrictEqual(["delayed group note"]);
  });

  it("agentphone.bdd-144 requires current group membership and keeps group uploads scoped to the user, organization, agent, and file owner", async () => {
    const suite = setupAgentPhoneSuite();
    const storage = suite.agentPhone.acceptAgentPhoneObjectStorage();
    const owner = suite.bdd.user();
    const groupMember = suite.bdd.user({ orgId: owner.orgId });
    const outsider = suite.bdd.user({ orgId: owner.orgId });
    const foreignOrgOwner = suite.bdd.user({ userId: owner.userId });
    const ownerPhone = uniquePhoneHandle();
    const memberPhone = uniquePhoneHandle();
    const outsiderPhone = uniquePhoneHandle();
    const conversationId = uniqueConversationId();
    const groupId = bddGroupId(conversationId);

    await suite.linkWithCode(owner, ownerPhone, "imessage");
    await suite.linkWithCode(groupMember, memberPhone, "imessage");
    await suite.linkWithCode(outsider, outsiderPhone, "imessage");
    await suite.agentPhone.postAgentPhoneInboundMessage({
      channel: "imessage",
      from: ownerPhone,
      body: "Initial group message",
      conversationId,
      isGroup: true,
      groupId,
      participants: [
        { identifier: ownerPhone },
        { identifier: memberPhone },
        { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
      ],
    });

    const ownerUpload = await suite.integrations.requestPhoneUploadInit(
      owner,
      { filename: "photo.png", contentType: "image/png", length: 8 },
      [200],
    );
    storage.addArtifactObject({
      uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
      filename: "photo.png",
      size: 8,
    });
    const outsiderUpload = await suite.integrations.requestPhoneUploadInit(
      outsider,
      { filename: "photo.png", contentType: "image/png", length: 8 },
      [200],
    );
    storage.addArtifactObject({
      uploadId: expectProp(outsiderUpload.body, "uploadId").uploadId,
      filename: "photo.png",
      size: 8,
    });

    const beforeDenials = suite.sends.messages.length;
    await suite.integrations.requestPhoneUploadComplete(
      null,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [401],
    );
    await suite.integrations.requestPhoneUploadComplete(
      groupMember,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [404],
    );
    await suite.integrations.requestPhoneUploadComplete(
      outsider,
      {
        uploadId: expectProp(outsiderUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [404],
    );
    await suite.integrations.requestPhoneUploadComplete(
      foreignOrgOwner,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [404],
    );
    await suite.integrations.requestPhoneUploadComplete(
      owner,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
        agentphoneAgentId: "agt-unrelated",
      },
      [404],
    );

    suite.overrideConversationRoster(conversationId, [
      memberPhone,
      AGENTPHONE_BDD_PHONE_NUMBER,
    ]);
    await suite.integrations.requestPhoneUploadComplete(
      owner,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [403],
    );

    server.use(
      http.get(`${AGENTPHONE_API_BASE_URL}/v1/conversations/:id`, () => {
        return HttpResponse.json({ error: "Not found" }, { status: 404 });
      }),
    );
    await suite.integrations.requestPhoneUploadComplete(
      owner,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [404],
    );

    server.use(
      http.get(`${AGENTPHONE_API_BASE_URL}/v1/conversations/:id`, () => {
        return HttpResponse.json({ error: "Unavailable" }, { status: 503 });
      }),
    );
    await suite.integrations.requestPhoneUploadComplete(
      owner,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [502],
    );

    server.use(
      http.get(`${AGENTPHONE_API_BASE_URL}/v1/conversations/:id`, () => {
        return HttpResponse.error();
      }),
    );
    await suite.integrations.requestPhoneUploadComplete(
      owner,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [502],
    );
    expect(suite.sends.messages.slice(beforeDenials)).toHaveLength(0);

    suite.overrideConversationRoster(conversationId, [
      ownerPhone,
      memberPhone,
      AGENTPHONE_BDD_PHONE_NUMBER,
    ]);
    const completed = await suite.integrations.requestPhoneUploadComplete(
      owner,
      {
        uploadId: expectProp(ownerUpload.body, "uploadId").uploadId,
        groupId,
        caption: "Group photo",
      },
      [200],
    );
    expect(expectProp(completed.body, "toNumber").toNumber).toBe(groupId);
    expect(suite.sends.messages.at(-1)?.body).toBe("Group photo");
    expect(suite.sends.messages.at(-1)?.mediaUrl).toContain(
      expectProp(ownerUpload.body, "uploadId").uploadId,
    );

    const memberHistory =
      await suite.integrations.requestAgentPhoneGroupHistory(
        groupMember,
        { groupId, limit: 100 },
        [200],
      );
    expect(
      expectProp(memberHistory.body, "messages").messages.some((message) => {
        return message.body === "Group photo";
      }),
    ).toBeTruthy();

    const outsiderHistory =
      await suite.integrations.requestAgentPhoneGroupHistory(
        outsider,
        { groupId, limit: 100 },
        [200],
      );
    expect(expectProp(outsiderHistory.body, "messages").messages).toHaveLength(
      0,
    );
  });

  it("agentphone.bdd-145 guards startLink against foreign-owner handles and provider network failures", async () => {
    const suite = setupAgentPhoneSuite();
    const owner = suite.bdd.user();
    const rival = suite.bdd.user();
    const ownerPhone = uniquePhoneHandle();
    const newPhone = uniquePhoneHandle();

    await suite.agentPhone.linkViaWebhookConnectPrompt(
      owner,
      ownerPhone,
      suite.sends,
    );

    const conflictResponse =
      await suite.integrations.requestStartAgentPhoneLink(
        rival,
        { phoneHandle: ownerPhone },
        [409],
      );
    expect(expectErrorBody(conflictResponse.body).error.code).toBe("CONFLICT");
    expect(expectErrorBody(conflictResponse.body).error.message).toBe(
      "This phone number is already connected to another Okou account or organization. Disconnect it first.",
    );

    server.use(
      http.post(`${AGENTPHONE_API_BASE_URL}/v1/messages`, () => {
        return HttpResponse.error();
      }),
    );
    const unavailableResponse =
      await suite.integrations.requestStartAgentPhoneLink(
        rival,
        { phoneHandle: newPhone },
        [503],
      );
    expect(expectErrorBody(unavailableResponse.body).error.code).toBe(
      "PROVIDER_UNAVAILABLE",
    );
  });
});

type PhoneChannel = "imessage" | "sms";

async function setupLinkedPhoneRun(
  options: {
    readonly channel?: PhoneChannel;
    readonly handle?: string;
    readonly link?: "prompt" | "code";
    readonly personalModel?: boolean;
    readonly personalCodex?: boolean;
    readonly personalClaude?: boolean;
    readonly debug?: boolean;
    readonly push?: boolean;
    readonly media?: boolean;
    readonly webUrl?: string;
  } = {},
) {
  const suite = setupAgentPhoneSuite();
  const actor = suite.bdd.user();
  const handle = options.handle ?? uniquePhoneHandle();
  const channel = options.channel ?? "imessage";
  const conversationId = uniqueConversationId();
  const runs = createRunsApi(context);
  const callbacks = createChatCallbacksApi(context);
  const webhooks = createWebhookCallbackApi(context);
  suite.bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  callbacks.acceptChatObjectStorage();
  mockOptionalEnv("OPENROUTER_API_KEY", "bdd-phone-dispatch-key");
  if (options.webUrl) {
    mockEnv("OKOU_WEB_URL", options.webUrl);
  }
  if (options.media) {
    server.use(
      http.get(
        `${AGENTPHONE_API_BASE_URL}/v1/conversations/${conversationId}`,
        () => {
          return HttpResponse.json({
            participants: [],
            capabilities: { canSendMessages: true, media: true },
          });
        },
      ),
    );
  }
  const [group] = await Promise.all([
    runs.configureRunnerGroup(),
    suite.provisionProMember(actor),
  ]);
  if (options.personalModel) {
    await runs.ensurePersonalSubscriptionModel(actor);
  }
  if (options.personalCodex) {
    await addRecoverySubscription(context, actor, "codex-oauth-token");
    await suite.integrations.updateUserModelPreference(actor, "gpt-6-astra");
  }
  if (options.personalClaude) {
    await addRecoverySubscription(context, actor, "claude-code-oauth-token");
    await suite.integrations.updateUserModelPreference(
      actor,
      "claude-fable-5-1",
    );
  }
  if (options.debug) {
    await suite.integrations.enableOkouDebug(actor);
  }
  if (options.push) {
    callbacks.enableVapid();
    await callbacks.registerPushSubscription(actor);
  }
  if (options.link === "prompt") {
    const payload = await suite.agentPhone.requestConnectLink(
      handle,
      suite.sends,
      channel,
    );
    await suite.integrations.requestConnectAgentPhone(actor, payload, [200]);
  } else {
    await suite.linkWithCode(actor, handle, channel);
  }
  const owner = publicRunOwner(context, actor, {
    restoreEnvironment: () => {
      suite.integrations.configureAgentPhoneProvider();
      suite.integrations.configureAgentPhoneWebhook();
      suite.agentPhone.captureAgentPhoneSends();
    },
  });
  const welcomeMessages = suite.sends.messages.slice();
  const replies = () => {
    return suite.sends.messages.slice(welcomeMessages.length);
  };
  function deliver(
    body: string,
    messageId?: string,
    from = handle,
    delivery: Pick<
      Partial<
        Parameters<typeof suite.agentPhone.postAgentPhoneInboundMessage>[0]
      >,
      | "channel"
      | "mediaUrl"
      | "recentHistory"
      | "isGroup"
      | "participants"
      | "replyToMessageId"
      | "mentions"
    > & { readonly conversationId?: string | null } = {},
  ) {
    return suite.agentPhone.postAgentPhoneInboundMessage({
      ...delivery,
      channel: delivery.channel ?? channel,
      from,
      conversationId:
        delivery.conversationId === null
          ? undefined
          : (delivery.conversationId ?? conversationId),
      body,
      messageId,
    });
  }
  function nextRun() {
    return owner.run(async () => {
      const execution = await runs.nextReceivedExecution(group);
      owner.rememberExecution(execution.runId, execution.sandboxToken);
      return execution;
    });
  }
  async function sendPrompt(body: string, from = handle) {
    const messageId = await deliver(body, undefined, from);
    return { messageId, execution: await nextRun() };
  }
  async function complete(
    execution: Awaited<ReturnType<typeof nextRun>>,
    options: {
      readonly error?: string;
      readonly failureReason?: RunFailureReasonToken;
      readonly answer?: string;
    } = {},
  ) {
    const { runId, sandboxToken } = execution;
    const headers = { authorization: `Bearer ${sandboxToken}` };
    if (options.answer) {
      await webhooks.requestAgentEvents(
        {
          runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: { content: [{ type: "text", text: options.answer }] },
            },
            { type: "result", sequenceNumber: 2, result: options.answer },
          ],
        },
        headers,
        [200],
      );
    }
    const body = {
      runId,
      exitCode: options.error ? 1 : 0,
      error: options.error,
      failureReason: options.failureReason,
      lastEventSequence: options.answer ? 2 : undefined,
      completion: options.error
        ? undefined
        : {
            cliAgentType: execution.piLaunchConfig
              ? "pi"
              : execution.cliAgentType,
            cliAgentSessionId:
              execution.piSessionId ??
              execution.nativeContinuation.sessionId ??
              runId,
            cliAgentSessionHistoryDisposition: "native_only" as const,
          },
    };
    const acknowledge = async () => {
      const response = await webhooks.requestAgentComplete(
        body,
        headers,
        [200],
      );
      expect(response.body).toMatchObject({
        success: true,
        status: options.error ? "failed" : "completed",
      });
      await flushWaitUntilForTest();
    };
    await acknowledge();
    return acknowledge;
  }
  return {
    ...suite,
    actor,
    handle,
    conversationId,
    welcomeMessages,
    replies,
    deliver,
    sendPrompt,
    nextRun,
    complete,
    dispatches: () => {
      return runs.receivedDispatches(group);
    },
    runnerGroup: group,
  };
}

const completionReply = "Task completed successfully.";

function expectContactCard(
  message: AgentPhoneSendCapture["messages"][number] | undefined,
  recipient: string,
) {
  expect(message).toMatchObject({
    toNumber: recipient,
    body: "Save Okou to your contacts so you can find this chat anytime.",
    mediaUrls: [expect.stringMatching(/\/okou\.vcf$/u)],
  });
}

beforeAll(async () => {
  // Initialize enrollment and Runner registration through the public routes.
  // Each scenario links its own actor and dispatches into its own group.
  const suite = createAgentPhoneSuite();
  const actor = suite.bdd.user();
  const runs = createRunsApi(context);
  mockEnv("SECRETS_KMS_KEY_ID", "alias/okou-secrets-test");
  setSecretKmsClientForTests(createApiTestKmsClient());
  await (async () => {
    await Promise.all([
      runs.configureRunnerGroup(),
      suite.provisionProMember(actor),
    ]);
    await runs.ensurePersonalSubscriptionModel(actor);
    await addRecoverySubscription(context, actor, "codex-oauth-token");
    await addRecoverySubscription(context, actor, "claude-code-oauth-token");
    await suite.linkWithCode(actor, `warmup-${randomUUID()}@example.test`);
    await createWebhookCallbackApi(context).requestAgentComplete(
      { runId: randomUUID(), exitCode: 0 },
      { authorization: "Bearer invalid-sandbox-token" },
      [401],
    );
  })().finally(() => {
    clearMockedEnv();
    setSecretKmsClientForTests(undefined);
  });
});

describe("AgentPhone linked Run outcomes", () => {
  it(
    "agentphone.bdd-057 admits an eight-digit SMS as a linked sender's prompt",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ channel: "sms" });
      const { execution } = await phone.sendPrompt("20260920");
      expect(execution.prompt).toContain("20260920");
      await phone.complete(execution);
      expect(phone.replies()).toMatchObject([
        {
          body: completionReply,
          toNumber: phone.handle,
        },
      ]);
    },
  );

  it(
    "agentphone.bdd-001 links a model verification failure to the original Web conversation",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const webUrl = "https://app.okou.ai";
      const phone = await setupLinkedPhoneRun({ link: "prompt", webUrl });
      const { execution } = await phone.sendPrompt("review this attachment");
      await phone.complete(execution, {
        error: "Account verification required",
        failureReason: "account_verification_required",
      });
      const reply = phone.replies().at(-1);
      const link = firstHttpsUrl(reply?.body);
      expect(link.origin).toBe(webUrl);
      expect(link.pathname).toMatch(/^\/chats\/[a-f0-9-]+$/u);
      expect(reply?.body).toContain(
        `Switch this conversation's model in Okou: ${link.href}`,
      );
      expect(reply?.body).toContain(
        "Send your previous request again after switching.",
      );
      const threadId = link.pathname.split("/").at(-1) ?? "";
      const chat = createChatFilesBddApi(context);
      const { events } = await chat.listThreadEvents(phone.actor, threadId);
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "run.failed",
          runId: execution.runId,
        }),
      );
    },
  );

  it(
    "agentphone.bdd-031 sends the first successful answer and contact card only once",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ media: true });
      const prompt = "hello";
      expect(phone.welcomeMessages).toHaveLength(3);
      for (const welcome of phone.welcomeMessages) {
        expect(welcome).toMatchObject({ mediaUrl: undefined, mediaUrls: [] });
      }
      const first = await phone.sendPrompt(prompt);
      const repeatCompletion = await phone.complete(first.execution, {
        answer: "Answer: hello",
      });
      expect(phone.replies()).toHaveLength(2);
      expect(phone.replies()[0]).toMatchObject({
        body: "Answer: hello",
        mediaUrls: [],
        mediaUrl: undefined,
      });
      expectContactCard(phone.replies()[1], phone.handle);
      await repeatCompletion();
      await phone.deliver(prompt, first.messageId);
      expect(phone.replies()).toHaveLength(2);
      expect(phone.dispatches()).toHaveLength(1);
      const second = await phone.sendPrompt("another question");
      await phone.complete(second.execution, {
        answer: "Answer: another question",
      });
      expect(phone.replies()).toHaveLength(3);
      expect(phone.replies()[2]).toMatchObject({
        body: "Answer: another question",
        replyToMessageId: second.messageId,
        mediaUrls: [],
        mediaUrl: undefined,
      });
    },
  );

  it(
    "agentphone.bdd-048 leaves the contact card pending through iMessage help",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ media: true });
      await phone.deliver("/help");
      expect(phone.replies()).toHaveLength(1);
      expect(phone.replies()[0]).toMatchObject({
        body: expect.stringContaining("/connect"),
        mediaUrl: undefined,
        mediaUrls: [],
      });
      expect(phone.dispatches()).toHaveLength(0);
      const { execution } = await phone.sendPrompt("a normal private question");
      await phone.complete(execution, { answer: "Here is your answer" });
      expectContactCard(phone.replies().at(-1), phone.handle);
    },
  );

  it(
    "agentphone.bdd-058 resolves a mixed-case iMessage sender to the original email link",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const handle = `bdd-${randomUUID()}@example.test`;
      const phone = await setupLinkedPhoneRun({ handle, personalModel: true });
      const from = `  ${handle.toUpperCase()}  `;
      const prompt = "Summarize my meeting notes";
      const { execution, messageId } = await phone.sendPrompt(prompt, from);
      expect(execution.prompt).toBe(prompt);
      await phone.complete(execution);
      expect(phone.replies()).toMatchObject([
        { body: completionReply, toNumber: from, replyToMessageId: messageId },
      ]);
      await expect(
        phone.integrations.getAgentPhoneLinkStatus(phone.actor),
      ).resolves.toMatchObject({
        linked: true,
        phoneHandle: handle,
      });
    },
  );

  it(
    "agentphone.bdd-067 delivers a Markdown answer as a direct plain-text iMessage reply",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ debug: true });
      const { execution, messageId } =
        await phone.sendPrompt("summarize my inbox");
      await phone.complete(execution, {
        answer: "## Inbox\n\n**One important note**",
      });
      expect(phone.replies()).toMatchObject([
        {
          body: "Inbox\n\nOne important note",
          toNumber: phone.handle,
          conversationId: undefined,
          replyToMessageId: messageId,
        },
      ]);
    },
  );

  it(
    "agentphone.bdd-074 keeps the same Run session and includes the preceding message in a follow-up",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ push: true });
      const first = await phone.sendPrompt("start session");
      await phone.complete(first.execution);
      const second = await phone.sendPrompt("follow up");
      expect(second.execution.appendSystemPrompt).toContain(
        "# Phone Message Context",
      );
      expect(second.execution.appendSystemPrompt).toContain("RELATIVE_INDEX");
      expect(second.execution.appendSystemPrompt).toContain(first.messageId);
      expect(second.execution.appendSystemPrompt).toContain(
        "SENDER: {id: BOT}",
      );
      await phone.complete(second.execution);
      const session = await phone.agentPhone.readRunSessionId(
        phone.actor,
        first.execution.runId,
      );
      expect(second.execution.nativeContinuation.sessionId).toBe(session);
      await expect(
        phone.agentPhone.readRunSessionId(phone.actor, second.execution.runId),
      ).resolves.toBe(session);
      expect(phone.replies()).toMatchObject([
        { body: completionReply, replyToMessageId: first.messageId },
        { body: completionReply, replyToMessageId: second.messageId },
      ]);
      expect(context.mocks.webpush.sendNotification).not.toHaveBeenCalled();
    },
  );

  it(
    "agentphone.bdd-080 delivers a generic iMessage failure without Web push",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ push: true });
      const { execution, messageId } = await phone.sendPrompt("now fail");
      await phone.complete(execution, { error: "The Run failed" });
      expect(phone.replies()).toMatchObject([
        {
          body: "Oops, something went wrong. Please try again later.",
          toNumber: phone.handle,
          replyToMessageId: messageId,
        },
      ]);
      expect(context.mocks.webpush.sendNotification).not.toHaveBeenCalled();
    },
  );

  it(
    "agentphone.bdd-088 delivers a later iMessage reply after a previous provider rejection",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const first = await phone.sendPrompt("first phone request");
      let rejectedMessage: unknown;
      server.use(
        http.post(
          `${AGENTPHONE_API_BASE_URL}/v1/messages`,
          async ({ request }) => {
            rejectedMessage = await request.json();
            return HttpResponse.json(
              { detail: "Could not send the message" },
              { status: 422 },
            );
          },
          { once: true },
        ),
      );
      const repeatCompletion = await phone.complete(first.execution);
      await repeatCompletion();
      expect(rejectedMessage).toMatchObject({
        body: completionReply,
        reply_to_message_id: first.messageId,
      });
      expect(phone.replies()).toHaveLength(0);
      const next = await phone.sendPrompt("try the next phone request");
      expect(next.execution.prompt).toContain("try the next phone request");
      await phone.complete(next.execution);
      expect(phone.replies()).toMatchObject([
        {
          body: completionReply,
          toNumber: phone.handle,
          replyToMessageId: next.messageId,
        },
      ]);
    },
  );

  it(
    "agentphone.bdd-097 dispatches and replies once across SMS and completion retries",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ channel: "sms", debug: true });
      const prompt = "process exactly once";
      const { execution, messageId } = await phone.sendPrompt(prompt);
      await phone.deliver(prompt, messageId);
      expect(execution.prompt).toContain(prompt);
      const repeatCompletion = await phone.complete(execution);
      await repeatCompletion();
      await phone.deliver(prompt, messageId);
      expect(phone.dispatches()).toHaveLength(1);
      expect(phone.replies()).toMatchObject([
        {
          body: completionReply,
          toNumber: phone.handle,
        },
      ]);
    },
  );
});

const phoneChat = createChatFilesBddApi(context);
const phoneThreadLifecycle = setupApp({ context, routes: chatThreadRoutes })(
  chatThreadsContract,
);
const phoneFiles = setupApp({ context, routes: webFileUrlRoutes })(
  webFilesContract,
);

function authenticatePhoneMember(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return AUTH_HEADERS;
}

async function phoneThreads(actor: ApiTestUser) {
  const result = await accept(
    phoneThreadLifecycle.events({
      headers: authenticatePhoneMember(actor),
      query: {},
    }),
    [200],
  );
  return result.body.events.filter((event) => {
    return event.kind === "created";
  });
}

function requiredPiSession(execution: { readonly piSessionId?: string }) {
  if (!execution.piSessionId) {
    throw new Error("Expected the built-in Runner session");
  }
  return execution.piSessionId;
}

function requirePhoneFile(prompt: string) {
  const match = prompt.match(
    /\[Web file\] canonical-photo\.png \(image\/png\)\n\s*\[ID\] ([a-f0-9-]+)/u,
  );
  if (!match?.[1]) {
    throw new Error("Expected a canonical PNG attachment in the Runner prompt");
  }
  return match[1];
}

describe("AgentPhone thread continuity, recovery, and attachments", () => {
  it(
    "agentphone.bdd-075 keeps one DM session across changing provider conversations and SMS",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const first = await phone.sendPrompt("First iMessage thread");
      const threadId = requiredPiSession(first.execution);
      expect(first.execution.prompt).toBe("First iMessage thread");
      expect(first.execution.appendSystemPrompt).toContain(
        `Conversation ID: ${phone.conversationId}`,
      );
      await phone.complete(first.execution);

      const changed = uniqueConversationId();
      await phone.deliver("Second iMessage thread", undefined, phone.handle, {
        conversationId: changed,
      });
      const second = await phone.nextRun();
      expect(second.prompt).toBe("Second iMessage thread");
      expect(second.appendSystemPrompt).toContain(
        `Conversation ID: ${changed}`,
      );
      expect(second.nativeContinuation.sessionId).toBe(threadId);
      await phone.complete(second);

      await phone.deliver("Same sender by SMS", undefined, phone.handle, {
        channel: "sms",
        conversationId: null,
      });
      const third = await phone.nextRun();
      expect(third.prompt).toBe("Same sender by SMS");
      expect(third.appendSystemPrompt).toContain("Channel: sms");
      expect(third.appendSystemPrompt).not.toContain("Conversation ID:");
      expect(third.nativeContinuation.sessionId).toBe(threadId);
      await phone.complete(third);

      await expect(phoneThreads(phone.actor)).resolves.toMatchObject([
        { chatThreadId: threadId },
      ]);
    },
  );

  it(
    "agentphone.bdd-077 dispatches an unrecognized slash command as the full phone prompt",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const { execution } = await phone.sendPrompt("/unrecognized_command");
      expect(execution.prompt).toBe("/unrecognized_command");
      await phone.complete(execution);
    },
  );

  it(
    "agentphone.bdd-078 explains the ChatGPT subscription limit and continues after a switch",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ personalCodex: true });
      const [{ execution, messageId }, alternateAccountId] = await Promise.all([
        phone.sendPrompt("Finish my report"),
        addRecoverySubscription(context, phone.actor, "codex-oauth-token"),
      ]);
      const providerMessage = "Native usage limit details from the sandbox";
      await phone.complete(execution, {
        error: providerMessage,
        failureReason: "usage_limit",
      });
      const [reply] = phone.replies();
      expect(reply).toMatchObject({
        toNumber: phone.handle,
        replyToMessageId: messageId,
      });
      expect(reply?.body).toContain("Your ChatGPT (Codex) subscription");
      expect(reply?.body).toContain(
        "Wait for your subscription allowance to reset",
      );
      expect(reply?.body).toContain("?settings=model");
      expect(reply?.body).toContain('reply "continue"');
      expect(reply?.body).not.toContain(providerMessage);

      const priorTyping = phone.sends.typing.length;
      mockNow(now() + 2 * 1000);
      await createAuthDeviceSupportApi(
        context,
      ).activatePersonalModelProviderAccount(phone.actor, alternateAccountId);
      const resumed = await phone.nextRun();
      expect(resumed.prompt).toBe("continue");
      expect(phone.sends.typing.slice(priorTyping)).toContain(
        phone.conversationId,
      );
    },
  );

  it(
    "agentphone.bdd-081 gives the linked workspace's billing recovery after a Run exhausts credits",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      phone.mockWorkspaceName(phone.actor, "Finance * Operations");
      const { execution, messageId } = await phone.sendPrompt(
        "@Okou finish my report",
      );
      const threadId = requiredPiSession(execution);
      await phone.complete(execution, {
        error: "Credits exhausted",
        failureReason: "insufficient_credits",
      });
      const [reply] = phone.replies();
      expect(reply).toMatchObject({
        toNumber: phone.handle,
        replyToMessageId: messageId,
      });
      expect(reply?.body).toContain("Finance * Operations");
      expect(reply?.body).toContain("send /switch");
      expect(reply?.body).toContain("Add credits to continue.");
      expect(reply?.body).toContain("/?settings=billing");
      expect(reply?.body).not.toContain("billingView=plans");
      const { events } = await phoneChat.listThreadEvents(
        phone.actor,
        threadId,
      );
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "run.failed",
          runId: execution.runId,
          failureReason: "insufficient_credits",
        }),
      );
    },
  );

  it(
    "agentphone.bdd-089 suppresses late phone replies once the running thread is deleted",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const { execution } = await phone.sendPrompt(
        "delete this phone conversation",
      );
      const threadId = requiredPiSession(execution);
      await phoneChat.requestDeleteThread(phone.actor, threadId, [204]);
      await phone.complete(execution, {
        error: "Run stopped after the thread was deleted",
        failureReason: "account_verification_required",
      });
      await phoneChat.requestListThreadEvents(
        phone.actor,
        threadId,
        { sinceSeqId: 0 },
        [404],
      );
      expect(phone.replies()).toStrictEqual([]);
    },
  );

  it(
    "agentphone.bdd-092 continues one session from SMS to Web and back to SMS",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ channel: "sms" });
      const first = await phone.sendPrompt("start on my phone");
      const threadId = requiredPiSession(first.execution);
      expect(first.execution.appendSystemPrompt).toContain(
        "# Current Integration\nYou are currently running inside: Phone text messaging (iMessage/SMS)",
      );
      expect(first.execution.appendSystemPrompt).toContain("Channel: sms");
      await phone.complete(first.execution);
      expect(phone.replies()).toMatchObject([{ body: completionReply }]);

      await phoneChat.requestSendEvent(
        phone.actor,
        {
          threadId,
          prompt: "continue from the web",
          clientEventId: randomUUID(),
        },
        [201],
      );
      const web = await phone.nextRun();
      expect(web.prompt).toBe("continue from the web");
      expect(web.nativeContinuation.sessionId).toBe(threadId);
      await phone.complete(web);
      expect(phone.replies()).toMatchObject([{ body: completionReply }]);

      await phone.deliver("finish back on my phone", undefined, phone.handle, {
        recentHistory: [
          {
            messageId: first.messageId,
            from: phone.handle,
            message: "start on my phone",
          },
        ],
      });
      const last = await phone.nextRun();
      expect(last.prompt).toBe("finish back on my phone");
      expect(last.nativeContinuation.sessionId).toBe(threadId);
      await phone.complete(last);
      const rows = await phoneChat.listThreadEventRows(phone.actor, threadId);
      expect(rows).toContainEqual(
        expect.objectContaining({
          eventType: "input.prompt",
          runId: first.execution.runId,
          contextType: "agentphone",
          payload: {
            userMessage: {
              version: 1,
              parts: expect.arrayContaining([
                {
                  type: "source",
                  kind: "agentphone",
                  href: `sms:${AGENTPHONE_BDD_PHONE_NUMBER}`,
                },
              ]),
            },
          },
        }),
      );
      expect(phone.replies()).toMatchObject([
        { body: completionReply },
        { body: completionReply },
      ]);
      await expect(phoneThreads(phone.actor)).resolves.toMatchObject([
        { chatThreadId: threadId },
      ]);
    },
  );

  it(
    "agentphone.bdd-093 preserves FIFO order for two phone messages waiting on an active Run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ channel: "sms" });
      const first = await phone.sendPrompt("first queued prompt");
      const threadId = requiredPiSession(first.execution);
      await phone.deliver("second queued prompt");
      await phone.deliver("third queued prompt");
      const { events } = await phoneChat.listThreadEvents(
        phone.actor,
        threadId,
      );
      const pendingInput = events.find((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.userMessage.parts.some((part) => {
            return part.type === "text" && part.text === "second queued prompt";
          })
        );
      });
      const initialDispatches = phone.dispatches().map((dispatch) => {
        return dispatch.executionContext.prompt;
      });
      await phone.complete(first.execution);

      const second = await phone.nextRun();
      await phone.complete(second);

      const third = await phone.nextRun();
      await phone.complete(third);

      expect(pendingInput).toBeDefined();
      expect(pendingInput?.runId).toBeUndefined();
      expect(initialDispatches).toStrictEqual(["first queued prompt"]);
      expect(second.nativeContinuation.sessionId).toBe(threadId);
      expect(third.nativeContinuation.sessionId).toBe(threadId);
      expect(
        phone.dispatches().map((dispatch) => {
          return dispatch.executionContext.prompt;
        }),
      ).toStrictEqual([
        "first queued prompt",
        "second queued prompt",
        "third queued prompt",
      ]);
    },
  );

  it(
    "agentphone.bdd-101 keeps the imported MMS attachment and message text across two Runs",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ channel: "sms" });
      const png = Buffer.from(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a5YQAAAAASUVORK5CYII=",
        "base64",
      );
      const mediaUrl = "https://phone-media.example.test/canonical-photo.png";
      const objects = new Map<string, Buffer>();
      installWorkflowVolumeS3Fixture(context, objects);
      server.use(
        http.get(mediaUrl, () => {
          return new HttpResponse(new Uint8Array(png), {
            headers: { "Content-Type": "image/png" },
          });
        }),
        http.get(
          "https://r2.example.com/storage/archive.tar.gz",
          ({ request }) => {
            const object =
              new URL(request.url).searchParams.get("object") ?? "";
            const bytes = objects.get(object.slice(object.indexOf("/") + 1));
            return bytes
              ? new HttpResponse(new Uint8Array(bytes), {
                  headers: { "Content-Type": "image/png" },
                })
              : new HttpResponse(null, { status: 404 });
          },
        ),
      );
      const firstId = await phone.deliver(
        "inspect imported photo",
        undefined,
        phone.handle,
        { channel: "mms", mediaUrl },
      );
      const first = await phone.nextRun();
      const threadId = requiredPiSession(first);
      const fileId = requirePhoneFile(first.prompt);
      expect(first.prompt).toMatch(/^inspect imported photo\s+\[Web file\]/u);
      expect(first.prompt).not.toContain(mediaUrl);
      expect(fileId).not.toBe(firstId);
      const file = await accept(
        phoneFiles.fileUrl({
          headers: {
            authorization: `Bearer ${first.platformEnvironment.OKOU_TOKEN ?? ""}`,
          },
          query: { file_id: fileId },
        }),
        [200],
      );
      const download = await fetch(file.body.url);
      expect(download.status).toBe(200);
      expect(Buffer.from(await download.arrayBuffer())).toStrictEqual(png);
      await phone.complete(first);

      server.use(
        http.get(mediaUrl, () => {
          return new HttpResponse(null, { status: 404 });
        }),
      );
      await phone.deliver(
        "inspect the same photo again",
        undefined,
        phone.handle,
        { channel: "mms", mediaUrl },
      );
      const second = await phone.nextRun();
      expect(second.prompt).toMatch(
        /^inspect the same photo again\s+\[Web file\]/u,
      );
      expect(requirePhoneFile(second.prompt)).toBe(fileId);
      const { events } = await phoneChat.listThreadEvents(
        phone.actor,
        threadId,
      );
      for (const runId of [first.runId, second.runId]) {
        const event = events.find((entry) => {
          return entry.eventType === "input.prompt" && entry.runId === runId;
        });
        expect(event).toMatchObject({
          userMessage: {
            parts: expect.arrayContaining([
              expect.objectContaining({ type: "file", fileId }),
            ]),
          },
        });
      }
      await phone.complete(second);
    },
  );
});

type LinkedPhone = Awaited<ReturnType<typeof setupLinkedPhoneRun>>;
type PhoneExecution = Awaited<ReturnType<LinkedPhone["nextRun"]>>;

const runPhoneMessages = setupApp({
  context,
  routes: integrationsPhoneMessageRoutes,
});
const runPhoneGroups = setupApp({
  context,
  routes: integrationsAgentPhoneGroupRoutes,
})(integrationsAgentPhoneContract);

function runCliHeaders(execution: PhoneExecution) {
  const token = execution.platformEnvironment.OKOU_TOKEN;
  if (!token) {
    throw new Error("Expected the phone Run's CLI token");
  }
  return { authorization: `Bearer ${token}` };
}

async function reactWithRunToken(
  execution: PhoneExecution,
  messageId: string,
  reaction: string,
) {
  const { body } = await accept(
    runPhoneMessages(integrationsPhoneMessageContract).sendReaction({
      headers: runCliHeaders(execution),
      body: { messageId, reaction },
    }),
    [200],
  );
  return body;
}

function expectReactionGuidance(execution: PhoneExecution, messageId: string) {
  const prompt = execution.appendSystemPrompt ?? "";
  expect(prompt).toContain(`Message ID: ${messageId}`);
  expect(prompt).toContain("okou phone reaction <message-id>");
  expect(prompt).toContain("does not require a separate user request");
}

function groupMessage(
  phone: LinkedPhone,
  body: string,
  delivery: Parameters<LinkedPhone["deliver"]>[3] = {},
) {
  return phone.deliver(body, undefined, phone.handle, {
    isGroup: true,
    participants: [
      { identifier: phone.handle },
      { identifier: AGENTPHONE_BDD_PHONE_NUMBER },
    ],
    ...delivery,
  });
}

async function checkOpeningAddress(text: string, prompt: string) {
  const phone = await setupLinkedPhoneRun();
  const messageId = await groupMessage(phone, text);
  const execution = await phone.nextRun();
  expect(execution.prompt).toBe(prompt);
  await phone.complete(execution);
  expect(phone.replies()).toMatchObject([
    {
      body: completionReply,
      toNumber: bddGroupId(phone.conversationId),
      replyToMessageId: messageId,
    },
  ]);
}

describe("AgentPhone run reactions and group addressing", () => {
  it(
    "agentphone.bdd-003 lets a direct iMessage Run react to its triggering message",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const { execution, messageId } = await phone.sendPrompt(
        "@Okou review this plan",
      );
      expectReactionGuidance(execution, messageId);
      await expect(
        reactWithRunToken(execution, messageId, "🔥"),
      ).resolves.toMatchObject({
        ok: true,
        messageId,
        reaction: "🔥",
        channel: "imessage",
        reactionId: expect.stringMatching(/^rxn_/u),
      });
      expect(phone.reactions).toStrictEqual([{ messageId, reaction: "🔥" }]);
      await phone.complete(execution);
    },
  );

  it(
    "agentphone.bdd-004 lets a group Run react and the member react to the archived answer",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const messageId = await groupMessage(phone, "@Okou review this plan");
      const execution = await phone.nextRun();
      expectReactionGuidance(execution, messageId);
      await expect(
        reactWithRunToken(execution, messageId, "🔥"),
      ).resolves.toMatchObject({
        ok: true,
        messageId,
        reaction: "🔥",
        channel: "imessage",
        reactionId: expect.stringMatching(/^rxn_/u),
      });
      await phone.complete(execution);
      const [answer] = phone.replies();
      expect(answer).toMatchObject({
        body: completionReply,
        toNumber: bddGroupId(phone.conversationId),
      });
      if (!answer) {
        throw new Error("Expected Okou's group answer");
      }
      const member = await phone.integrations.requestSendPhoneReaction(
        phone.actor,
        { messageId: answer.messageId, reaction: "like" },
        [200],
      );
      expect(expectProp(member.body, "ok").ok).toBeTruthy();
      expect(phone.reactions).toStrictEqual([
        { messageId, reaction: "🔥" },
        { messageId: answer.messageId, reaction: "like" },
      ]);
    },
  );

  it(
    "agentphone.bdd-131 replies in the group when the opening mention lost its at-sign",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkOpeningAddress("Okou hi", "Okou hi"),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "agentphone.bdd-132 replies in the group to a spaced opening mention before a full-width comma",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        checkOpeningAddress("  OKOU，帮我总结", "OKOU，帮我总结"),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "agentphone.bdd-135 ignores group text that names Okou without addressing it",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      await groupMessage(phone, "Okou establish the group thread");
      const established = await phone.nextRun();
      await phone.complete(established);
      const dispatched = phone.dispatches().length;
      const sent = phone.replies().length;
      for (const text of [
        "okou.ai has the answer",
        "OkouHelper hi",
        "I think Okou would probably know",
      ]) {
        await groupMessage(phone, text);
      }
      expect(phone.dispatches()).toHaveLength(dispatched);
      expect(phone.replies()).toHaveLength(sent);
    },
  );

  it(
    "agentphone.bdd-127 continues replies to an ambient group message in one thread",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const ambient = await groupMessage(
        phone,
        "The launch is scheduled for Friday",
      );
      await groupMessage(phone, "@Okou summarize this plan", {
        replyToMessageId: ambient,
      });
      const first = await phone.nextRun();
      expect(first.nativeContinuation.sessionId).toBeNull();
      await phone.complete(first);
      await groupMessage(phone, "@Okou list the risks", {
        replyToMessageId: ambient,
      });
      const second = await phone.nextRun();
      expect(second.nativeContinuation.sessionId).toBe(
        requiredPiSession(first),
      );
      await phone.complete(second);
      await expect(phoneThreads(phone.actor)).resolves.toMatchObject([
        { chatThreadId: requiredPiSession(first) },
      ]);
    },
  );

  it(
    "agentphone.bdd-130 keeps a mention-only group prompt tied to the archived task",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const archived = "https://example.com/article";
      const providerOnly = "https://provider-only.example/article";
      await groupMessage(phone, `Check the broken article at ${archived}`);
      await groupMessage(phone, "@okou", {
        recentHistory: [
          {
            messageId: `ap-msg-${randomUUID()}`,
            from: phone.handle,
            message: `Also look at ${providerOnly}`,
          },
        ],
      });
      const mention = await phone.nextRun();
      expect(mention.prompt).toBe("@okou");
      expect(mention.appendSystemPrompt).toContain(archived);
      expect(mention.appendSystemPrompt).not.toContain(providerOnly);
      await phone.complete(mention);

      await groupMessage(phone, "and schedule it for Monday", {
        mentions: [{ username: "okou" }],
      });
      const scheduled = await phone.nextRun();
      expect(scheduled.prompt).toBe("and schedule it for Monday");
      await phone.complete(scheduled);
      const dispatched = phone.dispatches().length;
      await groupMessage(phone, "I think okou would probably know");
      expect(phone.dispatches()).toHaveLength(dispatched);
    },
  );

  it(
    "agentphone.bdd-018 sends an explicit group message with the Run token and archives it for both members",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const peer = phone.bdd.user();
      const peerPhone = uniquePhoneHandle();
      await phone.linkWithCode(peer, peerPhone);
      const groupId = bddGroupId(phone.conversationId);
      const roster = [phone.handle, peerPhone, AGENTPHONE_BDD_PHONE_NUMBER];
      server.use(
        http.get(
          `${AGENTPHONE_API_BASE_URL}/v1/conversations/${phone.conversationId}`,
          () => {
            return HttpResponse.json({
              id: phone.conversationId,
              agentId: AGENTPHONE_BDD_AGENT_ID,
              phoneNumber: AGENTPHONE_BDD_PHONE_NUMBER,
              isGroup: true,
              groupId,
              groupName: "Project group",
              participants: roster.map((identifier) => {
                return { identifier };
              }),
            });
          },
        ),
      );
      await groupMessage(phone, "@Okou prepare a group update", {
        participants: roster.map((identifier) => {
          return { identifier };
        }),
      });
      const execution = await phone.nextRun();
      const prompt = execution.appendSystemPrompt ?? "";
      expect(prompt).toContain(`Group ID: ${groupId}`);
      expect(prompt).toContain(`okou imessage message send --to ${groupId}`);
      expect(prompt).toContain("okou imessage group list --help");
      expect(prompt).toContain("okou imessage group history --help");

      // The sender's Clerk profile names them, and their membership answers
      // the Run token's workspace check after the peer signed in.
      mockClerkUsers(context, [
        {
          id: phone.actor.userId,
          emailAddresses: [
            {
              id: `email_${phone.actor.userId}`,
              emailAddress: phone.actor.email,
            },
          ],
          primaryEmailAddressId: `email_${phone.actor.userId}`,
          firstName: "Linghan",
          lastName: "Hu",
        },
      ]);
      context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue(
        {
          data: [
            {
              organization: { id: phone.actor.orgId },
              role: phone.actor.orgRole ?? "org:admin",
              createdAt: 1,
            },
          ],
        },
      );
      const headers = runCliHeaders(execution);
      const listed = await accept(
        runPhoneGroups.listGroups({ headers, query: { limit: 25 } }),
        [200],
      );
      expect(listed.body.groups).toStrictEqual([
        {
          groupId,
          conversationId: phone.conversationId,
          groupName: "Project group",
          agentphoneAgentId: AGENTPHONE_BDD_AGENT_ID,
          lastMessageAt: expect.any(String),
        },
      ]);
      const sent = await accept(
        runPhoneMessages(integrationsAgentPhoneContract).groupMessage({
          headers,
          body: { groupId, text: "The group update is ready" },
        }),
        [200],
      );
      expect(sent.body).toMatchObject({ ok: true, toNumber: groupId });
      const delivered = "The group update is ready\n\nTriggered by Linghan Hu";
      expect(
        phone.replies().filter((message) => {
          return message.toNumber === groupId;
        }),
      ).toMatchObject([{ messageId: sent.body.messageId, body: delivered }]);
      for (const member of [phone.actor, peer]) {
        const history = await phone.integrations.requestAgentPhoneGroupHistory(
          member,
          { groupId, limit: 100 },
          [200],
        );
        expect(expectProp(history.body, "messages").messages).toContainEqual(
          expect.objectContaining({
            id: sent.body.messageId,
            direction: "outbound",
            channel: "imessage",
            body: delivered,
          }),
        );
      }
    },
  );

  it(
    "agentphone.bdd-079 explains the Claude subscription limit and continues after a switch",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ personalClaude: true });
      const [{ execution, messageId }, alternateAccountId] = await Promise.all([
        phone.sendPrompt("Finish my report"),
        addRecoverySubscription(
          context,
          phone.actor,
          "claude-code-oauth-token",
        ),
      ]);
      const providerMessage = "Native usage limit details from the sandbox";
      await phone.complete(execution, {
        error: providerMessage,
        failureReason: "usage_limit",
      });
      const [reply] = phone.replies();
      expect(reply).toMatchObject({
        toNumber: phone.handle,
        replyToMessageId: messageId,
      });
      expect(reply?.body).toContain("Your Claude subscription");
      expect(reply?.body).toContain(
        "Wait for your subscription allowance to reset",
      );
      expect(reply?.body).toContain("?settings=model");
      expect(reply?.body).toContain('reply "continue"');
      expect(reply?.body).not.toContain(providerMessage);

      const priorTyping = phone.sends.typing.length;
      mockNow(now() + 2 * 1000);
      await createAuthDeviceSupportApi(
        context,
      ).activatePersonalModelProviderAccount(phone.actor, alternateAccountId);
      const resumed = await phone.nextRun();
      expect(resumed.prompt).toBe("continue");
      expect(phone.sends.typing.slice(priorTyping)).toContain(
        phone.conversationId,
      );
    },
  );
});

async function groupTurn(
  phone: LinkedPhone,
  body: string,
  delivery: Parameters<LinkedPhone["deliver"]>[3] = {},
) {
  const messageId = await groupMessage(phone, body, delivery);
  const execution = await phone.nextRun();
  await phone.complete(execution);
  const answer = phone.replies().at(-1);
  if (!answer) {
    throw new Error(`Expected Okou's group answer to ${body}`);
  }
  return {
    messageId,
    answerId: answer.messageId,
    prompt: execution.prompt,
    session: requiredPiSession(execution),
    resumed: execution.nativeContinuation.sessionId,
  };
}

describe("AgentPhone iMessage group threads", () => {
  it(
    "agentphone.bdd-126 (1/4) resumes the group's main thread and keeps another group separate",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const root = await groupTurn(phone, "@Okou plan the launch");
      const followUp = await groupTurn(phone, "@Okou add the budget");
      const other = await groupTurn(phone, "@Okou plan the offsite", {
        conversationId: uniqueConversationId(),
      });
      expect(root.resumed).toBeNull();
      expect(followUp).toMatchObject({
        session: root.session,
        resumed: root.session,
      });
      expect(other.resumed).toBeNull();
      expect(other.session).not.toBe(root.session);
      await expect(phoneThreads(phone.actor)).resolves.toHaveLength(2);
    },
  );

  it(
    "agentphone.bdd-126 (2/4) forks a persistent branch from a reply to the root",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const root = await groupTurn(phone, "@Okou plan the launch");
      const branch = await groupTurn(phone, "@Okou draft the invite", {
        replyToMessageId: root.messageId,
      });
      const toBranch = await groupTurn(phone, "@Okou shorten it", {
        replyToMessageId: branch.messageId,
      });
      const toAnswer = await groupTurn(phone, "@Okou add a date", {
        replyToMessageId: branch.answerId,
      });
      expect(branch.resumed).toBeNull();
      expect(branch.session).not.toBe(root.session);
      for (const turn of [toBranch, toAnswer]) {
        expect(turn).toMatchObject({
          session: branch.session,
          resumed: branch.session,
        });
      }
      await expect(phoneThreads(phone.actor)).resolves.toHaveLength(2);
    },
  );

  it(
    "agentphone.bdd-126 (3/4) keeps later root replies on the branch and returns other messages to the main thread",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const root = await groupTurn(phone, "@Okou plan the launch");
      const branch = await groupTurn(phone, "@Okou draft the invite", {
        replyToMessageId: root.messageId,
      });
      const rootAgain = await groupTurn(phone, "@Okou include the venue", {
        replyToMessageId: root.messageId,
      });
      const back = await groupTurn(phone, "@Okou what is next");
      expect(rootAgain).toMatchObject({
        session: branch.session,
        resumed: branch.session,
      });
      expect(back).toMatchObject({
        session: root.session,
        resumed: root.session,
      });
      await expect(phoneThreads(phone.actor)).resolves.toHaveLength(2);
    },
  );

  it(
    "agentphone.bdd-126 (4/4) starts a separate thread for a reply to the main bot answer",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const root = await groupTurn(phone, "@Okou plan the launch");
      const branch = await groupTurn(phone, "@Okou draft the invite", {
        replyToMessageId: root.messageId,
      });
      const answerReply = await groupTurn(phone, "@Okou explain that answer", {
        replyToMessageId: root.answerId,
      });
      expect(answerReply.resumed).toBeNull();
      expect([root.session, branch.session]).not.toContain(answerReply.session);
      await expect(phoneThreads(phone.actor)).resolves.toHaveLength(3);
    },
  );
});

async function linkChangeSkipsCompletions(
  change: (phone: LinkedPhone) => Promise<void>,
) {
  const phone = await setupLinkedPhoneRun();
  const [direct, group] = [
    await phone.sendPrompt("Finish the direct task"),
    await (async () => {
      await groupMessage(phone, "@Okou finish the group task");
      return { execution: await phone.nextRun() };
    })(),
  ];
  await change(phone);
  const sent = phone.sends.messages.length;
  await phone.complete(direct.execution);
  await phone.complete(group.execution);
  return phone.sends.messages.slice(sent);
}

const runPhoneDownloads = setupApp({
  context,
  routes: integrationsPhoneDownloadFileRoutes,
})(integrationsPhoneDownloadFileContract);

describe("AgentPhone recovery and changed links", () => {
  it(
    "agentphone.bdd-108 gives a later recipient the group photo and bot reply received before they connected",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const recipientPhone = uniquePhoneHandle();
      const groupId = bddGroupId(phone.conversationId);
      const participants = [
        phone.handle,
        recipientPhone,
        AGENTPHONE_BDD_PHONE_NUMBER,
      ].map((identifier) => {
        return { identifier };
      });
      const photoUrl = "https://media.agentphone.test/pre-link-photo.jpg";
      server.use(
        http.get(photoUrl, () => {
          return new HttpResponse("photo bytes", {
            headers: { "Content-Type": "image/jpeg" },
          });
        }),
      );
      const photoId = await phone.deliver("", undefined, phone.handle, {
        isGroup: true,
        participants,
        mediaUrl: photoUrl,
      });
      const helpId = await groupMessage(phone, "/help @Okou", { participants });
      const [help] = phone.replies();
      expect(help).toMatchObject({
        toNumber: groupId,
        replyToMessageId: helpId,
      });

      mockNow(now() + 1000);
      const recipient = phone.bdd.user();
      await Promise.all([
        phone.provisionProMember(recipient),
        phone.linkWithCode(recipient, recipientPhone),
      ]);
      const history = await phone.integrations.requestAgentPhoneGroupHistory(
        recipient,
        { groupId, limit: 100 },
        [200],
      );
      const messages = expectProp(history.body, "messages").messages;
      expect(messages).toContainEqual(
        expect.objectContaining({ id: photoId, mediaUrl: photoUrl }),
      );
      expect(messages).toContainEqual(
        expect.objectContaining({
          id: help?.messageId,
          direction: "outbound",
          body: help?.body,
        }),
      );

      const recipientRuns = publicRunOwner(context, recipient, {
        restoreEnvironment: () => {
          phone.integrations.configureAgentPhoneProvider();
          phone.integrations.configureAgentPhoneWebhook();
          phone.agentPhone.captureAgentPhoneSends();
        },
      });
      const runsApi = createRunsApi(context);
      await phone.deliver(
        "@Okou what is in the photo above?",
        undefined,
        recipientPhone,
        { isGroup: true, participants },
      );
      const execution = await recipientRuns.run(async () => {
        const next = await runsApi.nextReceivedExecution(phone.runnerGroup);
        recipientRuns.rememberExecution(next.runId, next.sandboxToken);
        return next;
      });
      expect(execution.appendSystemPrompt).toContain(
        "[Phone file] pre-link-photo.jpg (image/jpeg)",
      );
      expect(execution.appendSystemPrompt).toContain(photoId);
      await accept(
        runPhoneDownloads.download({
          headers: runCliHeaders(execution),
          query: { file_id: photoId },
        }),
        [200],
      );
    },
  );

  it(
    "agentphone.bdd-137 tells the group about the workspace run limit and starts the prompt once a slot frees",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
      const phone = await setupLinkedPhoneRun();
      const notice =
        "The workspace has reached its concurrent run limit; this will start automatically when a slot frees up.";
      await phone.deliver("Occupy the only run slot", undefined, phone.handle, {
        channel: "sms",
        conversationId: null,
      });
      const active = await phone.nextRun();
      const noticesSent = () => {
        return phone.replies().filter((message) => {
          return message.body === notice;
        });
      };
      expect(noticesSent()).toStrictEqual([]);
      const dispatched = phone.dispatches().length;
      const messageId = await groupMessage(
        phone,
        "Okou wait for an org run slot",
      );
      expect(noticesSent()).toMatchObject([
        {
          toNumber: bddGroupId(phone.conversationId),
          replyToMessageId: messageId,
        },
      ]);
      expect(phone.dispatches()).toHaveLength(dispatched);
      await expect(phoneThreads(phone.actor)).resolves.toHaveLength(2);

      await phone.complete(active);
      const started = await phone.nextRun();
      expect(started.prompt).toBe("Okou wait for an org run slot");
      expect(noticesSent()).toHaveLength(1);
    },
  );

  it(
    "agentphone.bdd-102 lets the Run download media-only MMS once the provider serves it",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun({ channel: "sms" });
      const mediaUrl = "https://media.agentphone.test/media-only.png";
      let available = false;
      server.use(
        http.get(mediaUrl, () => {
          return available
            ? new HttpResponse("incoming bytes", {
                headers: { "Content-Type": "image/png" },
              })
            : new HttpResponse(null, { status: 503 });
        }),
      );
      const messageId = await phone.deliver("", undefined, phone.handle, {
        channel: "mms",
        mediaUrl,
      });
      const execution = await phone.nextRun();
      expect(execution.prompt).toContain("[Phone file]");
      available = true;
      const download = await accept(
        runPhoneDownloads.download({
          headers: runCliHeaders(execution),
          query: { file_id: messageId },
        }),
        [200],
      );
      if (!(download.body instanceof Blob)) {
        throw new Error("Expected the downloaded phone file bytes");
      }
      await expect(download.body.text()).resolves.toBe("incoming bytes");
    },
  );

  it(
    "agentphone.bdd-082 gives a group billing recovery without naming the workspace",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      phone.mockWorkspaceName(phone.actor, "Finance * Operations");
      const messageId = await groupMessage(phone, "@Okou finish my report");
      const execution = await phone.nextRun();
      const threadId = requiredPiSession(execution);
      await phone.complete(execution, {
        error: "Credits exhausted",
        failureReason: "insufficient_credits",
      });
      const [reply] = phone.replies();
      expect(reply).toMatchObject({
        toNumber: bddGroupId(phone.conversationId),
        replyToMessageId: messageId,
      });
      expect(reply?.body).not.toContain("Finance * Operations");
      expect(reply?.body).toContain("Add credits to continue.");
      expect(reply?.body).toContain("/?settings=billing");
      expect(reply?.body).not.toContain("billingView=plans");
      const { events } = await phoneChat.listThreadEvents(
        phone.actor,
        threadId,
      );
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "run.failed",
          runId: execution.runId,
          failureReason: "insufficient_credits",
        }),
      );
    },
  );

  it(
    "agentphone.bdd-139 skips completion delivery after the member unlinks the phone",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        linkChangeSkipsCompletions(async (phone) => {
          await phone.integrations.requestUnlinkAgentPhone(phone.actor, [204]);
        }),
      ).resolves.toStrictEqual([]);
    },
  );

  it(
    "agentphone.bdd-140 skips completion delivery after the phone asks to switch workspaces",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        linkChangeSkipsCompletions(async (phone) => {
          const before = phone.sends.messages.length;
          await phone.deliver("/switch");
          expect(
            phone.sends.messages.slice(before).some((message) => {
              return message.body?.includes("/settings/agentphone?") ?? false;
            }),
          ).toBeTruthy();
        }),
      ).resolves.toStrictEqual([]);
    },
  );

  it(
    "agentphone.bdd-141 skips completion delivery after the member connects a replacement phone",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        linkChangeSkipsCompletions(async (phone) => {
          const payload = await phone.agentPhone.requestConnectLink(
            uniquePhoneHandle(),
            phone.sends,
            "imessage",
          );
          await phone.integrations.requestConnectAgentPhone(
            phone.actor,
            { ...payload, replacePhoneHandle: phone.handle },
            [200],
          );
        }),
      ).resolves.toStrictEqual([]);
    },
  );
});

function groupRoster(...identifiers: readonly string[]) {
  return [...identifiers, AGENTPHONE_BDD_PHONE_NUMBER].map((identifier) => {
    return { identifier };
  });
}

describe("AgentPhone iMessage group lifecycle", () => {
  it(
    "agentphone.bdd-129 (1/5) answers a long-ID group mention without provider-only history",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      // `group:<id>` exceeds 255 characters while the ID itself fits.
      const conversationId = `conv_${"x".repeat(247)}`;
      const providerOnly = "Provider-only budget note";
      const messageId = await groupMessage(
        phone,
        "@Okou summarize this thread",
        {
          conversationId,
          recentHistory: [
            {
              messageId: `ap-msg-${randomUUID()}`,
              from: phone.handle,
              message: providerOnly,
            },
          ],
        },
      );
      const execution = await phone.nextRun();
      expect(execution.prompt).toBe("@Okou summarize this thread");
      expect(execution.appendSystemPrompt).not.toContain(providerOnly);
      const heartbeat = await createWebhookCallbackApi(
        context,
      ).requestAgentHeartbeat(
        { runId: execution.runId },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      expect(heartbeat.body).toMatchObject({
        ok: true,
        typingRefreshIntervalSeconds: 4,
      });
      await phone.complete(execution);
      expect(phone.replies()).toMatchObject([
        {
          body: completionReply,
          toNumber: bddGroupId(conversationId),
          replyToMessageId: messageId,
        },
      ]);
      const threadId = requiredPiSession(execution);
      await expect(phoneThreads(phone.actor)).resolves.toMatchObject([
        { chatThreadId: threadId },
      ]);
      const rows = await phoneChat.listThreadEventRows(phone.actor, threadId);
      expect(rows).toContainEqual(
        expect.objectContaining({
          eventType: "input.prompt",
          runId: execution.runId,
          contextType: "agentphone",
        }),
      );
    },
  );

  it(
    "agentphone.bdd-129 (2/5) renders the stored group context with the sender and bot for a reply",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const root = await groupTurn(phone, "@Okou summarize this thread");
      await groupMessage(phone, "@Okou expand on that", {
        replyToMessageId: root.answerId,
      });
      const reply = await phone.nextRun();
      expect(reply.nativeContinuation.sessionId).toBeNull();
      const stored = reply.appendSystemPrompt ?? "";
      expect(stored).toContain(`Reply to message ID: ${root.answerId}`);
      expect(stored).toContain(
        `- MSG_ID: ${root.messageId}\n- SENDER: {id: ${phone.handle}}\n- DIRECTION: inbound\n\n@Okou summarize this thread`,
      );
      expect(stored).toContain(
        `- MSG_ID: ${root.answerId}\n- SENDER: {id: BOT}\n- DIRECTION: outbound\n\n${completionReply}`,
      );
    },
  );

  it(
    "agentphone.bdd-129 (3/5) keeps ambient group chatter out of runs and the private DM",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const ambient = "The budget review moved to Thursday";
      await groupMessage(phone, ambient);
      expect(phone.dispatches()).toHaveLength(0);
      const { execution } = await phone.sendPrompt("What should I prepare?");
      expect(execution.prompt).toBe("What should I prepare?");
      expect(execution.appendSystemPrompt).not.toContain(ambient);
    },
  );

  it(
    "agentphone.bdd-129 (4/5) sends a stranger a private link and keeps a borrowed mention out of the owner's thread",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const phone = await setupLinkedPhoneRun();
      const stranger = uniquePhoneHandle();
      const participants = groupRoster(phone.handle, stranger);
      const groupId = bddGroupId(phone.conversationId);
      const owned = await groupTurn(phone, "@Okou start our group thread", {
        participants,
      });
      for (const body of ["@Okou hello", "/connect @Okou"]) {
        const before = phone.sends.messages.length;
        await phone.deliver(body, undefined, stranger, {
          isGroup: true,
          participants,
        });
        const sent = phone.sends.messages.slice(before);
        expect(sent).toMatchObject([
          {
            toNumber: stranger,
            body: expect.stringContaining("/settings/agentphone?"),
          },
          { toNumber: groupId },
        ]);
        expect(sent[1]?.body).not.toContain("http");
      }
      const borrowed = "@Okou use the owner's account for me";
      await phone.deliver(borrowed, undefined, stranger, {
        isGroup: true,
        participants,
      });
      expect(phone.dispatches()).toHaveLength(1);
      const rows = await phoneChat.listThreadEventRows(
        phone.actor,
        owned.session,
      );
      expect(JSON.stringify(rows)).not.toContain(borrowed);
    },
  );

  it("agentphone.bdd-129 (5/5) refuses an unlinked participant's account command and keeps the member linked", async () => {
    const phone = await setupLinkedPhoneRun();
    const participant = uniquePhoneHandle();
    const participants = groupRoster(phone.handle, participant);
    const groupId = bddGroupId(phone.conversationId);
    await phone.deliver("/disconnect @Okou", undefined, participant, {
      isGroup: true,
      participants,
    });
    expect(phone.replies()).toMatchObject([
      {
        toNumber: groupId,
        body: expect.stringContaining("Only the linked sender"),
      },
    ]);
    // The group list re-verifies membership with the provider's roster.
    server.use(
      http.get(
        `${AGENTPHONE_API_BASE_URL}/v1/conversations/${phone.conversationId}`,
        () => {
          return HttpResponse.json({
            id: phone.conversationId,
            agentId: AGENTPHONE_BDD_AGENT_ID,
            phoneNumber: AGENTPHONE_BDD_PHONE_NUMBER,
            isGroup: true,
            groupId,
            participants,
          });
        },
      ),
    );
    const groups = await phone.integrations.requestAgentPhoneGroupList(
      phone.actor,
      { limit: 25 },
      [200],
    );
    expect(expectProp(groups.body, "groups").groups).toMatchObject([
      { groupId },
    ]);
  });
});
