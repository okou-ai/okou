import { integrationsDiscordContract } from "@okouai/api-contracts/contracts/integrations-discord";
import { HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockNow, now } from "../../../lib/time";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { integrationsDiscordRoutes } from "../integrations-discord";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { executionEnvironment } from "./helpers/chat-events-fixture";
import {
  mockDiscordApplication,
  uniqueDiscordSnowflake,
} from "./helpers/discord";
import {
  discordMessageForTest,
  mockDiscordProvider,
  postDiscordMessage,
  setupConnectedDiscordActor,
} from "./helpers/discord-fixture";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const chat = createChatFilesBddApi(context);
const answer = "The release checklist has two open items.";

async function startDiscordRun(
  options: {
    rejectTyping?: boolean;
    topLevel?: boolean;
  } = {},
) {
  const linked = await setupConnectedDiscordActor(context);
  const provider = mockDiscordProvider(linked);
  mockDiscordApplication(1 << 18);
  if (options.rejectTyping) {
    provider.state.typingResponse = () => {
      return new HttpResponse(null, { status: 403 });
    };
  }
  const owner = publicRunOwner(context, linked.actor, {
    restoreEnvironment: captureConnectorExternalState(context, [
      "DISCORD_APPLICATION_ID",
      "DISCORD_BOT_TOKEN",
      "DISCORD_GATEWAY_SECRET",
      "DISCORD_PUBLIC_KEY",
    ]),
  });
  const channelId = options.topLevel
    ? provider.guildChannelId
    : provider.createThread(uniqueDiscordSnowflake()).id;
  const message = discordMessageForTest(linked, {
    channelId,
    content: `<@${linked.botUserId}> Review the release checklist`,
  });
  if (options.topLevel) {
    provider.messages.set(message.id, message);
  }
  const execution = await owner.run(async () => {
    const receipt = await postDiscordMessage(context, message);
    expect(receipt.body.outcome).toBe("accepted");
    const input = await runs.nextReceivedExecution(linked.runnerGroup);
    owner.rememberExecution(input.runId, input.sandboxToken);
    return input;
  });
  return {
    linked,
    provider,
    channelId,
    message,
    execution,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

type DiscordRun = Awaited<ReturnType<typeof startDiscordRun>>;

async function heartbeat(run: DiscordRun) {
  mockNow(now() + 9000);
  const response = await callbacks.requestIntegrationHeartbeat(
    "discord",
    { runId: run.execution.runId },
    run.headers,
    [200],
  );
  expect(response.body).toStrictEqual({ ok: true, active: true });
  await flushApiTasksForTest();
}

async function reportAnswer(run: DiscordRun) {
  await callbacks.requestAgentEvents(
    {
      runId: run.execution.runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 1,
          message: { content: [{ type: "text", text: answer }] },
        },
      ],
    },
    run.headers,
    [200],
  );
}

async function complete(run: DiscordRun, hasAnswer = true) {
  const receipt = await callbacks.requestAgentComplete(
    {
      runId: run.execution.runId,
      exitCode: 0,
      ...(hasAnswer ? { lastEventSequence: 1 } : {}),
      completion: {},
    },
    run.headers,
    [200],
  );
  expect(receipt.body).toStrictEqual({ success: true, status: "completed" });
  await flushApiTasksForTest();
}

test(
  "internal-callbacks-discord-001 opens one native thread only when the final answer is ready",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await startDiscordRun({ topLevel: true });
    const { provider, channelId, message } = run;
    const initialChannels = provider.channels.size;
    await flushApiTasksForTest();
    const typingBeforeHeartbeat = [...provider.typingChannels];
    expect(new Set(typingBeforeHeartbeat)).toStrictEqual(new Set([channelId]));
    await heartbeat(run);
    expect(provider.typingChannels).toStrictEqual([
      ...typingBeforeHeartbeat,
      channelId,
    ]);
    expect(provider.channels.size).toBe(initialChannels);
    expect(provider.channels.get(message.id)).toBeUndefined();
    expect(provider.sentMessages).toStrictEqual([]);

    await reportAnswer(run);
    expect(provider.channels.get(message.id)).toBeUndefined();
    await complete(run);
    await complete(run);

    expect(provider.channels.size).toBe(initialChannels + 1);
    expect(provider.channels.get(message.id)).toMatchObject({
      id: message.id,
      parent_id: channelId,
      type: 11,
    });
    expect(provider.sentMessages).toStrictEqual([
      expect.objectContaining({
        channel_id: message.id,
        content: expect.stringContaining(answer),
      }),
    ]);
  },
);

test(
  "internal-callbacks-discord-002 (1/2) keeps pre-reply typing in the existing Discord thread",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await startDiscordRun();
    await heartbeat(run);
    expect(run.provider.typingChannels.length).toBeGreaterThan(0);
    expect(new Set(run.provider.typingChannels)).toStrictEqual(
      new Set([run.channelId]),
    );
    expect(run.provider.channels.get(run.message.id)).toBeUndefined();
    expect(run.provider.sentMessages).toStrictEqual([]);
    await complete(run, false);
  },
);

test(
  "internal-callbacks-discord-002 (2/2) delivers exactly one answer to the existing Discord thread",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await startDiscordRun();
    await reportAnswer(run);
    await complete(run);
    await complete(run);
    expect(run.provider.channels.get(run.message.id)).toBeUndefined();
    expect(run.provider.sentMessages).toStrictEqual([
      expect.objectContaining({
        channel_id: run.channelId,
        content: expect.stringContaining(answer),
      }),
    ]);
  },
);

test(
  "internal-callbacks-discord-018 retains the completed Chat Run after native delivery is revoked",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await startDiscordRun();
    createRouteMocks(context).clerk.session(
      run.linked.userId,
      run.linked.orgId,
      "org:admin",
    );
    const disconnected = await accept(
      setupApp({ context, routes: integrationsDiscordRoutes })(
        integrationsDiscordContract,
      ).disconnect({
        headers: { authorization: "Bearer clerk-session" },
        query: {},
      }),
      [200],
    );
    expect(disconnected.body).toMatchObject({ ok: true });
    await complete(run, false);
    const threadId = executionEnvironment(run.execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected a Chat thread for the Discord Run");
    }
    const { events } = await chat.listThreadEvents(run.linked.actor, threadId);
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "run.completed",
        runId: run.execution.runId,
      }),
    );
    expect(run.provider.sentMessages).toStrictEqual([]);
  },
);

test(
  "internal-callbacks-discord-048 delivers the final reply when Discord rejects typing",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await startDiscordRun({
      rejectTyping: true,
    });
    await heartbeat(run);
    await reportAnswer(run);
    await complete(run);
    expect(run.provider.typingChannels).toStrictEqual([]);
    expect(run.provider.sentMessages).toStrictEqual([
      expect.objectContaining({
        channel_id: run.channelId,
        content: expect.stringContaining(answer),
      }),
    ]);
  },
);
