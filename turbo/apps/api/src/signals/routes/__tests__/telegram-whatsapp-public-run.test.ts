import { randomInt, randomUUID } from "node:crypto";

import { integrationsTelegramMessageContract } from "@okouai/api-contracts/contracts/integrations";
import {
  integrationsTelegramContract,
  OFFICIAL_TELEGRAM_BOT_ID,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { integrationsWhatsappContract } from "@okouai/api-contracts/contracts/integrations-whatsapp";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { integrationsTelegramRoutes } from "../integrations-telegram";
import { integrationsTelegramLinkRoutes } from "../integrations-telegram-link";
import { integrationsTelegramMessageRoutes } from "../integrations-telegram-message";
import { integrationsWhatsappRoutes } from "../integrations-whatsapp";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  AGENTPHONE_BDD_PHONE_NUMBER,
  createAgentPhoneBddApi,
  uniquePhoneHandle,
} from "./helpers/api-bdd-agentphone";
import { createAuthOrgBddApi } from "./helpers/api-bdd-auth-org";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createBddIntegrationApi,
  telegramLoginAuth,
} from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { mockClerkUsers } from "./helpers/clerk-users";
import {
  deleteFeatureSwitchesForUser,
  updateFeatureSwitchesForUser,
} from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const chatFiles = createChatFilesBddApi(context);
const integrations = createBddIntegrationApi(context);
const agentPhone = createAgentPhoneBddApi(context);

const SESSION = Object.freeze({ authorization: "Bearer clerk-session" });
const AGENTPHONE_API = "https://api.agentphone.test";

const telegramApp = setupApp({
  context,
  routes: [
    ...integrationsTelegramRoutes,
    ...integrationsTelegramLinkRoutes,
    ...integrationsTelegramMessageRoutes,
  ],
});
const telegramClient = telegramApp(integrationsTelegramContract);
const telegramMessageClient = telegramApp(integrationsTelegramMessageContract);
const whatsappClient = setupApp({
  context,
  routes: integrationsWhatsappRoutes,
})(integrationsWhatsappContract);

function signIn(actor: ApiTestUser, firstName = "WhatsApp", lastName = "Test") {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const emailId = `email_${actor.userId}`;
  mockClerkUsers(context, [
    {
      id: actor.userId,
      emailAddresses: [{ id: emailId, emailAddress: actor.email }],
      primaryEmailAddressId: emailId,
      firstName,
      lastName,
    },
  ]);
  return SESSION;
}

interface WhatsappProviderSend {
  readonly channel: string | undefined;
  readonly toNumber: string | undefined;
  readonly body: string | undefined;
  readonly template: unknown;
}

function installWhatsappProvider(
  options: {
    readonly rejectAfterConnect?: {
      readonly status: number;
      readonly body: Readonly<Record<string, unknown>>;
    };
    readonly messageIds?: readonly string[];
  } = {},
) {
  integrations.configureAgentPhoneProvider();
  integrations.configureAgentPhoneWebhook();
  const sends: WhatsappProviderSend[] = [];
  let rejectEnabled = false;
  let idIndex = 0;

  server.use(
    http.get(`${AGENTPHONE_API}/v1/numbers`, () => {
      return HttpResponse.json({
        data: [
          {
            phoneNumber: AGENTPHONE_BDD_PHONE_NUMBER,
            whatsappEnabled: true,
          },
        ],
        hasMore: false,
      });
    }),
    http.post(`${AGENTPHONE_API}/v1/messages`, async ({ request }) => {
      const raw: unknown = await request.json();
      const record =
        typeof raw === "object" && raw !== null
          ? (raw as Record<string, unknown>)
          : {};
      sends.push({
        channel:
          typeof record.channel === "string" ? record.channel : undefined,
        toNumber:
          typeof record.to_number === "string" ? record.to_number : undefined,
        body: typeof record.body === "string" ? record.body : undefined,
        template: record.template,
      });
      if (rejectEnabled && options.rejectAfterConnect) {
        return HttpResponse.json(options.rejectAfterConnect.body, {
          status: options.rejectAfterConnect.status,
        });
      }
      const nextId = options.messageIds?.[idIndex] ?? `apmsg_${randomUUID()}`;
      idIndex += 1;
      return HttpResponse.json({
        id: nextId,
        status: "sent",
      });
    }),
    http.post(`${AGENTPHONE_API}/v1/conversations/:id/typing`, () => {
      return HttpResponse.json({ status: "typing indicator sent" });
    }),
  );

  return {
    sends,
    enableReject() {
      rejectEnabled = true;
    },
    resetIds() {
      idIndex = 0;
    },
  };
}

function extractWhatsappConnectProof(sends: readonly WhatsappProviderSend[]) {
  const link = [...sends]
    .reverse()
    .map((send) => {
      const text = send.body ?? "";
      const start = text.indexOf("http");
      if (start === -1) {
        return undefined;
      }
      const token = text.slice(start).split(/\s/u)[0];
      return token?.includes("/settings/whatsapp?") ? token : undefined;
    })
    .find((candidate): candidate is string => {
      return candidate !== undefined;
    });
  if (!link) {
    throw new Error("Expected WhatsApp connect link");
  }
  const params = new URL(link).searchParams;
  return {
    phoneHandle: params.get("handle") ?? "",
    agentphoneAgentId: params.get("agent") ?? "",
    timestamp: Number(params.get("ts")),
    signature: params.get("sig") ?? "",
    channel: params.get("channel") ?? undefined,
  };
}

describe("Telegram and WhatsApp public runs", () => {
  it(
    "integrations-telegram-message-002 returns 401 when the token has no active organization membership",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const member = bdd.user({ orgRole: "org:member" });
      const admin = bdd.user({ orgId: member.orgId, orgRole: "org:admin" });
      bdd.acceptStorageWrites();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-issued-credential-key");
      await Promise.all([
        runs.configureRunnerGroup(),
        runs.grantProEntitlement(admin),
      ]);
      await bdd.completeOnboarding(member);
      const ownedRun = publicRunOwner(context, member);
      const token = await ownedRun.run(async () => {
        const sent = await chatFiles.sendAndLaunch(member, {
          model: null,
          prompt: "Use my Telegram integration",
        });
        const execution = await ownedRun.executionInput(sent.runId);
        return okouTokenFromExecution(execution);
      });
      await ownedRun.cleanup();
      const auth = createAuthOrgBddApi(context);
      auth.mockClerkOrg(admin, {
        members: [{ actor: admin }, { actor: member }],
        createdBy: admin.userId,
      });
      await auth.removeMember(admin, { email: member.email });

      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue(
        { data: [] },
      );

      const response = await accept(
        telegramMessageClient.sendMessage({
          headers: { authorization: `Bearer ${token}` },
          body: {
            botId: "tg-bot",
            chatId: "-100",
            text: "hi",
          },
        }),
        [401],
      );

      expect(response.body).toStrictEqual({
        error: { message: "Not authenticated", code: "UNAUTHORIZED" },
      });
    },
  );

  it(
    "integrations-telegram-post-009 rebuilds queued Telegram launch material from context",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const botToken = `987654:${randomUUID()}`;
      const webhookSecret = randomUUID();
      mockEnv("TELEGRAM_OFFICIAL_BOT_TOKEN", botToken);
      mockEnv("TELEGRAM_OFFICIAL_BOT_USERNAME", "official_okou_bot");
      mockEnv("TELEGRAM_OFFICIAL_WEBHOOK_SECRET", webhookSecret);
      server.use(
        http.post("https://api.telegram.org/:bot/sendMessage", () => {
          return HttpResponse.json({
            ok: true,
            result: {
              message_id: randomInt(1000, 9999),
              date: Math.floor(now() / 1000),
              chat: { id: 1, type: "private" },
              text: "ok",
            },
          });
        }),
        http.post("https://api.telegram.org/:bot/sendChatAction", () => {
          return HttpResponse.json({ ok: true, result: true });
        }),
      );

      const owner = await publicChatActor(context);
      const telegramUserId = randomInt(1_000_000_000, 2_000_000_000);
      const chatId = telegramUserId;
      await accept(
        telegramClient.link({
          headers: signIn(owner.actor),
          body: {
            telegramBotId: OFFICIAL_TELEGRAM_BOT_ID,
            telegramAuth: telegramLoginAuth(
              env("TELEGRAM_OFFICIAL_BOT_TOKEN") ?? botToken,
              {
                id: telegramUserId,
                first_name: "Telegram",
                username: "tg_queue_user",
              },
            ),
          },
        }),
        [200],
      );

      const postDm = async (messageId: number, text: string) => {
        await accept(
          telegramClient.webhook({
            params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
            body: {
              update_id: randomInt(1, 1_000_000_000),
              message: {
                message_id: messageId,
                date: Math.floor(now() / 1000),
                chat: { id: chatId, type: "private" },
                from: {
                  id: telegramUserId,
                  is_bot: false,
                  first_name: "Telegram",
                },
                text,
              },
            },
            extraHeaders: {
              "x-telegram-bot-api-secret-token": webhookSecret,
            },
          }),
          [200],
        );
      };

      const firstExec = await owner.run(async () => {
        await postDm(2201, "hold the Telegram queue");
        const received = await runs.nextReceivedExecution(owner.runnerGroup);
        owner.rememberExecution(received.runId, received.sandboxToken);
        return received;
      });
      const threadId = executionEnvironment(firstExec).OKOU_CHAT_THREAD_ID;
      if (!threadId) {
        throw new Error("Expected Telegram chat thread ID");
      }

      const queuedText = "follow-up Telegram prompt for queue rebuild";
      await postDm(2202, queuedText);
      await flushWaitUntilForTest();

      const eventsWhileQueued = await readProjectedChatEvents(context, {
        threadId,
        headers: signIn(owner.actor),
      });
      expect(
        eventsWhileQueued.some((event) => {
          return (
            event.eventType === "input.prompt" &&
            event.runId === undefined &&
            JSON.stringify(event).includes(queuedText)
          );
        }),
      ).toBeTruthy();

      const firstSandboxHeaders = {
        authorization: `Bearer ${firstExec.sandboxToken}`,
      };
      await callbacks.requestAgentComplete(
        {
          runId: firstExec.runId,
          exitCode: 0,
          completion: {
            cliAgentType: "claude-code",
            cliAgentSessionId: `tg-q-${firstExec.runId}`,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        firstSandboxHeaders,
        [200],
      );
      const secondExec = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(secondExec.runId, secondExec.sandboxToken);

      expect(secondExec.prompt).toBe(queuedText);
      const sys = secondExec.appendSystemPrompt ?? "";
      expect(sys).toContain("987654");
      expect(sys).toContain("@official_okou_bot");
      expect(sys).toContain(String(chatId));
      expect(sys).toContain("private");
      expect(sys).toContain("2202");
      expect(sys).toContain("direct-message:main");
      expect(sys).toContain("hold the Telegram queue");
    },
  );

  it(
    "whatsapp-023 handles task-completion sends without duplicating uncertain or accepted messages (open)",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("APP_URL", "https://app.okou.ai");
      const provider = installWhatsappProvider({
        messageIds: ["normal-part-1", "normal-part-2"],
      });
      const phone = uniquePhoneHandle();
      const orgId = `org_wa_${randomUUID()}`;
      const actor = { ...bdd.user({ orgId }), orgId };
      const owner = await publicChatActor(context, {
        actor,
        beforeWorkspaceCleanup: async () => {
          await deleteFeatureSwitchesForUser(context, actor);
        },
      });
      await updateFeatureSwitchesForUser(context, actor, {
        [FeatureSwitchKey.WhatsappIntegration]: true,
      });

      await agentPhone.postAgentPhoneInboundMessage({
        channel: "whatsapp",
        from: phone,
        body: "/connect",
      });
      const proof = extractWhatsappConnectProof(provider.sends);
      await accept(
        whatsappClient.connectWhatsapp({
          headers: signIn(owner.actor, "WhatsApp", "Test"),
          body: proof,
        }),
        [200],
      );

      const thread = await chatFiles.createThread(owner.actor, {
        title: "Meeting plan",
      });
      const execution = await owner.run(async () => {
        const created = await runs.createThreadRun(owner.actor, {
          threadId: thread.id,
          prompt: "Prepare the completed report",
        });
        const received = await runs.executionInput(created.runId);
        owner.rememberExecution(received.runId, received.sandboxToken);
        return received;
      });
      const token = okouTokenFromExecution(execution);

      provider.sends.length = 0;
      provider.resetIds();
      const reportText = "Your completed report. ".repeat(300);

      const emailId = `email_${owner.actor.userId}`;
      mockClerkUsers(context, [
        {
          id: owner.actor.userId,
          emailAddresses: [{ id: emailId, emailAddress: owner.actor.email }],
          primaryEmailAddressId: emailId,
          firstName: "WhatsApp",
          lastName: "Test",
        },
      ]);
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: false,
      });
      const sent = await accept(
        whatsappClient.sendMessage({
          headers: { authorization: `Bearer ${token}` },
          body: {
            text: reportText,
            taskCompleted: true,
          },
        }),
        [200],
      );

      expect(sent.body).toStrictEqual({
        channel: "whatsapp",
        toNumber: phone,
        messages: [{ id: "normal-part-1" }, { id: "normal-part-2" }],
      });
      expect(provider.sends).toHaveLength(2);
      const joinedBody = provider.sends
        .map((entry) => {
          return entry.body ?? "";
        })
        .join("");
      expect(joinedBody).toBe(`${reportText}\n\nTriggered by WhatsApp Test`);
    },
  );

  it(
    "whatsapp-032 does not describe a failed run as a completed task when the window is closed",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("APP_URL", "https://app.okou.ai");
      const provider = installWhatsappProvider({
        rejectAfterConnect: {
          status: 422,
          body: { error: "(#131047) Re-engagement message" },
        },
      });
      const phone = uniquePhoneHandle();
      const orgId = `org_wa_${randomUUID()}`;
      const actor = { ...bdd.user({ orgId }), orgId };
      const owner = await publicChatActor(context, {
        actor,
        beforeWorkspaceCleanup: async () => {
          await deleteFeatureSwitchesForUser(context, actor);
        },
      });
      await updateFeatureSwitchesForUser(context, actor, {
        [FeatureSwitchKey.WhatsappIntegration]: true,
      });

      await agentPhone.postAgentPhoneInboundMessage({
        channel: "whatsapp",
        from: phone,
        body: "/connect",
      });
      const proof = extractWhatsappConnectProof(provider.sends);
      await accept(
        whatsappClient.connectWhatsapp({
          headers: signIn(owner.actor, "WhatsApp", "Test"),
          body: proof,
        }),
        [200],
      );

      const execution = await owner.run(async () => {
        await agentPhone.postAgentPhoneInboundMessage({
          channel: "whatsapp",
          from: phone,
          body: "Prepare the meeting plan",
        });
        await flushWaitUntilForTest();
        const received = await runs.nextReceivedExecution(owner.runnerGroup);
        owner.rememberExecution(received.runId, received.sandboxToken);
        return received;
      });

      provider.sends.length = 0;
      provider.enableReject();

      await callbacks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 1,
          error: "Could not prepare the meeting plan",
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();

      const phoneSends = provider.sends.filter((entry) => {
        return entry.channel === "whatsapp" && entry.toNumber === phone;
      });
      expect(phoneSends).toHaveLength(1);
      expect(phoneSends[0]?.template).toBeUndefined();
    },
  );
});
