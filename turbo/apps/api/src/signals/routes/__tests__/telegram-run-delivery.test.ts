import { randomInt, randomUUID } from "node:crypto";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { userModelPreferenceContract } from "@okouai/api-contracts/contracts/user-model-preference";
import {
  integrationsTelegramMessageContract,
  integrationsTelegramUploadCompleteContract,
  integrationsTelegramUploadInitContract,
} from "@okouai/api-contracts/contracts/integrations";
import {
  integrationsTelegramContract,
  OFFICIAL_TELEGRAM_BOT_ID,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { artifactReferenceRoutes } from "../artifact-references";
import { integrationsTelegramRoutes } from "../integrations-telegram";
import { integrationsTelegramMessageRoutes } from "../integrations-telegram-message";
import { integrationsTelegramUploadCompleteRoutes } from "../integrations-telegram-upload-complete";
import { integrationsTelegramUploadInitRoutes } from "../integrations-telegram-upload-init";
import { userModelPreferenceRoutes } from "../user-model-preference";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { installHostedUploadTransport } from "./helpers/api-bdd-host-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  createChatEventsFixture,
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { createPublicTelegramActor } from "./helpers/public-telegram-actor";

const context = testContext();
const chat = createChatFilesBddApi(context);
const runners = createRunsApi(context);
const botNumber = 9_876_543_210;
const group = "-1001234567890";

async function linkedTelegram(
  options: { readonly rejectDocument?: boolean } = {},
) {
  const botToken = `${botNumber}:${randomUUID()}`;
  const webhookSecret = randomUUID();
  mockEnv("TELEGRAM_OFFICIAL_BOT_TOKEN", botToken);
  mockEnv("TELEGRAM_OFFICIAL_BOT_USERNAME", "official_okou_bot");
  mockEnv("TELEGRAM_OFFICIAL_WEBHOOK_SECRET", webhookSecret);
  mockEnv("APP_URL", "https://app.okou.ai");
  const phone = createPublicTelegramActor(context);
  const telegramUser = randomInt(10_000, 2_000_000_000);
  const messages: unknown[] = [];
  const documents: unknown[] = [];
  function messageReceipt(
    messageId: number,
    to: number,
    type: "private" | "supergroup",
  ) {
    return {
      message_id: messageId,
      date: Math.floor(now() / 1000),
      chat: { id: to, type },
    };
  }
  server.use(
    http.post(
      "https://api.telegram.org/:bot/sendMessage",
      async ({ request }) => {
        messages.push(await request.json());
        return HttpResponse.json({
          ok: true,
          result: messageReceipt(325, telegramUser, "private"),
        });
      },
    ),
    http.post("https://api.telegram.org/:bot/sendChatAction", () => {
      return HttpResponse.json({ ok: true, result: true });
    }),
    http.get("https://api.telegram.org/:bot/getChat", ({ request }) => {
      const target = new URL(request.url).searchParams.get("chat_id");
      const inGroup = target === group;
      return HttpResponse.json({
        ok: true,
        result: {
          id: Number(target),
          type: inGroup ? "supergroup" : "private",
          permissions: { can_send_messages: true, can_send_documents: true },
        },
      });
    }),
    http.get("https://api.telegram.org/:bot/getChatMember", ({ request }) => {
      const id = Number(new URL(request.url).searchParams.get("user_id"));
      return HttpResponse.json({
        ok: true,
        result: {
          status: "member",
          user: { id, is_bot: id === botNumber, first_name: "Test" },
        },
      });
    }),
    http.post(
      "https://api.telegram.org/:bot/sendDocument",
      async ({ request }) => {
        documents.push(await request.json());
        if (options.rejectDocument) {
          return HttpResponse.json(
            {
              ok: false,
              error_code: 400,
              description: "Bad Request: chat not found",
            },
            { status: 400 },
          );
        }
        return HttpResponse.json({
          ok: true,
          result: {
            ...messageReceipt(321, Number(group), "supergroup"),
            document: {
              file_id: "telegram-report",
              file_unique_id: "telegram-report-stable",
            },
          },
        });
      },
    ),
  );
  const runnerGroup = await runners.configureRunnerGroup();
  const fixture = createChatEventsFixture(context);
  await phone.run(async () => {
    await runners.grantProEntitlement(phone.actor);
    await runners.ensurePersonalSubscriptionModel(phone.actor);
  });
  await phone.link(String(telegramUser));
  messages.length = 0;
  async function takeExecution() {
    const execution = await phone.run(() => {
      return runners.nextReceivedExecution(runnerGroup);
    });
    phone.rememberExecution(execution.runId, execution.sandboxToken);
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the Telegram test Run to expose its chat");
    }
    return {
      execution,
      threadId,
      headers: { authorization: `Bearer ${okouTokenFromExecution(execution)}` },
    };
  }
  function threadArtifacts(threadId: string) {
    return chat.requestListThreadArtifacts(phone.actor, threadId, [200]);
  }
  function update(body: Record<string, unknown>) {
    return accept(
      setupApp({ context, routes: integrationsTelegramRoutes })(
        integrationsTelegramContract,
      ).webhook({
        params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
        body: { update_id: randomInt(1, 2_000_000_000), ...body },
        extraHeaders: { "x-telegram-bot-api-secret-token": webhookSecret },
      }),
      [200],
    );
  }
  return {
    phone,
    telegramUser,
    messages,
    documents,
    threadArtifacts,
    update,
    takeExecution,
    async startWeb() {
      await phone.run(() => {
        return fixture.sendChatRun(phone.actor, {
          prompt: "Send the daily report",
        });
      });
      return await takeExecution();
    },
    async receiveOversizedDocument() {
      const delivered = await accept(
        setupApp({ context, routes: integrationsTelegramRoutes })(
          integrationsTelegramContract,
        ).webhook({
          params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
          body: {
            update_id: randomInt(1, 2_000_000_000),
            message: {
              message_id: 1,
              date: Math.floor(now() / 1000),
              chat: { id: telegramUser, type: "private", first_name: "Test" },
              from: { id: telegramUser, is_bot: false, first_name: "Test" },
              caption: "inspect this large report",
              document: {
                file_id: "oversized-file",
                file_unique_id: "oversized-stable",
                file_name: "large.pdf",
                mime_type: "application/pdf",
                file_size: 20 * 1024 * 1024 + 1,
              },
            },
          },
          extraHeaders: { "x-telegram-bot-api-secret-token": webhookSecret },
        }),
        [200],
      );
      expect(delivered.body).toBe("OK");
      return await takeExecution();
    },
  };
}

test(
  "integrations-telegram-post-030 keeps the Telegram reference when an oversized file cannot become a Web file",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const telegram = await linkedTelegram();
    const { execution, threadId } = await telegram.receiveOversizedDocument();
    expect(execution.prompt).toContain("[Telegram file]");
    expect(execution.prompt).toContain("[FILE_ID] oversized-file");
    expect(execution.prompt).not.toContain("[Web file]");
    expect(context.mocks.telegram.getFile).not.toHaveBeenCalled();
    telegram.phone.session();
    const events = await readProjectedChatEvents(context, {
      threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    const input = events.find((event) => {
      return event.eventType === "input.prompt";
    });
    if (input?.eventType !== "input.prompt") {
      throw new Error("Expected user-visible Telegram input");
    }
    const files = input.userMessage.parts.filter((part) => {
      return part.type === "file";
    });
    expect(files).toStrictEqual([
      expect.objectContaining({
        filenameSnapshot: "large.pdf",
        fileId: expect.stringMatching(/^[\da-f-]{36}$/u),
      }),
    ]);
    const artifacts = await telegram.threadArtifacts(threadId);
    expect(artifacts.body).toMatchObject({ runs: [] });
  },
);

test(
  "integrations-telegram-message-004 attributes a message sent by a real Standard Claude Run",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const telegram = await linkedTelegram();
    const model = "claude-fable-5-1";
    const catalog = await runners.listRunModels(telegram.phone.actor);
    expect(catalog.models).toContainEqual(
      expect.objectContaining({
        model,
        subscriptionOptions: expect.objectContaining({ serviceTier: null }),
        memberEffective: expect.objectContaining({
          credentialScope: "member",
          availability: "available",
          accountSelection: "capture_required",
        }),
      }),
    );
    const run = await telegram.startWeb();
    expect(run.execution.cliAgentType).toBe("claude-code");
    expect(executionEnvironment(run.execution).ANTHROPIC_MODEL).toBe(model);
    const receipt = await accept(
      setupApp({ context, routes: integrationsTelegramMessageRoutes })(
        integrationsTelegramMessageContract,
      ).sendMessage({
        headers: run.headers,
        body: {
          botId: OFFICIAL_TELEGRAM_BOT_ID,
          chatId: String(telegram.telegramUser),
          text: "Hello from this Run",
        },
      }),
      [200],
    );
    expect(receipt.body).toStrictEqual({
      ok: true,
      messageId: 325,
      chatId: String(telegram.telegramUser),
    });
    expect(telegram.messages).toStrictEqual([
      expect.objectContaining({
        chat_id: String(telegram.telegramUser),
        parse_mode: "HTML",
        text: `Hello from this Run\n\n<i>Triggered by <a href="tg://user?id=${telegram.telegramUser}">Test</a></i>`,
      }),
    ]);
  },
);

async function telegramUpload(rejectDocument: boolean) {
  const telegram = await linkedTelegram({ rejectDocument });
  const storage = createChatCallbacksApi(context).acceptChatObjectStorage();
  installHostedUploadTransport(context, storage);
  const run = await telegram.startWeb();
  const content = "X".repeat(1234);
  const prepared = await accept(
    setupApp({ context, routes: integrationsTelegramUploadInitRoutes })(
      integrationsTelegramUploadInitContract,
    ).init({
      headers: run.headers,
      body: {
        filename: "report.pdf",
        contentType: "application/pdf",
        length: content.length,
      },
    }),
    [200],
  );
  const sent = await fetch(prepared.body.uploadUrl, {
    method: "PUT",
    body: content,
    headers: { "content-type": "application/pdf" },
  });
  expect(sent.status).toBe(200);
  const response = await accept(
    setupApp({ context, routes: integrationsTelegramUploadCompleteRoutes })(
      integrationsTelegramUploadCompleteContract,
    ).complete({
      headers: run.headers,
      body: {
        uploadId: prepared.body.uploadId,
        botId: OFFICIAL_TELEGRAM_BOT_ID,
        chatId: group,
        caption: "Daily report",
        messageThreadId: 42,
      },
    }),
    [rejectDocument ? 400 : 200],
  );
  return { telegram, run, prepared, response };
}

test(
  "integrations-telegram-upload-complete-001 delivers stored file bytes to an authorized Telegram topic",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { telegram, prepared, response } = await telegramUpload(false);
    expect(response.body).toStrictEqual({
      messageId: 321,
      chatId: group,
      fileId: "telegram-report",
      filename: "report.pdf",
      mimetype: "application/pdf",
      size: 1234,
      url: prepared.body.fileUrl,
    });
    expect(telegram.documents).toStrictEqual([
      expect.objectContaining({
        chat_id: group,
        document: expect.stringContaining("private-artifact"),
        parse_mode: "HTML",
        message_thread_id: 42,
        caption: `Daily report\n\n<i>Triggered by <a href="tg://user?id=${telegram.telegramUser}">Test</a></i>`,
      }),
    ]);
    const reference = new URL(prepared.body.fileUrl).pathname.split("/").at(-1);
    if (!reference) {
      throw new Error("Expected a private report reference");
    }
    const resolver = setupApp({ context, routes: artifactReferenceRoutes })(
      artifactReferencesContract,
    );
    telegram.phone.session();
    const owned = await accept(
      resolver.read({
        headers: { authorization: "Bearer clerk-session" },
        params: { reference },
      }),
      [200],
    );
    expect(owned.body).toMatchObject({
      filename: "report.pdf",
      contentType: "application/pdf",
    });
    await accept(resolver.publicUrl({ params: { reference } }), [404]);
  },
);

test(
  "integrations-telegram-upload-complete-004 leaves the thread unchanged after Telegram rejects a document",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const { telegram, run, response } = await telegramUpload(true);
    expect(response.body).toMatchObject({
      error: {
        code: "TELEGRAM_ERROR",
        message: expect.stringContaining("chat not found"),
      },
    });
    expect(telegram.documents).toHaveLength(1);
    const artifacts = await telegram.threadArtifacts(run.threadId);
    expect(artifacts.body).toMatchObject({ runs: [] });
  },
);

interface TelegramButton {
  readonly text: string;
  readonly callback_data?: string;
}

function inlineButtons(message: unknown): TelegramButton[] {
  if (
    typeof message !== "object" ||
    message === null ||
    !("reply_markup" in message)
  ) {
    return [];
  }
  const markup: unknown = message.reply_markup;
  const parsed: unknown =
    typeof markup === "string" ? JSON.parse(markup) : markup;
  if (
    typeof parsed !== "object" ||
    parsed === null ||
    !("inline_keyboard" in parsed) ||
    !Array.isArray(parsed.inline_keyboard)
  ) {
    return [];
  }
  return parsed.inline_keyboard.flat() as TelegramButton[];
}

test(
  "integration-model-recovery-telegram-001 switches the failed Telegram chat to Auto only for its owner",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const telegram = await linkedTelegram();
    const answers: { readonly id: string; readonly text: string | null }[] = [];
    const actions: unknown[] = [];
    server.use(
      http.get(
        "https://api.telegram.org/:bot/answerCallbackQuery",
        ({ request }) => {
          const query = new URL(request.url).searchParams;
          answers.push({
            id: query.get("callback_query_id") ?? "",
            text: query.get("text"),
          });
          return HttpResponse.json({ ok: true, result: true });
        },
      ),
      http.post(
        "https://api.telegram.org/:bot/sendChatAction",
        async ({ request }) => {
          actions.push(await request.json());
          return HttpResponse.json({ ok: true, result: true });
        },
      ),
    );
    const chatId = telegram.telegramUser;
    await telegram.update({
      message: {
        message_id: 41,
        date: Math.floor(now() / 1000),
        chat: { id: chatId, type: "private", first_name: "Test" },
        from: { id: chatId, is_bot: false, first_name: "Test" },
        text: "Summarize the outage review",
      },
    });
    const first = await telegram.takeExecution();
    await createWebhookCallbackApi(context).requestAgentComplete(
      {
        runId: first.execution.runId,
        exitCode: 1,
        failureReason: "account_verification_required",
      },
      { authorization: `Bearer ${first.execution.sandboxToken}` },
      [200],
    );
    await telegram.phone.run(flushApiTasksForTest);
    const recovery = telegram.messages.flatMap(inlineButtons).find((button) => {
      return button.text === "Switch model";
    })?.callback_data;
    if (!recovery) {
      throw new Error("Expected the Telegram Switch model button");
    }
    function press(id: string, data: string, from: number) {
      return telegram.update({
        callback_query: {
          id,
          data,
          from: { id: from, is_bot: false, first_name: "Test" },
          message: {
            message_id: 325,
            date: Math.floor(now() / 1000),
            chat: { id: chatId, type: "private" },
          },
        },
      });
    }

    await press("other", recovery, chatId + 1);
    const sentBefore = telegram.messages.length;
    await press("open", recovery, chatId);
    const auto = telegram.messages
      .slice(sentBefore)
      .flatMap(inlineButtons)
      .find((button) => {
        return button.text.startsWith("Okou");
      })?.callback_data;
    if (!auto) {
      throw new Error("Expected Auto among the Telegram model choices");
    }
    await press("auto", auto, chatId);
    const [continued] = await Promise.all([
      telegram.phone.run(async () => {
        await flushApiTasksForTest();
        return await telegram.takeExecution();
      }),
      press("replay", auto, chatId),
    ]);

    expect(Buffer.byteLength(auto)).toBeLessThanOrEqual(64);
    expect(
      Object.fromEntries(
        answers.map(({ id, text }) => {
          return [id, text];
        }),
      ),
    ).toStrictEqual({
      other: expect.stringContaining("no longer current"),
      open: null,
      auto: expect.stringContaining("Switched to Okou"),
      replay: expect.stringContaining("no longer current"),
    });
    expect(answers).toHaveLength(4);
    expect(actions).toContainEqual({
      chat_id: String(chatId),
      action: "typing",
    });
    expect(continued.threadId).toBe(first.threadId);
    expect(continued.execution.prompt.endsWith("continue")).toBeTruthy();
    telegram.phone.session();
    const headers = { authorization: "Bearer clerk-session" };
    const [thread, preference, firstOutcome, continuedOutcome] =
      await Promise.all([
        chat.readThreadMetadata(telegram.phone.actor, first.threadId),
        accept(
          setupApp({ context, routes: userModelPreferenceRoutes })(
            userModelPreferenceContract,
          ).get({ headers }),
          [200],
        ),
        runners.readThreadRunOutcome(
          telegram.phone.actor,
          first.threadId,
          first.execution.runId,
        ),
        runners.readThreadRunOutcome(
          telegram.phone.actor,
          continued.threadId,
          continued.execution.runId,
        ),
      ]);
    expect(thread).toMatchObject({ selectedModel: "auto" });
    expect(preference.body).toMatchObject({
      selectedModel: "claude-fable-5-1",
    });
    expect(firstOutcome).toMatchObject({
      status: "failed",
      failureReason: "account_verification_required",
    });
    expect(continuedOutcome).toMatchObject({ status: "running" });
    expect(first.execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
      String(chatId),
    );
    expect(continued.execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
      String(chatId),
    );
  },
);
