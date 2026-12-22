import { randomInt } from "node:crypto";
import {
  integrationsTelegramContract,
  OFFICIAL_TELEGRAM_BOT_ID,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { integrationsTelegramRoutes } from "../integrations-telegram";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  executionEnvironment,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { createPublicTelegramActor } from "./helpers/public-telegram-actor";
import { completePublicClaudeRun } from "./helpers/public-native-run";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const runs = createRunsApi(context);
const telegram = setupApp({ context, routes: integrationsTelegramRoutes })(
  integrationsTelegramContract,
);

async function receivedSource(
  actor: ApiTestUser,
  execution: RunnerExecutionInput,
) {
  const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error(
      "Expected a Chat thread for the delivered integration message",
    );
  }
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const events = await readProjectedChatEvents(context, {
    threadId,
    headers: { authorization: "Bearer clerk-session" },
  });
  const input = events.find((event) => {
    return (
      event.eventType === "input.prompt" && event.runId === execution.runId
    );
  });
  if (input?.eventType !== "input.prompt") {
    throw new Error("The dispatched provider message must have a public input");
  }
  await completePublicClaudeRun(
    context,
    { runId: execution.runId, threadId },
    { authorization: `Bearer ${execution.sandboxToken}` },
    "Release checklist ready.",
  );
  return input.userMessage.parts;
}

test(
  "chat-event-annotations-005 opens the exact Telegram supergroup source message from Chat",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const owner = createPublicTelegramActor(context);
    const bot = "987654:fixture-annotation-bot";
    const secret = "telegraph-annotation-fixture-secret";
    mockEnv("TELEGRAM_OFFICIAL_BOT_TOKEN", bot);
    mockEnv("TELEGRAM_OFFICIAL_BOT_USERNAME", "annotation_bot");
    mockEnv("TELEGRAM_OFFICIAL_WEBHOOK_SECRET", secret);
    const group = -1_001_234_567_890;
    let nextMessage = 700;
    const root = `https://api.telegram.org/bot${bot}`;
    server.use(
      http.post(`${root}/sendChatAction`, () => {
        return HttpResponse.json({ ok: true, result: true });
      }),
      http.post(`${root}/sendMessage`, () => {
        return HttpResponse.json({
          ok: true,
          result: {
            message_id: nextMessage++,
            chat: { id: group },
            text: "Ready",
          },
        });
      }),
      http.post(`${root}/deleteMessage`, () => {
        return HttpResponse.json({ ok: true, result: true });
      }),
    );
    const runnerGroup = await owner.run(async () => {
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      const launched = await runs.configureRunnerGroup();
      await runs.grantProEntitlement(owner.actor);
      await runs.ensurePersonalSubscriptionModel(owner.actor);
      return launched;
    });
    const memberId = randomInt(1_000_000_000, 9_000_000_000);
    await owner.link(String(memberId));
    const text = "Review the release checklist from Telegram";
    await owner.run(async () => {
      await accept(
        telegram.webhook({
          params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
          extraHeaders: { "x-telegram-bot-api-secret-token": secret },
          body: {
            update_id: randomInt(1, 2_000_000_000),
            message: {
              message_id: 42,
              date: Math.floor(now() / 1000),
              chat: { type: "supergroup", id: group },
              from: { id: memberId, first_name: "Test", is_bot: false },
              text,
              reply_to_message: {
                message_id: 7,
                from: { id: 987_654, is_bot: true },
              },
            },
          },
        }),
        [200],
      );
      await flushApiTasksForTest();
    });
    const execution = await runs.nextReceivedExecution(runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    const source = await owner.run(() => {
      return receivedSource(owner.actor, execution);
    });
    expect(execution.prompt).toContain(text);
    expect(source).toContainEqual({
      type: "source",
      kind: "telegram",
      href: "https://t.me/c/1234567890/42",
    });
  },
);
