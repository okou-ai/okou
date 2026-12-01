import { randomUUID } from "node:crypto";
import { trace } from "@opentelemetry/api";
import {
  BasicTracerProvider,
  InMemorySpanExporter,
  SimpleSpanProcessor,
} from "@opentelemetry/sdk-trace-base";
import { integrationsHeartbeatContract } from "@okouai/api-contracts/contracts/integrations-heartbeat";
import {
  OFFICIAL_TELEGRAM_BOT_ID,
  integrationsTelegramContract,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { afterAll, beforeAll, describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { integrationsHeartbeatRoutes } from "../integrations-heartbeat";
import { integrationsTelegramRoutes } from "../integrations-telegram";
import { createBillingMediaApi } from "./helpers/api-bdd-billing-media";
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
  const spanExporter = new InMemorySpanExporter();
  const tracerProvider = new BasicTracerProvider({
    spanProcessors: [new SimpleSpanProcessor(spanExporter)],
  });

  beforeAll(() => {
    trace.setGlobalTracerProvider(tracerProvider);
  });

  afterAll(async () => {
    trace.disable();
    await tracerProvider.shutdown();
  });

  async function captureDbStatements<T>(
    operation: () => Promise<T>,
  ): Promise<{ readonly result: T; readonly statements: readonly string[] }> {
    spanExporter.reset();
    const result = await operation();
    await tracerProvider.forceFlush();
    const statements = spanExporter
      .getFinishedSpans()
      .map((span) => {
        return span.attributes["db.statement"];
      })
      .filter((value): value is string => {
        return typeof value === "string";
      });
    return { result, statements };
  }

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

        const invalidType = await accept(
          heartbeatClient().send({
            headers: sandboxHeaders,
            params: {
              type: "slack" as unknown as "telegram",
            },
            body: { runId: run.runId },
          }),
          [400],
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
          runs.readRun(owned.actor, run.runId),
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
        await expect(runs.readRun(tg.actor, runId)).resolves.toMatchObject({
          status: "completed",
        });
      });
    },
  );

  it("skips chat_threads and user_feature_switches queries on non-assistant /run/events batches and honors static debugRun", async () => {
    const owned = await publicChatActor(context);
    owned.ownsFeatureSwitches();
    const run = await owned.sendChatRun(owned.actor, {
      prompt: "verify query elimination on /run/events",
    });
    const { sandboxHeaders, execution } = await owned.runExecution(run.runId);
    expect(execution.debugRun).toBeFalsy();
    expect(execution.integrationHeartbeat).toBeNull();

    await owned.run(async () => {
      const { statements } = await captureDbStatements(async () => {
        await webhooks.requestAgentEvents(
          {
            runId: run.runId,
            events: [
              {
                type: "usage",
                sequenceNumber: 1,
                usage: { input_tokens: 10 },
              },
            ],
          },
          sandboxHeaders,
          [200],
        );
        await flushWaitUntilForTest();
      });

      expect(statements.length).toBeGreaterThan(0);
      expect(
        statements.some((sql) => {
          return sql.includes("chat_threads");
        }),
      ).toBeFalsy();
      expect(
        statements.some((sql) => {
          return sql.includes("user_feature_switches");
        }),
      ).toBeFalsy();
      expect(
        statements.some((sql) => {
          return sql.includes("agent_run_callbacks");
        }),
      ).toBeFalsy();
      expect(
        statements.some((sql) => {
          return sql.includes("activity_entries");
        }),
      ).toBeFalsy();
    });

    // Enable OkouDebug before launching a second run: execution gets debugRun=true
    // and /run/events ingests to Axiom with zero user_feature_switches reads.
    const ownedDebug = await publicChatActor(context);
    ownedDebug.ownsFeatureSwitches();
    await createBillingMediaApi(context).updateFeatureSwitches(
      ownedDebug.actor,
      {
        [FeatureSwitchKey.OkouDebug]: true,
      },
    );
    const debugRun = await ownedDebug.sendChatRun(ownedDebug.actor, {
      prompt: "verify static debugRun=true skips feature switch queries",
    });
    const debugExec = await ownedDebug.runExecution(debugRun.runId);
    expect(debugExec.execution.debugRun).toBeTruthy();

    let axiomCalls = 0;
    server.use(
      http.post(
        "https://api.axiom.co/v1/datasets/agent-run-events/ingest",
        () => {
          axiomCalls += 1;
          return HttpResponse.json({
            ingested: 1,
            failed: 0,
            failures: [],
            processedBytes: 1,
          });
        },
      ),
    );

    await ownedDebug.run(async () => {
      const { statements } = await captureDbStatements(async () => {
        await webhooks.requestAgentEvents(
          {
            runId: debugRun.runId,
            events: [
              {
                type: "usage",
                sequenceNumber: 1,
                usage: { input_tokens: 42 },
              },
            ],
          },
          debugExec.sandboxHeaders,
          [200],
        );
        await flushWaitUntilForTest();
      });

      expect(axiomCalls).toBe(1);
      expect(statements.length).toBeGreaterThan(0);
      expect(
        statements.some((sql) => {
          return sql.includes("user_feature_switches");
        }),
      ).toBeFalsy();
    });
  });
});
