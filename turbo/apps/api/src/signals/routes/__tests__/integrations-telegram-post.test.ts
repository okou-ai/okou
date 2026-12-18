import { createHash, createHmac, randomInt, randomUUID } from "node:crypto";

import {
  integrationsTelegramContract,
  OFFICIAL_TELEGRAM_BOT_ID,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { createStore } from "ccstate";
import { HttpResponse, http } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { array, number, object, optional, string, union } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockEnv, mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { settleIncludingAbort } from "../../utils";
import { integrationsTelegramRoutes } from "../integrations-telegram";
import { integrationsTelegramLinkRoutes } from "../integrations-telegram-link";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  createChatEventsFixture,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import {
  captureIntegrationInputUploads,
  expectIntegrationInputPreview,
} from "./helpers/integration-input-assets";
import { seedOrgMembership$ } from "./helpers/org-membership";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const memberships = createStore();

const SESSION = Object.freeze({ authorization: "Bearer clerk-session" });
const APP_URL = "https://app.okou.ai";
const CLOCK_2026_10_15_12_00_00Z_MS = 1_792_065_600_000;
const CLOCK_2026_10_15_12_00_00Z_SECONDS = 1_792_065_600;

const inlineButtonSchema = object({
  text: string(),
  url: optional(string()),
});

const sentMessageSchema = object({
  chat_id: union([string(), number()]),
  text: string(),
  reply_parameters: optional(object({ message_id: number() })),
  reply_markup: optional(
    object({
      inline_keyboard: array(array(inlineButtonSchema)),
    }),
  ),
});

interface SentTelegramMessage {
  readonly chatId: string;
  readonly text: string;
  readonly replyToMessageId: number | undefined;
  readonly buttons: readonly {
    readonly text: string;
    readonly url: string | undefined;
  }[];
}

function configureOfficialBot(botNumericId = 9_876_543_210): void {
  mockEnv("TELEGRAM_OFFICIAL_BOT_TOKEN", `${botNumericId}:${randomUUID()}`);
  mockEnv("TELEGRAM_OFFICIAL_BOT_USERNAME", "official_okou_bot");
  mockEnv("TELEGRAM_OFFICIAL_WEBHOOK_SECRET", randomUUID());
}

function configuredWebhookSecret(): string {
  const secret = env("TELEGRAM_OFFICIAL_WEBHOOK_SECRET");
  if (!secret) {
    throw new Error("Expected TELEGRAM_OFFICIAL_WEBHOOK_SECRET to be set");
  }
  return secret;
}

function serveTelegramSendMessage(): SentTelegramMessage[] {
  const sent: SentTelegramMessage[] = [];
  server.use(
    http.post(
      "https://api.telegram.org/:bot/sendMessage",
      async ({ request }) => {
        const parsed = sentMessageSchema.parse(await request.json());
        const buttons = (parsed.reply_markup?.inline_keyboard ?? [])
          .flat()
          .map((button) => {
            return { text: button.text, url: button.url };
          });
        sent.push({
          chatId: String(parsed.chat_id),
          text: parsed.text,
          replyToMessageId: parsed.reply_parameters?.message_id,
          buttons,
        });
        return HttpResponse.json({
          ok: true,
          result: {
            message_id: sent.length,
            date: Math.floor(now() / 1000),
            chat: { id: Number(parsed.chat_id), type: "private" },
            text: parsed.text,
          },
        });
      },
    ),
  );
  return sent;
}

function telegramClient() {
  return setupApp({ context, routes: integrationsTelegramRoutes })(
    integrationsTelegramContract,
  );
}

function linkClient() {
  return setupApp({ context, routes: integrationsTelegramLinkRoutes })(
    integrationsTelegramContract,
  );
}

async function onboardedMember() {
  const member = {
    userId: `user_tg_${randomUUID()}`,
    orgId: `org_tg_${randomUUID()}`,
  };
  await memberships.set(
    seedOrgMembership$,
    { orgId: member.orgId, userId: member.userId, role: "member" },
    context.signal,
  );
  return member;
}

function signIn(member: { readonly userId: string; readonly orgId: string }) {
  createRouteMocks(context).clerk.session(
    member.userId,
    member.orgId,
    "org:member",
  );
  return SESSION;
}

function uniqueTelegramUserId(): number {
  return randomInt(1_000_000_000, 2_000_000_000);
}

describe("POST /api/telegram/webhook/:telegramBotId", () => {
  it("integrations-telegram-post-006 validates the webhook secret", async () => {
    configureOfficialBot();
    await onboardedMember();

    const response = await accept(
      telegramClient().webhook({
        params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
        body: {},
        extraHeaders: {
          "x-telegram-bot-api-secret-token": "wrong-secret",
        },
      }),
      [401],
    );

    expect(response.body).toBe("Unauthorized");
  });

  it("integrations-telegram-post-004 keeps group Connect private with bot username official_okou_bot", async () => {
    configureOfficialBot();
    const sent = serveTelegramSendMessage();
    const senderId = uniqueTelegramUserId();

    await accept(
      telegramClient().webhook({
        params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
        body: {
          update_id: randomInt(1, 1_000_000_000),
          message: {
            message_id: 197,
            date: Math.floor(now() / 1000),
            chat: { id: -40_197, type: "supergroup", title: "Ops Group" },
            from: { id: senderId, is_bot: false, first_name: "Alice" },
            text: "/connect",
            entities: [{ type: "bot_command", offset: 0, length: 8 }],
          },
        },
        extraHeaders: {
          "x-telegram-bot-api-secret-token": configuredWebhookSecret(),
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();

    expect(sent).toHaveLength(1);
    const [reply] = sent;
    if (!reply) {
      throw new Error("Expected one Telegram group connect message");
    }
    expect(reply.chatId).toBe("-40197");
    expect(reply.replyToMessageId).toBe(197);
    expect(reply.text).not.toContain("https://app.");
    expect(reply.buttons).toStrictEqual([
      {
        text: "Connect",
        url: "https://t.me/official_okou_bot?start=connect",
      },
    ]);
  });

  it("integrations-telegram-post-033 does not prompt unlinked official group replies to another bot but prompts replies to the official bot", async () => {
    configureOfficialBot(987_654);
    const sent = serveTelegramSendMessage();
    const senderId = uniqueTelegramUserId();
    const groupId = -10_099_121;

    await accept(
      telegramClient().webhook({
        params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
        body: {
          update_id: randomInt(1, 1_000_000_000),
          message: {
            message_id: 1211,
            date: Math.floor(now() / 1000),
            chat: { id: groupId, type: "supergroup", title: "Release Group" },
            from: { id: senderId, is_bot: false, first_name: "Bob" },
            text: "replying to another bot",
            reply_to_message: {
              message_id: 1200,
              date: Math.floor(now() / 1000) - 10,
              chat: { id: groupId, type: "supergroup", title: "Release Group" },
              from: {
                id: 555_123,
                is_bot: true,
                username: "other_bot",
                first_name: "Other",
              },
              text: "hello from another bot",
            },
          },
        },
        extraHeaders: {
          "x-telegram-bot-api-secret-token": configuredWebhookSecret(),
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(sent).toHaveLength(0);

    mockEnv("APP_URL", APP_URL);
    await accept(
      telegramClient().webhook({
        params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
        body: {
          update_id: randomInt(1, 1_000_000_000),
          message: {
            message_id: 1212,
            date: Math.floor(now() / 1000),
            chat: { id: groupId, type: "supergroup", title: "Release Group" },
            from: { id: senderId, is_bot: false, first_name: "Bob" },
            text: "replying to the official bot",
            reply_to_message: {
              message_id: 1201,
              date: Math.floor(now() / 1000) - 5,
              chat: { id: groupId, type: "supergroup", title: "Release Group" },
              from: {
                id: 987_654,
                is_bot: true,
                username: "provider_renamed_bot",
                first_name: "Provider Renamed",
              },
              text: "official bot message",
            },
          },
        },
        extraHeaders: {
          "x-telegram-bot-api-secret-token": configuredWebhookSecret(),
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();

    expect(sent).toHaveLength(1);
    const [reply] = sent;
    if (!reply) {
      throw new Error("Expected one Telegram prompt reply");
    }
    expect(reply.text).toContain("connect your account");
    expect(reply.text).toContain("Okou");
    expect(reply.replyToMessageId).toBe(1212);
    expect(reply.buttons).toStrictEqual([
      {
        text: "Connect",
        url: "https://t.me/official_okou_bot?start=connect",
      },
    ]);
  });

  it("integrations-telegram-post-001 binds the canonical private Connect link with normalized username and display name", async () => {
    configureOfficialBot();
    mockEnv("APP_URL", APP_URL);
    mockNow(CLOCK_2026_10_15_12_00_00Z_MS);
    const sent = serveTelegramSendMessage();
    const member = await onboardedMember();
    const senderId = uniqueTelegramUserId();

    await accept(
      telegramClient().webhook({
        params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
        body: {
          update_id: randomInt(1, 1_000_000_000),
          message: {
            message_id: 101,
            date: CLOCK_2026_10_15_12_00_00Z_SECONDS,
            chat: { id: senderId, type: "private" },
            from: {
              id: senderId,
              is_bot: false,
              username: "  @alice_connect  ",
              first_name: "  Alice   &  ",
              last_name: "  王  ",
            },
            text: "/connect",
            entities: [{ type: "bot_command", offset: 0, length: 8 }],
          },
        },
        extraHeaders: {
          "x-telegram-bot-api-secret-token": configuredWebhookSecret(),
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();

    expect(sent).toHaveLength(1);
    const [connectMessage] = sent;
    if (!connectMessage) {
      throw new Error("Expected one private Telegram Connect message");
    }
    expect(connectMessage.chatId).toBe(String(senderId));
    expect(connectMessage.buttons).toHaveLength(1);
    const [connectButton] = connectMessage.buttons;
    if (!connectButton?.url) {
      throw new Error("Expected a Connect button with URL");
    }
    expect(connectButton.text).toBe("Connect");

    const connectUrl = new URL(connectButton.url);
    expect(connectUrl.origin).toBe(APP_URL);
    expect(connectUrl.pathname).toBe("/settings/telegram");
    expect([...connectUrl.searchParams.keys()].sort()).toStrictEqual([
      "bot",
      "sig",
      "tgDisplayName",
      "tgUser",
      "tgUserName",
      "ts",
    ]);
    expect(connectUrl.searchParams.get("bot")).toBe(OFFICIAL_TELEGRAM_BOT_ID);
    expect(connectUrl.searchParams.get("tgUser")).toBe(String(senderId));
    expect(connectUrl.searchParams.get("ts")).toBe(
      String(CLOCK_2026_10_15_12_00_00Z_SECONDS),
    );
    const sig = connectUrl.searchParams.get("sig") ?? "";
    expect(sig).toMatch(/^[0-9a-f]{64}$/u);
    expect(connectUrl.searchParams.get("tgUserName")).toBe("alice_connect");
    expect(connectUrl.searchParams.get("tgDisplayName")).toBe("Alice & 王");

    const beforeList = await accept(
      telegramClient().list({ headers: signIn(member) }),
      [200],
    );
    const beforeOfficial = beforeList.body.bots.find((bot) => {
      return bot.id === OFFICIAL_TELEGRAM_BOT_ID;
    });
    expect(beforeOfficial).toMatchObject({
      isConnected: false,
      connectedUser: null,
    });

    const linked = await accept(
      linkClient().link({
        headers: signIn(member),
        body: {
          telegramBotId: connectUrl.searchParams.get("bot") ?? "",
          connectSignature: {
            telegramUserId: connectUrl.searchParams.get("tgUser") ?? "",
            timestamp: Number(connectUrl.searchParams.get("ts")),
            signature: sig,
            telegramUsername:
              connectUrl.searchParams.get("tgUserName") ?? undefined,
            telegramDisplayName:
              connectUrl.searchParams.get("tgDisplayName") ?? undefined,
          },
        },
      }),
      [200],
    );
    await flushWaitUntilForTest();
    expect(linked.body).toStrictEqual({
      telegramUserId: String(senderId),
      botUsername: "official_okou_bot",
    });

    const status = await accept(
      telegramClient().getLinkStatus({
        headers: signIn(member),
        query: { botId: OFFICIAL_TELEGRAM_BOT_ID },
      }),
      [200],
    );
    expect(status.body).toStrictEqual({
      linked: true,
      telegramUserId: String(senderId),
      botUsername: "official_okou_bot",
    });

    const afterList = await accept(
      telegramClient().list({ headers: signIn(member) }),
      [200],
    );
    const afterOfficial = afterList.body.bots.find((bot) => {
      return bot.id === OFFICIAL_TELEGRAM_BOT_ID;
    });
    expect(afterOfficial).toMatchObject({
      isConnected: true,
      connectedUser: {
        telegramUserId: String(senderId),
        telegramUsername: "alice_connect",
        telegramDisplayName: "Alice & 王",
      },
      official: {
        configured: true,
        linkedTelegramUserId: String(senderId),
      },
    });
  });
});

const OFFICIAL_RUN_BOT_NUMERIC_ID = 987_654;

const sentRunTelegramMessageSchema = object({
  chat_id: union([string(), number()]),
  text: string(),
  reply_parameters: optional(object({ message_id: number() })),
  message_thread_id: optional(number()),
});

interface SentRunTelegramMessage {
  readonly messageId: number;
  readonly chatId: string;
  readonly text: string;
  readonly replyToMessageId: number | undefined;
  readonly messageThreadId: number | undefined;
}

function serveTelegramRunBotApi(nextMessageIdStart = 700) {
  let nextMessageId = nextMessageIdStart;
  const sent: SentRunTelegramMessage[] = [];
  server.use(
    http.post("https://api.telegram.org/:bot/sendChatAction", () => {
      return HttpResponse.json({ ok: true, result: true });
    }),
    http.post(
      "https://api.telegram.org/:bot/sendMessage",
      async ({ request }) => {
        const parsed = sentRunTelegramMessageSchema.parse(await request.json());
        const messageId = nextMessageId;
        nextMessageId += 1;
        sent.push({
          messageId,
          chatId: String(parsed.chat_id),
          text: parsed.text,
          replyToMessageId: parsed.reply_parameters?.message_id,
          messageThreadId: parsed.message_thread_id,
        });
        return HttpResponse.json({
          ok: true,
          result: {
            message_id: messageId,
            date: Math.floor(now() / 1000),
            chat: { id: Number(parsed.chat_id), type: "private" },
            text: parsed.text,
          },
        });
      },
    ),
  );
  return {
    sent,
    reset(startAt = nextMessageIdStart): void {
      sent.length = 0;
      nextMessageId = startAt;
    },
  };
}

function threadIdFromExecution(execution: RunnerExecutionInput): string {
  const prefix = "thread:";
  if (!execution.reuseKey?.startsWith(prefix)) {
    throw new Error(
      `Expected thread reuseKey, got ${String(execution.reuseKey)}`,
    );
  }
  return execution.reuseKey.slice(prefix.length);
}

async function linkOfficialTelegramForActor(
  actor: ApiTestUser,
  telegramUserId: number,
): Promise<void> {
  const botToken = env("TELEGRAM_OFFICIAL_BOT_TOKEN");
  if (!botToken) {
    throw new Error("Expected TELEGRAM_OFFICIAL_BOT_TOKEN to be set");
  }
  const fields = {
    auth_date: Math.floor(now() / 1000),
    first_name: "Member",
    id: telegramUserId,
  };
  const checked = Object.entries(fields)
    .sort(([left], [right]) => {
      return left.localeCompare(right);
    })
    .map(([key, value]) => {
      return `${key}=${value}`;
    })
    .join("\n");
  const key = createHash("sha256").update(botToken).digest();
  const hash = createHmac("sha256", key).update(checked).digest("hex");
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  await accept(
    linkClient().link({
      headers: SESSION,
      body: {
        telegramBotId: OFFICIAL_TELEGRAM_BOT_ID,
        telegramAuth: { ...fields, hash },
      },
    }),
    [200],
  );
  await flushWaitUntilForTest();
}

async function postOfficialTelegramWebhook(
  body: Record<string, unknown>,
  baseUrl?: string,
): Promise<void> {
  const client = setupApp({
    context,
    routes: integrationsTelegramRoutes,
    ...(baseUrl === undefined ? {} : { baseUrl }),
  })(integrationsTelegramContract);
  await accept(
    client.webhook({
      params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
      body,
      extraHeaders: {
        "x-telegram-bot-api-secret-token": configuredWebhookSecret(),
      },
    }),
    [200],
  );
  await flushWaitUntilForTest();
}

function telegramMentionEntities(text: string) {
  const mention = "@official_okou_bot";
  const offset = text.indexOf(mention);
  if (offset === -1) {
    throw new Error(`Expected ${mention} in text`);
  }
  return [{ type: "mention", offset, length: mention.length }];
}

function privateTelegramMessage(args: {
  readonly senderId: number;
  readonly messageId: number;
  readonly text?: string;
  readonly caption?: string;
  readonly chatId?: number;
  readonly username?: string;
  readonly firstName?: string;
  readonly languageCode?: string;
  readonly replyToMessage?: Record<string, unknown>;
  readonly photo?: readonly Record<string, unknown>[];
  readonly document?: Record<string, unknown>;
}): Record<string, unknown> {
  return {
    update_id: randomInt(1, 1_000_000_000),
    message: {
      message_id: args.messageId,
      date: Math.floor(now() / 1000),
      chat: { id: args.chatId ?? args.senderId, type: "private" },
      from: {
        id: args.senderId,
        is_bot: false,
        first_name: args.firstName ?? "Member",
        ...(args.username === undefined ? {} : { username: args.username }),
        ...(args.languageCode === undefined
          ? {}
          : { language_code: args.languageCode }),
      },
      ...(args.text === undefined ? {} : { text: args.text }),
      ...(args.caption === undefined ? {} : { caption: args.caption }),
      ...(args.replyToMessage === undefined
        ? {}
        : { reply_to_message: args.replyToMessage }),
      ...(args.photo === undefined ? {} : { photo: args.photo }),
      ...(args.document === undefined ? {} : { document: args.document }),
    },
  };
}

function groupTelegramMessage(args: {
  readonly senderId: number;
  readonly chatId: number;
  readonly messageId: number;
  readonly text: string;
  readonly messageThreadId?: number;
  readonly username?: string;
  readonly mention?: boolean;
  readonly replyToMessage?: Record<string, unknown>;
}): Record<string, unknown> {
  return {
    update_id: randomInt(1, 1_000_000_000),
    message: {
      message_id: args.messageId,
      ...(args.messageThreadId === undefined
        ? {}
        : { message_thread_id: args.messageThreadId }),
      date: Math.floor(now() / 1000),
      chat: { id: args.chatId, type: "supergroup", title: "Ops Group" },
      from: {
        id: args.senderId,
        is_bot: false,
        first_name: "Alice",
        ...(args.username === undefined ? {} : { username: args.username }),
      },
      text: args.text,
      ...(args.mention ? { entities: telegramMentionEntities(args.text) } : {}),
      ...(args.replyToMessage === undefined
        ? {}
        : { reply_to_message: args.replyToMessage }),
    },
  };
}

describe("POST /api/telegram/webhook/:telegramBotId runs", () => {
  const runsApi = createRunsApi(context);
  const webhooksApi = createWebhookCallbackApi(context);
  const chatApi = createChatFilesBddApi(context);

  async function setupLinkedTelegramRunActor(
    nextMessageIdStart = 700,
    options: { readonly skipPersonalModel?: boolean } = {},
  ) {
    configureOfficialBot(OFFICIAL_RUN_BOT_NUMERIC_ID);
    const botApi = serveTelegramRunBotApi(nextMessageIdStart);
    const fixture = createChatEventsFixture(context);
    const actor = fixture.bdd.user();
    if (!actor.orgId) {
      throw new Error("Expected entitled Telegram actor to have an orgId");
    }
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    mockOptionalEnv("OPENROUTER_API_KEY", undefined);
    fixture.chatCallbacks.disableVapid();
    const [runnerGroup] = await Promise.all([
      fixture.api.configureRunnerGroup(),
      fixture.api.grantProEntitlement(actor),
    ]);
    const senderId = uniqueTelegramUserId();
    await Promise.all([
      linkOfficialTelegramForActor(actor, senderId),
      ...(options.skipPersonalModel
        ? []
        : [
            fixture.api.ensurePersonalSubscriptionModel(actor, {
              model: "claude-fable-5-1",
            }),
          ]),
    ]);
    botApi.reset(nextMessageIdStart);

    const activeRuns = new Map<string, RunnerExecutionInput>();
    onTestFinished(async () => {
      for (const execution of activeRuns.values()) {
        await settleIncludingAbort(async () => {
          await runsApi.requestCancelRun(actor, execution.runId, [200, 404]);
          await webhooksApi.requestAgentComplete(
            {
              runId: execution.runId,
              exitCode: 1,
              error: "Run cancelled",
            },
            { authorization: `Bearer ${execution.sandboxToken}` },
            [200],
          );
          await flushWaitUntilForTest();
        });
      }
      activeRuns.clear();
    });

    async function nextExecution(): Promise<RunnerExecutionInput> {
      const execution = await runsApi.nextReceivedExecution(runnerGroup);
      activeRuns.set(execution.runId, execution);
      return execution;
    }

    async function completeRun(
      execution: RunnerExecutionInput,
      replyText?: string,
    ): Promise<void> {
      const headers = { authorization: `Bearer ${execution.sandboxToken}` };
      if (replyText !== undefined) {
        await webhooksApi.requestAgentEvents(
          {
            runId: execution.runId,
            events: [
              {
                type: "assistant",
                sequenceNumber: 1,
                message: { content: [{ type: "text", text: replyText }] },
              },
            ],
          },
          headers,
          [200],
        );
      }
      await webhooksApi.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 0,
          completion: {},
          ...(replyText === undefined ? {} : { lastEventSequence: 1 }),
        },
        headers,
        [200],
      );
      await flushWaitUntilForTest();
      activeRuns.delete(execution.runId);
    }

    return {
      actor,
      fixture,
      runnerGroup,
      senderId,
      sent: botApi.sent,
      nextExecution,
      completeRun,
    };
  }

  it(
    "integrations-telegram-post-010 official Telegram DM models > routes official Telegram DM models",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor();

      await postOfficialTelegramWebhook(
        privateTelegramMessage({
          senderId: envActor.senderId,
          messageId: 3501,
          text: "start the main DM",
        }),
      );
      const firstExecution = await envActor.nextExecution();
      const firstThreadId = threadIdFromExecution(firstExecution);
      await envActor.completeRun(firstExecution, "Main DM answer");
      expect(envActor.sent).toHaveLength(1);
      expect(envActor.sent[0]?.replyToMessageId).toBe(3501);

      await postOfficialTelegramWebhook(
        privateTelegramMessage({
          senderId: envActor.senderId,
          messageId: 3502,
          text: "continue the main DM",
        }),
      );
      const secondExecution = await envActor.nextExecution();
      await envActor.completeRun(secondExecution, "Continued main DM answer");

      expect(envActor.sent).toHaveLength(2);
      expect(envActor.sent[1]?.replyToMessageId).toBe(3502);
      expect(secondExecution.continueSession).toBeTruthy();
      expect(threadIdFromExecution(secondExecution)).toBe(firstThreadId);
      const metadata = await chatApi.readThreadMetadata(
        envActor.actor,
        firstThreadId,
      );
      expect(metadata.selectedModel).toBe("claude-fable-5-1");
    },
  );

  it(
    "integrations-telegram-post-014 preserves Telegram forum delivery and ignores duplicate completion callbacks",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor();
      const promptText = "@official_okou_bot start canonical chain";

      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: envActor.senderId,
          chatId: -77_201,
          messageId: 2201,
          messageThreadId: 9201,
          text: promptText,
          mention: true,
        }),
      );
      const execution = await envActor.nextExecution();
      const runContext = execution.platformEnvironment.OKOU_RUN_CONTEXT ?? "";
      const integrationBlock = [
        "# Current Integration",
        "You are currently running inside: Telegram",
        `Bot ID: ${OFFICIAL_RUN_BOT_NUMERIC_ID}`,
        "Bot username: @official_okou_bot",
        "Chat ID: -77201",
        "Chat type: supergroup",
        "Message ID: 2201",
        "Message thread ID: 9201",
      ].join("\n");

      expect(execution.prompt.endsWith(promptText)).toBeTruthy();
      expect(runContext).toContain(integrationBlock);

      await envActor.completeRun(execution, "Forum topic completed");
      expect(envActor.sent).toHaveLength(1);
      expect(envActor.sent[0]).toMatchObject({
        chatId: "-77201",
        messageThreadId: 9201,
        replyToMessageId: 2201,
      });

      const duplicate = await webhooksApi.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 1,
          error: "late duplicate completion",
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      expect(duplicate.status).toBe(200);
      expect(envActor.sent).toHaveLength(1);
    },
  );

  it.each([
    { rejectedChunk: 1, accepted: true },
    { rejectedChunk: 1, accepted: false },
    { rejectedChunk: 2, accepted: true },
  ])(
    "sends one Okou task link after Telegram rejects chunk $rejectedChunk (notice accepted: $accepted)",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async ({ rejectedChunk, accepted }) => {
      const actor = await setupLinkedTelegramRunActor(700, {
        skipPersonalModel: true,
      });
      mockEnv("APP_URL", APP_URL);
      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: actor.senderId,
          chatId: -77_201,
          messageId: 2201,
          messageThreadId: 9201,
          text: "@official_okou_bot Compare A & <B>",
          mention: true,
        }),
      );
      const execution = await actor.nextExecution();
      const requests: unknown[] = [];
      server.use(
        http.post(
          "https://api.telegram.org/:bot/sendMessage",
          async ({ request }) => {
            requests.push(await request.json());
            if (
              requests.length < rejectedChunk ||
              (accepted && requests.length === rejectedChunk + 1)
            ) {
              return HttpResponse.json({
                ok: true,
                result: {
                  message_id: 700 + requests.length,
                  chat: { id: -77_201 },
                },
              });
            }
            return HttpResponse.json(
              {
                ok: false,
                error_code: 400,
                description: "Bad Request: can't parse entities",
              },
              { status: 400 },
            );
          },
        ),
      );
      await actor.completeRun(execution, "a".repeat(4097));
      await actor.completeRun(execution);
      expect(requests).toHaveLength(rejectedChunk + 1);
      expect(requests[0]).toMatchObject({ text: "a".repeat(4096) });
      if (rejectedChunk === 2) {
        expect(requests[1]).toMatchObject({ text: "a" });
      }
      expect(requests[rejectedChunk]).toMatchObject({
        chat_id: "-77201",
        message_thread_id: 9201,
        parse_mode: "HTML",
        text: `Telegram couldn’t display the full reply. View the result in Okou:\n<a href="${APP_URL}/chats/${threadIdFromExecution(execution)}">@official_okou_bot Compare A &amp; &lt;B&gt;</a>`,
      });
      expect(requests[rejectedChunk]).not.toHaveProperty("reply_parameters");
    },
  );

  it.each([
    {
      name: "lost response",
      respond: () => {
        return HttpResponse.error();
      },
    },
    {
      name: "rate limit",
      respond: () => {
        return HttpResponse.json(
          { ok: false, error_code: 429, description: "Too Many Requests" },
          { status: 429 },
        );
      },
    },
    {
      name: "missing message ID",
      respond: (chatId: number) => {
        return HttpResponse.json({
          ok: true,
          result: { chat: { id: chatId } },
        });
      },
    },
  ])(
    "stops a multipart Telegram reply after a $name and does not replay on duplicate completion",
    // The Bot API sender waits 1.1 seconds before attempting the second chunk.
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async ({ respond }) => {
      const actor = await setupLinkedTelegramRunActor(700, {
        skipPersonalModel: true,
      });
      await postOfficialTelegramWebhook(
        privateTelegramMessage({
          senderId: actor.senderId,
          messageId: 2201,
          text: "Send the full report",
        }),
      );
      const execution = await actor.nextExecution();
      const first = "a".repeat(4096);
      const second = "b".repeat(4096);
      const requests: string[] = [];
      server.use(
        http.post(
          "https://api.telegram.org/:bot/sendMessage",
          async ({ request }) => {
            const message = sentMessageSchema.parse(await request.json());
            requests.push(message.text);
            if (requests.length === 1) {
              return HttpResponse.json({
                ok: true,
                result: { message_id: 701, chat: { id: actor.senderId } },
              });
            }
            return respond(actor.senderId);
          },
        ),
      );

      await actor.completeRun(execution, first + second + "last page");
      await actor.completeRun(execution);
      expect(requests).toStrictEqual([first, second]);
      const run = await runsApi.readThreadRunOutcome(
        actor.actor,
        threadIdFromExecution(execution),
        execution.runId,
      );
      expect(run.status).toBe("completed");
    },
  );

  it(
    "does not resend an accepted Telegram reply when unlinking prevents local persistence",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = await setupLinkedTelegramRunActor();
      await postOfficialTelegramWebhook(
        privateTelegramMessage({
          senderId: actor.senderId,
          messageId: 2201,
          text: "Finish the report",
        }),
      );
      const execution = await actor.nextExecution();
      const attempts: { text: string; accepted: boolean }[] = [];
      server.use(
        http.post(
          "https://api.telegram.org/:bot/sendMessage",
          async ({ request }) => {
            const message = sentMessageSchema.parse(await request.json());
            const attempt = { text: message.text, accepted: false };
            attempts.push(attempt);
            // Remove the local link while the Bot API request is in flight.
            createRouteMocks(context).clerk.session(
              actor.actor.userId,
              actor.actor.orgId,
              actor.actor.orgRole,
            );
            await accept(
              linkClient().unlink({
                headers: SESSION,
                query: { botId: OFFICIAL_TELEGRAM_BOT_ID },
              }),
              [204],
            );
            attempt.accepted = true;
            return HttpResponse.json({
              ok: true,
              result: { message_id: 702, chat: { id: actor.senderId } },
            });
          },
        ),
      );

      await actor.completeRun(execution, "Report delivered");
      await actor.completeRun(execution);
      expect(attempts).toStrictEqual([
        { text: "Report delivered", accepted: true },
      ]);
      const run = await runsApi.readThreadRunOutcome(
        actor.actor,
        threadIdFromExecution(execution),
        execution.runId,
      );
      expect(run.status).toBe("completed");
    },
  );

  it(
    "integrations-telegram-post-015 does not deliver a completed Telegram reply after public unlink",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor();

      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: envActor.senderId,
          chatId: -77_201,
          messageId: 2201,
          messageThreadId: 9201,
          text: "@official_okou_bot work before unlink",
          mention: true,
        }),
      );
      const execution = await envActor.nextExecution();

      createRouteMocks(context).clerk.session(
        envActor.actor.userId,
        envActor.actor.orgId,
        envActor.actor.orgRole,
      );
      const unlinked = await accept(
        linkClient().unlink({
          headers: SESSION,
          query: { botId: OFFICIAL_TELEGRAM_BOT_ID },
        }),
        [204],
      );
      expect(unlinked.status).toBe(204);

      const listed = await accept(
        telegramClient().list({ headers: SESSION }),
        [200],
      );
      const officialBot = listed.body.bots.find((bot) => {
        return bot.id === OFFICIAL_TELEGRAM_BOT_ID;
      });
      expect(officialBot?.isConnected).toBeFalsy();

      await envActor.completeRun(execution, "Completed after unlink");
      const run = await runsApi.readThreadRunOutcome(
        envActor.actor,
        threadIdFromExecution(execution),
        execution.runId,
      );
      expect(run.status).toBe("completed");
      expect(envActor.sent).toHaveLength(0);
    },
  );

  it(
    "integrations-telegram-post-022 preserves a mention-only Telegram request with the preceding group task",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor();

      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: envActor.senderId,
          chatId: -10_099_002,
          messageId: 100,
          username: "alice",
          text: "Check https://example.com/broken-article",
        }),
      );

      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: envActor.senderId,
          chatId: -10_099_002,
          messageId: 101,
          username: "alice",
          text: "@official_okou_bot",
          mention: true,
        }),
      );
      const execution = await envActor.nextExecution();
      const threadId = threadIdFromExecution(execution);
      const run = await runsApi.readThreadRunOutcome(
        envActor.actor,
        threadId,
        execution.runId,
      );
      const events = await chatApi.listThreadEvents(envActor.actor, threadId);
      const promptEvent = events.events.find((event) => {
        return (
          event.eventType === "input.prompt" && event.runId === execution.runId
        );
      });
      const runContext = execution.platformEnvironment.OKOU_RUN_CONTEXT ?? "";
      const integrationBlock = [
        "# Current Integration",
        "You are currently running inside: Telegram",
        `Bot ID: ${OFFICIAL_RUN_BOT_NUMERIC_ID}`,
        "Bot username: @official_okou_bot",
        "Chat ID: -10099002",
        "Chat type: supergroup",
        "Message ID: 101",
      ].join("\n");

      expect(run.status).toBe("running");
      expect(execution.prompt.endsWith("@official_okou_bot")).toBeTruthy();
      if (promptEvent?.eventType !== "input.prompt") {
        throw new Error("Expected input.prompt event");
      }
      expect(promptEvent.userMessage.parts).toContainEqual({
        type: "source",
        kind: "telegram",
        href: "https://t.me/c/99002/101",
      });
      expect(execution.prompt).toContain("https://example.com/broken-article");
      expect(runContext).toContain(integrationBlock);
      expect(runContext).toContain("Telegram username: @alice");
      expect(runContext).not.toContain("Root message ID:");
      expect(runContext).not.toContain("Message thread ID:");
    },
  );

  it(
    "integrations-telegram-post-023 creates an agent run for a linked official-bot private message",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor();

      await postOfficialTelegramWebhook(
        privateTelegramMessage({
          senderId: envActor.senderId,
          chatId: 88_002,
          messageId: 51,
          username: "bob",
          firstName: "Bob",
          languageCode: "en",
          text: "run through official bot",
        }),
        "https://api.okou.ai",
      );
      const execution = await envActor.nextExecution();
      const threadId = threadIdFromExecution(execution);
      const events = await chatApi.listThreadEvents(envActor.actor, threadId);
      const promptEvent = events.events.find((event) => {
        return (
          event.eventType === "input.prompt" && event.runId === execution.runId
        );
      });
      const runContext = execution.platformEnvironment.OKOU_RUN_CONTEXT ?? "";
      const integrationBlock = [
        "# Current Integration",
        "You are currently running inside: Telegram",
        `Bot ID: ${OFFICIAL_RUN_BOT_NUMERIC_ID}`,
        "Bot username: @official_okou_bot",
        "Chat ID: 88002",
        "Chat type: private",
        "Message ID: 51",
        "Root message ID: direct-message:main",
      ].join("\n");

      expect(
        execution.prompt.endsWith("run through official bot"),
      ).toBeTruthy();
      if (promptEvent?.eventType !== "input.prompt") {
        throw new Error("Expected input.prompt event");
      }
      expect(promptEvent.userMessage.parts).toContainEqual({
        type: "source",
        kind: "telegram",
        href: "https://t.me/official_okou_bot",
      });
      expect(runContext).toContain(integrationBlock);
      expect(runContext).toContain("Telegram display name: Bob");
      expect(runContext).toContain("Telegram username: @bob");
      expect(runContext).toContain(`Telegram user ID: ${envActor.senderId}`);
      expect(runContext).toContain("Telegram language: en");

      await expect(
        runsApi.readThreadRunOutcome(envActor.actor, threadId, execution.runId),
      ).resolves.toMatchObject({ status: "running" });
    },
  );

  it(
    "integrations-telegram-post-024 routes an official-bot group mention with the member subscription",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor();
      const promptText = "@official_okou_bot help from a group";

      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: envActor.senderId,
          chatId: -10_099_003,
          messageId: 61,
          text: promptText,
          mention: true,
        }),
      );
      const execution = await envActor.nextExecution();

      expect(execution.prompt.endsWith(promptText)).toBeTruthy();
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT ?? "").toContain(
        "Bot username: @official_okou_bot",
      );
    },
  );

  it(
    "integrations-telegram-post-026 imports Telegram photo into canonical storage before dispatch",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor();
      const uploads = captureIntegrationInputUploads(context);
      const jpegBytes = Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10]);

      context.mocks.telegram.getFile.mockResolvedValue({
        file_id: "photo-file-1",
        file_path: "photos/photo.jpg",
        file_size: jpegBytes.length,
      });
      server.use(
        http.get("https://api.telegram.org/file/:bot/photos/photo.jpg", () => {
          return new HttpResponse(jpegBytes, {
            status: 200,
            headers: {
              "content-type": "image/jpeg",
              "content-length": String(jpegBytes.length),
            },
          });
        }),
      );

      const firstPhotoUpdate = privateTelegramMessage({
        senderId: envActor.senderId,
        messageId: 5511,
        caption: "inspect imported telegram file",
        photo: [
          {
            file_id: "photo-file-1",
            file_unique_id: "photo-uniq-1",
            width: 800,
            height: 600,
            file_size: jpegBytes.length,
          },
        ],
      });
      await postOfficialTelegramWebhook(firstPhotoUpdate);
      const execution = await envActor.nextExecution();

      expect(execution.prompt).toContain("[Web file]");
      expect(execution.prompt).toContain("inspect imported telegram file");
      const idMatch = /\[ID\] ([0-9a-f-]{36})/iu.exec(execution.prompt);
      const fileId = idMatch?.[1];
      if (!fileId) {
        throw new Error(
          `Expected [ID] reference in prompt: ${execution.prompt}`,
        );
      }

      await expectIntegrationInputPreview(context, {
        actor: envActor.actor,
        fileId,
        contentType: "image/jpeg",
        bytes: jpegBytes,
        uploads,
        okouToken: okouTokenFromExecution(execution),
      });

      await postOfficialTelegramWebhook(firstPhotoUpdate);
      expect(uploads).toHaveLength(1);

      await postOfficialTelegramWebhook(
        privateTelegramMessage({
          senderId: envActor.senderId,
          messageId: 5512,
          caption: "inspect rotated telegram photo",
          photo: [
            {
              file_id: "photo-file-2",
              file_unique_id: "photo-uniq-1",
              width: 800,
              height: 600,
              file_size: jpegBytes.length,
            },
          ],
        }),
      );
      const steerable = await runsApi.nextSteerableInput(
        execution.sandboxToken,
        execution.runId,
      );
      expect(steerable.input?.prompt).toContain(
        "inspect rotated telegram photo",
      );
      expect(steerable.input?.prompt).toContain("[Web file]");
      expect(steerable.input?.prompt).toContain(`[ID] ${fileId}`);
      expect(uploads).toHaveLength(1);
      expect(context.mocks.telegram.getFile).toHaveBeenCalledTimes(1);
    },
  );

  it(
    "integrations-telegram-post-018 preserves Telegram group reply chains and duplicate updates",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor(700);
      const chatId = -77_201;
      const messageThreadId = 9201;

      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: envActor.senderId,
          chatId,
          messageId: 2201,
          messageThreadId,
          text: "@official_okou_bot start canonical chain",
          mention: true,
        }),
      );
      const firstExecution = await envActor.nextExecution();
      const firstThreadId = threadIdFromExecution(firstExecution);
      await envActor.completeRun(firstExecution, "First bot reply");
      expect(envActor.sent).toHaveLength(1);

      const replyUpdate = groupTelegramMessage({
        senderId: envActor.senderId,
        chatId,
        messageId: 2202,
        messageThreadId,
        text: "follow up on the reply chain",
        replyToMessage: {
          message_id: 700,
          date: Math.floor(now() / 1000),
          chat: { id: chatId, type: "supergroup", title: "Ops Group" },
          from: {
            id: OFFICIAL_RUN_BOT_NUMERIC_ID,
            is_bot: true,
            username: "provider_renamed_bot",
            first_name: "Okou",
          },
          text: "First bot reply",
        },
      });
      await postOfficialTelegramWebhook(replyUpdate);
      const secondExecution = await envActor.nextExecution();
      const secondRunContext =
        secondExecution.platformEnvironment.OKOU_RUN_CONTEXT ?? "";

      expect(secondExecution.prompt).toContain(
        "[Replying to @provider_renamed_bot]",
      );
      expect(secondExecution.prompt).toContain("First bot reply");
      expect(secondExecution.prompt).toContain("follow up on the reply chain");
      expect(secondRunContext).toContain("Message ID: 2202");
      expect(secondRunContext).toContain("Root message ID: 700");
      expect(secondRunContext).toContain("Message thread ID: 9201");
      expect(secondExecution.prompt).toContain("start canonical chain");
      expect(threadIdFromExecution(secondExecution)).toBe(firstThreadId);
      expect(secondExecution.continueSession).toBeTruthy();

      await envActor.completeRun(secondExecution, "Second bot reply");
      expect(envActor.sent).toHaveLength(2);

      await postOfficialTelegramWebhook(replyUpdate);
      expect(runsApi.unobservedDispatches(envActor.runnerGroup)).toStrictEqual(
        [],
      );
      expect(envActor.sent).toHaveLength(2);
    },
  );

  it(
    "integrations-telegram-post-019 starts a fresh Telegram group chain after a completed reply",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const envActor = await setupLinkedTelegramRunActor(700, {
        skipPersonalModel: true,
      });
      const chatId = -77_201;
      const messageThreadId = 9201;

      await postOfficialTelegramWebhook(
        groupTelegramMessage({
          senderId: envActor.senderId,
          chatId,
          messageId: 2201,
          messageThreadId,
          text: "@official_okou_bot start canonical chain",
          mention: true,
        }),
      );
      const firstExecution = await envActor.nextExecution();
      const firstThreadId = threadIdFromExecution(firstExecution);
      await envActor.completeRun(firstExecution, "First bot reply");

      await Promise.all([
        postOfficialTelegramWebhook(
          groupTelegramMessage({
            senderId: envActor.senderId,
            chatId,
            messageId: 2203,
            messageThreadId,
            text: "@official_okou_bot start another chain",
            mention: true,
          }),
        ),
        postOfficialTelegramWebhook(
          groupTelegramMessage({
            senderId: envActor.senderId,
            chatId,
            messageId: 2204,
            messageThreadId,
            text: "reply to the last answer in the first chain",
            replyToMessage: {
              message_id: 700,
              date: Math.floor(now() / 1000),
              chat: { id: chatId, type: "supergroup", title: "Ops Group" },
              from: {
                id: OFFICIAL_RUN_BOT_NUMERIC_ID,
                is_bot: true,
                username: "official_okou_bot",
                first_name: "Okou",
              },
              text: "First bot reply",
            },
          }),
        ),
      ]);
      const [runA, runB] = await Promise.all([
        envActor.nextExecution(),
        envActor.nextExecution(),
      ]);
      const freshExecution = runA.prompt.endsWith("start another chain")
        ? runA
        : runB;
      const continuedExecution = freshExecution === runA ? runB : runA;

      expect(threadIdFromExecution(freshExecution)).not.toBe(firstThreadId);
      expect(threadIdFromExecution(continuedExecution)).toBe(firstThreadId);

      await Promise.all([
        envActor.completeRun(freshExecution),
        envActor.completeRun(continuedExecution),
      ]);
    },
  );
});
