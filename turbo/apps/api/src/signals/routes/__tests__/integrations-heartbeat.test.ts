import { randomUUID } from "node:crypto";
import { integrationsHeartbeatContract } from "@okouai/api-contracts/contracts/integrations-heartbeat";
import {
  OFFICIAL_TELEGRAM_BOT_ID,
  integrationsTelegramContract,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { setupApp, setupRawAppRequest } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { integrationsHeartbeatRoutes } from "../integrations-heartbeat";
import { integrationsTelegramRoutes } from "../integrations-telegram";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createPublicTelegramActor } from "./helpers/public-telegram-actor";

const context = testContext();
const runs = createRunsApi(context);
const webhooks = createWebhookCallbackApi(context);

function heartbeatClient() {
  return setupApp({
    context,
    routes: integrationsHeartbeatRoutes,
  })(integrationsHeartbeatContract);
}

describe("POST /api/integrations/:type/heartbeat and run webhook boundaries", () => {
  it(
    "pf-312 keeps the live Run available after requests without a valid credential or channel",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owned = await publicChatActor(context);
      const run = await owned.sendChatRun(owned.actor, {
        prompt: "check heartbeat auth",
      });
      const { sandboxHeaders } = await owned.runExecution(run.runId);

      await owned.run(async () => {
        const missingAuth = await accept(
          heartbeatClient().send({
            headers: {},
            params: { type: "telegram" },
            body: { runId: run.runId },
          }),
          [401],
        );
        expect(missingAuth.status).toBe(401);

        const wrongRun = await accept(
          heartbeatClient().send({
            headers: sandboxHeaders,
            params: { type: "telegram" },
            body: { runId: randomUUID() },
          }),
          [401],
        );
        expect(wrongRun.status).toBe(401);

        const rawRequest = setupRawAppRequest({
          context,
          routes: integrationsHeartbeatRoutes,
        });
        const invalidType = await rawRequest(
          "/api/integrations/slack/heartbeat",
          {
            method: "POST",
            headers: {
              ...sandboxHeaders,
              "content-type": "application/json",
            },
            body: JSON.stringify({ runId: run.runId }),
          },
        );
        expect(invalidType.status).toBe(400);
        const valid = await accept(
          heartbeatClient().send({
            headers: sandboxHeaders,
            params: { type: "telegram" },
            body: { runId: run.runId },
          }),
          [200],
        );
        expect(valid.body).toStrictEqual({ ok: true, active: false });
        await expect(
          runs.readThreadRunOutcome(owned.actor, run.threadId, run.runId),
        ).resolves.toMatchObject({ status: "running" });
      });
    },
  );

  it(
    "pf-327 sends Telegram typing only to the bound chat for the duration of the live Run",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const botToken = "987654:heartbeat-official-token";
      const webhookSecret = "heartbeat-webhook-secret";
      mockEnv("TELEGRAM_OFFICIAL_BOT_TOKEN", botToken);
      mockEnv("TELEGRAM_OFFICIAL_BOT_USERNAME", "okou_hb_bot");
      mockEnv("TELEGRAM_OFFICIAL_WEBHOOK_SECRET", webhookSecret);

      const typingCalls: unknown[] = [];
      server.use(
        http.post(`https://api.telegram.org/bot${botToken}/sendMessage`, () => {
          return HttpResponse.json({
            ok: true,
            result: { message_id: 1, chat: { id: 424_242 } },
          });
        }),
        http.post(
          `https://api.telegram.org/bot${botToken}/sendChatAction`,
          async ({ request }) => {
            typingCalls.push(await request.json());
            return HttpResponse.json({ ok: true, result: true });
          },
        ),
      );

      const tg = createPublicTelegramActor(context);
      await tg.onboard();
      await tg.link("424242");

      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      const group = await runs.configureRunnerGroup();
      await runs.grantProEntitlement(tg.actor);
      await runs.ensurePersonalSubscriptionModel(tg.actor);

      await tg.run(async () => {
        await accept(
          setupApp({ context, routes: integrationsTelegramRoutes })(
            integrationsTelegramContract,
          ).webhook({
            extraHeaders: {
              "x-telegram-bot-api-secret-token": webhookSecret,
            },
            params: { telegramBotId: OFFICIAL_TELEGRAM_BOT_ID },
            body: {
              update_id: 10_001,
              message: {
                message_id: 101,
                date: Math.floor(now() / 1000),
                chat: { id: 424_242, type: "private" },
                from: { id: 424_242, is_bot: false, first_name: "Test" },
                text: "hello from telegram heartbeat test",
              },
            },
          }),
          [200],
        );
        await flushWaitUntilForTest();

        const execution = await runs.nextReceivedExecution(group);
        const runId = execution.runId;
        const sandboxHeaders = {
          authorization: `Bearer ${execution.sandboxToken}`,
        };
        tg.rememberExecution(runId, execution.sandboxToken);

        expect(execution.debugRun).toBeFalsy();
        expect(execution.integrationHeartbeat).toStrictEqual({
          type: "telegram",
          intervalSeconds: 4,
        });

        typingCalls.length = 0;
        const active = await accept(
          heartbeatClient().send({
            headers: sandboxHeaders,
            params: { type: "telegram" },
            body: { runId },
          }),
          [200],
        );
        await flushWaitUntilForTest();
        expect(active.body).toStrictEqual({ ok: true, active: true });
        expect(typingCalls).toStrictEqual([
          { chat_id: "424242", action: "typing" },
        ]);

        typingCalls.length = 0;
        const mainHeartbeat = await webhooks.requestAgentHeartbeat(
          { runId },
          sandboxHeaders,
          [200],
        );
        await flushWaitUntilForTest();
        expect(mainHeartbeat.body).toStrictEqual({ ok: true });
        expect(typingCalls).toStrictEqual([]);

        // Mismatched channel returns active: false.
        const wrongChannel = await accept(
          heartbeatClient().send({
            headers: sandboxHeaders,
            params: { type: "discord" },
            body: { runId },
          }),
          [200],
        );
        expect(wrongChannel.body).toStrictEqual({ ok: true, active: false });
        await flushWaitUntilForTest();
        expect(typingCalls).toStrictEqual([]);

        // Completing the run causes subsequent heartbeats to return active: false.
        await webhooks.requestAgentComplete(
          {
            runId,
            exitCode: 0,
            completion: {
              cliAgentType: execution.cliAgentType ?? "claude-code",
              cliAgentSessionId: execution.piSessionId ?? randomUUID(),
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          sandboxHeaders,
          [200],
        );
        await flushWaitUntilForTest();

        typingCalls.length = 0;
        const afterComplete = await accept(
          heartbeatClient().send({
            headers: sandboxHeaders,
            params: { type: "telegram" },
            body: { runId },
          }),
          [200],
        );
        expect(afterComplete.body).toStrictEqual({ ok: true, active: false });
        await flushWaitUntilForTest();
        expect(typingCalls).toStrictEqual([]);
        const threadId = execution.platformEnvironment.OKOU_CHAT_THREAD_ID;
        if (!threadId) {
          throw new Error("Expected Telegram run to carry a chat thread id");
        }
        await expect(
          runs.readThreadRunOutcome(tg.actor, threadId, runId),
        ).resolves.toMatchObject({
          status: "completed",
        });
      });
    },
  );
});
