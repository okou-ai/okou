import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { randomInt, randomUUID } from "node:crypto";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";

import {
  integrationsTelegramContract,
  OFFICIAL_TELEGRAM_BOT_ID,
} from "@okouai/api-contracts/contracts/integrations-telegram";
import { integrationsSlackReadContract } from "@okouai/api-contracts/contracts/integrations-slack-read";
import { slackEventsContract } from "@okouai/api-contracts/contracts/slack-events";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createUniqueStaffOrgIdFixture } from "../../../test-fixtures/staff-org";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { integrationsSlackReadRoutes } from "../integrations-slack-read";
import { integrationsTelegramRoutes } from "../integrations-telegram";
import { slackEventsRoutes } from "../slack-events";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import {
  createAuthDeviceApiActions,
  mockCodexDeviceAuthProvider,
} from "./helpers/api-bdd-auth-device";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import {
  createBddIntegrationApi,
  mockSlackIdentityLookup,
} from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  executionEnvironment,
  okouTokenFromExecution,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";
import { OPENROUTER_URL, openRouterTextResponse } from "./helpers/openrouter";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createPublicTelegramActor } from "./helpers/public-telegram-actor";
import { createRouteMocks } from "./helpers/route-test";
import { installDurableUserExportStorage } from "./helpers/durable-user-export-storage";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";
import { uniqueSlackUserId } from "./helpers/slack-public-install";

const context = testContext();
const bdd = createBddApi(context);
const integrations = createBddIntegrationApi(context);
const runs = createRunsApi(context);
const chat = createChatFilesBddApi(context);
const callbacks = createWebhookCallbackApi(context);

function session(actor: ApiTestUser) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return { authorization: "Bearer clerk-session" };
}

async function threadEvents(actor: ApiTestUser) {
  const feed = await accept(
    setupApp({ context, routes: chatThreadRoutes })(chatThreadsContract).events(
      {
        headers: session(actor),
        query: {},
      },
    ),
    [200],
  );
  return feed.body.events;
}

function threadOf(execution: RunnerExecutionInput): string {
  const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected integration Run to expose its chat thread");
  }
  return threadId;
}

async function slackInputFiles(
  actor: ApiTestUser,
  execution: RunnerExecutionInput,
) {
  const { events } = await chat.listThreadEvents(actor, threadOf(execution));
  const input = events.find((event) => {
    return (
      event.eventType === "input.prompt" && event.runId === execution.runId
    );
  });
  if (input?.eventType !== "input.prompt") {
    throw new Error("Expected a Slack input");
  }
  return input.userMessage.parts.filter((part) => {
    return part.type === "file";
  });
}

async function slackDelivery(
  teamId: string,
  event: Record<string, unknown>,
  eventId = `Ev${randomUUID().replaceAll("-", "")}`,
  retry?: number,
) {
  const body = JSON.stringify({
    type: "event_callback",
    team_id: teamId,
    event_id: eventId,
    event,
  });
  await accept(
    setupApp({ context, routes: slackEventsRoutes })(slackEventsContract).post({
      body,
      extraHeaders: {
        "content-type": "application/json",
        ...integrations.signedSlackIngressHeaders(body),
        ...(retry === undefined ? {} : { "x-slack-retry-num": String(retry) }),
      },
    }),
    [200],
  );
  await flushWaitUntilForTest();
}

async function slackInbox(
  options: {
    readonly removeHome?: boolean;
    readonly external?: boolean;
    readonly actor?: ApiTestUser;
  } = {},
) {
  const owner = await publicChatActor(context, {
    actor: options.actor,
    restoreEnvironment: () => {
      context.mocks.slack.chat.postMessage.mockResolvedValue({
        ok: true,
        ts: "1710000000.000001",
        channel: "C_BDD_PUBLIC",
      });
      context.mocks.slack.chat.getPermalink.mockResolvedValue({
        ok: true,
        permalink: "https://vm0.slack.com/archives/CBdd/p1710000000000001",
      });
      context.mocks.slack.apiCall.mockResolvedValue({ ok: true });
    },
  });
  integrations.configureSlackAppMocks();
  const home = await integrations.installSlackWorkspace(owner.actor);
  const other = options.external
    ? await integrations.installSlackWorkspace(bdd.user())
    : null;
  if (options.removeHome) {
    await slackDelivery(home.teamId, { type: "app_uninstalled" });
  }
  const target = other ?? home;
  const slackUserId = home.installerSlackUserId;
  mockSlackIdentityLookup(context, {
    id: slackUserId,
    team_id: home.teamId,
    real_name: "Slack User",
    profile: { display_name: "Slack User", email: owner.actor.email },
  });
  let channelMembers = [target.botUserId, slackUserId];
  server.use(
    http.get("https://slack.com/api/conversations.members", () => {
      return HttpResponse.json({ ok: true, members: channelMembers });
    }),
    http.get("https://slack.com/api/conversations.info", ({ request }) => {
      return HttpResponse.json({
        ok: true,
        channel: { id: new URL(request.url).searchParams.get("channel") },
      });
    }),
    http.get("https://slack.com/api/users.conversations", () => {
      return HttpResponse.json({
        ok: true,
        channels: [{ id: "C_CODEX_TIER" }],
      });
    }),
  );
  function leaveChannel() {
    channelMembers = [target.botUserId];
  }
  runs.acceptStorageDownloads();
  integrations.acceptSlackSessionHistoryDownloads();
  await flushWaitUntilForTest();
  integrations.clearSlackCallHistory();
  session(owner.actor);

  const stamp = Math.floor(now() / 1000);
  function ts(offset: number) {
    return `${stamp + offset}.000001`;
  }
  function mention(
    text: string,
    offset = 1,
    channel = "C_BDD_PUBLIC",
    threadTs?: string,
  ) {
    return {
      type: "app_mention",
      user: slackUserId,
      channel,
      text: `<@${target.botUserId}> ${text}`.trim(),
      ts: ts(offset),
      ...(threadTs ? { thread_ts: threadTs } : {}),
    };
  }
  function dm(text: string, offset: number, threadTs?: string) {
    return {
      type: "message",
      channel_type: "im",
      channel: "D_BDD_PUBLIC",
      user: slackUserId,
      text,
      ts: ts(offset),
      ...(threadTs ? { thread_ts: threadTs } : {}),
    };
  }
  function stop(
    channel: string,
    threadTs: string,
    offset: number,
    user = slackUserId,
  ) {
    return {
      type: "agent_session_stopped",
      channel,
      thread_ts: threadTs,
      user,
      event_ts: ts(offset),
    };
  }
  async function receive(event: Record<string, unknown>) {
    return await owner.run(async () => {
      await slackDelivery(target.teamId, event);
      const execution = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(execution.runId, execution.sandboxToken);
      return execution;
    });
  }
  return {
    owner,
    home,
    target,
    slackUserId,
    ts,
    mention,
    dm,
    stop,
    receive,
    leaveChannel,
  };
}

async function reply(execution: RunnerExecutionInput, text: string) {
  const headers = { authorization: `Bearer ${execution.sandboxToken}` };
  await callbacks.requestAgentEvents(
    {
      runId: execution.runId,
      events: [
        {
          type: "assistant",
          sequenceNumber: 1,
          message: { content: [{ type: "text", text }] },
        },
      ],
    },
    headers,
    [200],
  );
  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: 0,
      completion: {},
      lastEventSequence: 1,
    },
    headers,
    [200],
  );
  await flushWaitUntilForTest();
}

function outboundSlack() {
  return context.mocks.slack.chat.postMessage.mock.calls.map(([arg]) => {
    return arg;
  });
}

function slackThreadStatuses() {
  return context.mocks.slack.apiCall.mock.calls
    .filter(([method]) => {
      return method === "agents.sessions.setStatus";
    })
    .map(([, args]) => {
      return args;
    });
}

async function connectCodex(
  actor: ApiTestUser,
  tier: "priority" | null = null,
) {
  mockCodexDeviceAuthProvider();
  const auth = createAuthDeviceApiActions(context);
  const started = await auth.requestCodexStart(actor, "personal", [200], {
    mode: "add",
  });
  if (started.status !== 200) {
    throw new Error("Expected a real Codex device sign-in");
  }
  await auth.requestCodexComplete(actor, started.body.sessionToken, [200]);
  await integrations.updateUserModelPreference(actor, "gpt-6-astra", tier);
}

async function telegramInbox() {
  const botToken = `9876543210:${randomUUID()}`;
  const webhookSecret = randomUUID();
  mockEnv("TELEGRAM_OFFICIAL_BOT_TOKEN", botToken);
  mockEnv("TELEGRAM_OFFICIAL_BOT_USERNAME", "official_okou_bot");
  mockEnv("TELEGRAM_OFFICIAL_WEBHOOK_SECRET", webhookSecret);
  mockEnv("APP_URL", "https://app.okou.ai");

  const owner = createPublicTelegramActor(context);
  const telegramUser = randomInt(10_000, 2_000_000_000);
  const messages: { text: string; raw: unknown }[] = [];
  const telegramReply = object({ text: string() });
  server.use(
    http.post(
      "https://api.telegram.org/:bot/sendMessage",
      async ({ request }) => {
        const raw: unknown = await request.json();
        messages.push({ ...telegramReply.parse(raw), raw });
        return HttpResponse.json({
          ok: true,
          result: {
            message_id: messages.length,
            date: Math.floor(now() / 1000),
            chat: { id: telegramUser, type: "private" },
          },
        });
      },
    ),
    http.post("https://api.telegram.org/:bot/sendChatAction", () => {
      return HttpResponse.json({ ok: true, result: true });
    }),
  );
  const runnerGroup = await runs.configureRunnerGroup();
  await owner.onboard();
  await owner.run(async () => {
    await runs.grantProEntitlement(owner.actor);
    await integrations.configureNativeSubscriptionModels(owner.actor);
    await integrations.updateUserModelPreference(
      owner.actor,
      "gpt-6-astra",
      "priority",
    );
  });
  await owner.link(String(telegramUser));
  messages.length = 0;
  async function receive(text: string) {
    return await owner.run(async () => {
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
              chat: { id: telegramUser, type: "private", first_name: "BDD" },
              from: { id: telegramUser, is_bot: false, first_name: "BDD" },
              text,
            },
          },
          extraHeaders: { "x-telegram-bot-api-secret-token": webhookSecret },
        }),
        [200],
      );
      expect(delivered.body).toBe("OK");
      const execution = await runs.nextReceivedExecution(runnerGroup);
      owner.rememberExecution(execution.runId, execution.sandboxToken);
      return execution;
    });
  }
  return { owner, telegramUser, messages, receive };
}

describe("Slack and Telegram conversations through provider entry points", () => {
  it(
    "integrations.bdd-006 attributes a mention with a shared Slack user ID to its verified workspace only",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const peer = bdd.user();
      await integrations.installSlackWorkspace(peer, {
        installerSlackUserId: inbox.slackUserId,
      });
      mockSlackIdentityLookup(context, {
        id: inbox.slackUserId,
        team_id: inbox.home.teamId,
        real_name: "Slack User",
        profile: { display_name: "Slack User", email: inbox.owner.actor.email },
      });
      session(inbox.owner.actor);
      const execution = await inbox.receive(
        inbox.mention("Show me only my release notes"),
      );
      expect(execution.prompt).toContain("Show me only my release notes");
      expect(runs.receivedDispatches(inbox.owner.runnerGroup)).toHaveLength(1);
      await expect(
        runs.readThreadRunOutcome(
          inbox.owner.actor,
          threadOf(execution),
          execution.runId,
        ),
      ).resolves.toMatchObject({ status: "running" });
      const peerThreads = await threadEvents(peer);
      expect(
        peerThreads.filter((event) => {
          return event.kind === "created";
        }),
      ).toStrictEqual([]);
    },
  );

  it(
    "integrations.bdd-008 limits an external Slack Run to its original input channel after uninstall",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox({ external: true, removeHome: true });
      const channel = "C_EXT_OWNER";
      const root = inbox.mention(
        "Reply to the original customer thread",
        1,
        channel,
      );
      const execution = await inbox.receive(root);
      const token = okouTokenFromExecution(execution);
      const send = {
        channel,
        threadTs: root.ts,
        text: "Reply scoped to the customer thread",
      };
      const allowed = await integrations.requestSendSlackMessageAsRun(
        token,
        send,
        [200],
      );
      expect(allowed.body).toMatchObject({ ok: true });
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel,
          thread_ts: root.ts,
          text: expect.stringContaining(send.text),
        }),
      );
      const successfulPosts = outboundSlack().length;
      await integrations.requestSendSlackMessageAsRun(
        token,
        { channel: "C_OTHER_CUSTOMER", text: "Do not deliver" },
        [404],
      );
      for (const user of [uniqueSlackUserId(), "me"]) {
        await integrations.requestSendSlackMessageAsRun(
          token,
          { user, text: "Do not deliver" },
          [404],
        );
      }
      await integrations.requestSendSlackMessage(
        inbox.owner.actor,
        send,
        [404],
      );
      await accept(
        setupApp({ context, routes: integrationsSlackReadRoutes })(
          integrationsSlackReadContract,
        ).history({
          headers: { authorization: `Bearer ${token}` },
          query: { channel: "CHOMEONLY" },
        }),
        [404],
      );
      expect(outboundSlack()).toHaveLength(successfulPosts);
    },
  );

  it(
    "integrations.bdd-010 withdraws external channel access when the initiating member leaves",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox({ external: true });
      const channel = "C_RETURNED_ACCESS";
      const execution = await inbox.receive(
        inbox.mention("Follow up in this shared thread", 1, channel),
      );
      inbox.leaveChannel();
      const initialPosts = outboundSlack().length;
      await integrations.requestSendSlackMessageAsRun(
        okouTokenFromExecution(execution),
        { channel, text: "This must stay private" },
        [404],
      );
      expect(outboundSlack()).toHaveLength(initialPosts);
    },
  );

  it(
    "integrations.bdd-019 (1/2) routes an external Slack mention and replies as the connected member",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox({ external: true, removeHome: true });
      const root = inbox.mention("Use my connected Okou account");
      const execution = await inbox.receive(root);
      expect(execution.prompt).toContain("Use my connected Okou account");
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(execution),
            execution.runId,
          )
        ).status,
      ).toBe("running");
      expect(slackThreadStatuses()).toContainEqual(
        expect.objectContaining({
          status: expect.stringContaining("processing"),
        }),
      );

      await reply(execution, "Connected workspace reply");
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: root.channel,
          thread_ts: root.ts,
          text: "Connected workspace reply",
        }),
      );
    },
  );

  it(
    "integrations.bdd-019 (2/2) stops the connected member's external Slack Run",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox({ external: true, removeHome: true });
      const root = inbox.mention("Start an external request I can stop");
      const execution = await inbox.receive(root);
      await slackDelivery(
        inbox.target.teamId,
        inbox.stop(root.channel, root.ts, 2),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(execution),
            execution.runId,
          )
        ).status,
      ).toBe("cancelled");
      expect(slackThreadStatuses().at(-1)).toMatchObject({ status: "active" });
    },
  );

  it("keeps Slack attachments in message order and reuses the private file on redelivery", async () => {
    const inbox = await slackInbox();
    installSharedThreadStorage(context);
    const files = ["red", "blue", "green", "yellow", "purple"].map(
      (name, index) => {
        return {
          id: "FNOTES" + index,
          name: name + ".txt",
          mimetype: "text/plain",
          size: name.length,
          url_private_download: "https://files.slack.com/files/" + name,
        };
      },
    );
    server.use(
      http.get("https://files.slack.com/files/:name", ({ params }) => {
        const name = String(params.name);
        return new HttpResponse(name, {
          headers: {
            "content-type": "text/plain",
            "content-length": String(name.length),
          },
        });
      }),
    );
    const first = await inbox.receive({
      ...inbox.mention("Read these notes"),
      files,
    });
    const stored = await slackInputFiles(inbox.owner.actor, first);
    expect(
      stored.map((file) => {
        return file.filenameSnapshot;
      }),
    ).toStrictEqual(
      files.map((file) => {
        return file.name;
      }),
    );
    for (const file of stored) {
      const attachment = await chat.resolveWebFileUrl(
        inbox.owner.actor,
        file.fileId,
      );
      expect(attachment.publicUrl).toBeNull();
      const response = await fetch(attachment.url);
      expect(response.status).toBe(200);
      await expect(response.text()).resolves.toBe(
        file.filenameSnapshot.replace(".txt", ""),
      );
    }
    await reply(first, "I read the notes.");
    server.use(
      http.get("https://files.slack.com/files/:name", () => {
        return new HttpResponse(null, { status: 403 });
      }),
    );
    const second = await inbox.receive({
      ...inbox.mention("Read them again", 2),
      files,
    });
    await expect(
      slackInputFiles(inbox.owner.actor, second),
    ).resolves.toStrictEqual(stored);
    await reply(second, "I still have the notes.");
  });

  it("makes only complete Slack downloads available alongside a large streamed file", async () => {
    const inbox = await slackInbox();
    const storage = installDurableUserExportStorage(context, {
      prefixes: ["private-artifacts/"],
    });
    // A distinct tail detects a missing part or reuse of the first part's bytes.
    const large = new Uint8Array(5 * 1024 * 1024 + 17).fill(97);
    large.fill(98, large.length - 17);
    const downloads = [
      { name: "empty", body: new Uint8Array(), length: undefined },
      { name: "short", body: new Uint8Array(10), length: 11 },
      { name: "long", body: new Uint8Array(12), length: 11 },
      {
        name: "oversized",
        body: new Uint8Array(1),
        length: 100 * 1024 * 1024 + 1,
      },
      { name: "truncated", body: large, length: large.length + 1 },
      { name: "large", body: large, length: undefined },
    ];
    const files = downloads.map(({ name, body, length }, index) => {
      const url = "https://files.slack.com/files/" + name;
      server.use(
        http.get(url, () => {
          return new HttpResponse(
            new ReadableStream<Uint8Array>({
              start(controller) {
                // Each provider chunk should own only its bytes when MSW
                // clones the response for its listeners.
                for (let offset = 0; offset < body.length; offset += 65_535) {
                  controller.enqueue(body.slice(offset, offset + 65_535));
                }
                controller.close();
              },
            }),
            {
              headers: {
                "content-type": "text/plain",
                ...(length === undefined
                  ? {}
                  : { "content-length": String(length) }),
              },
            },
          );
        }),
      );
      return {
        id: "FSTREAM" + index,
        name: name + ".txt",
        mimetype: "text/plain",
        url_private_download: url,
      };
    });
    const execution = await inbox.receive({
      ...inbox.mention("Read the complete attachment"),
      files,
    });
    const stored = await slackInputFiles(inbox.owner.actor, execution);
    expect(
      stored.map((file) => {
        return file.filenameSnapshot;
      }),
    ).toStrictEqual(
      files.map((file) => {
        return file.name;
      }),
    );
    for (const file of stored.slice(0, -1)) {
      await expect(
        chat.requestWebFileUrl(inbox.owner.actor, file.fileId, [404]),
      ).resolves.toMatchObject({ status: 404 });
    }
    const attachment = await chat.resolveWebFileUrl(
      inbox.owner.actor,
      stored.at(-1)!.fileId,
    );
    expect(attachment.publicUrl).toBeNull();
    expect(storage.download(attachment.url).equals(large)).toBeTruthy();
    await reply(execution, "I read the complete attachment.");
  });

  it("keeps repeated Slack file references private when a sibling download fails", async () => {
    const inbox = await slackInbox();
    installSharedThreadStorage(context);
    const file = {
      id: "FSHARED",
      name: "shared.txt",
      mimetype: "text/plain",
      size: 6,
      url_private_download: "https://files.slack.com/files/shared",
    };
    const failed = {
      ...file,
      id: "FEXPIRED",
      name: "expired.txt",
      url_private_download: "https://files.slack.com/files/expired",
    };
    server.use(
      http.get(file.url_private_download, () => {
        return new HttpResponse("shared", {
          headers: { "content-type": "text/plain" },
        });
      }),
      http.get(failed.url_private_download, () => {
        return new HttpResponse(null, { status: 403 });
      }),
    );
    const execution = await inbox.receive({
      ...inbox.mention("Check the available files"),
      files: [file, failed, file],
    });
    const files = await slackInputFiles(inbox.owner.actor, execution);
    expect(
      files.map((part) => {
        return part.filenameSnapshot;
      }),
    ).toStrictEqual(["shared.txt", "expired.txt", "shared.txt"]);
    expect(files[0]?.fileId).toBe(files[2]?.fileId);
    await expect(
      chat.requestWebFileUrl(inbox.owner.actor, files[1]!.fileId, [404]),
    ).resolves.toMatchObject({ status: 404 });
    const url = await chat.resolveWebFileUrl(
      inbox.owner.actor,
      files[0]!.fileId,
    );
    expect(url.publicUrl).toBeNull();
    const response = await fetch(url.url);
    await expect(response.text()).resolves.toBe("shared");
    await reply(execution, "I read the available file.");
  });

  it(
    "integrations.bdd-024 preserves Slack thread context for a mention with no additional text",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const original =
        "This article is still broken: https://example.test/article";
      const picture = {
        id: "F_ARTICLE_SCREENSHOT",
        name: "article.png",
        mimetype: "image/png",
        url_private: "https://files.slack.com/article.png",
      };
      context.mocks.slack.conversations.replies.mockResolvedValue({
        ok: true,
        messages: [
          {
            type: "message",
            user: inbox.slackUserId,
            ts: inbox.ts(1),
            text: original,
            files: [picture],
          },
        ],
      });
      const execution = await inbox.receive(
        inbox.mention("", 2, "C_SLACK_ARTICLE", inbox.ts(1)),
      );
      expect(
        execution.prompt.endsWith(`@Slack User (${inbox.home.botUserId})`),
      ).toBeTruthy();
      expect(execution.prompt).toContain("# Slack Thread Context");
      expect(execution.prompt).toContain("RELATIVE_INDEX: -1");
      expect(execution.prompt).toContain(original);
      expect(execution.appendSystemPrompt).not.toContain(original);
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).not.toContain(
        original,
      );
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
        inbox.slackUserId,
      );
      expect(execution.prompt).toContain(inbox.owner.actor.email);
      expect(execution.prompt).toContain("[ID] F_ARTICLE_SCREENSHOT");
      expect(execution.prompt).toContain(
        "[Slack file] article.png (image/png)",
      );
      await reply(execution, "I found the broken article");
    },
  );

  it(
    "integrations.bdd-025 admits one Run for a signed Slack retry and preserves same-name mentions",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const mentioned = [uniqueSlackUserId(), uniqueSlackUserId()];
      for (const id of mentioned) {
        mockSlackIdentityLookup(context, {
          id,
          team_id: inbox.home.teamId,
          real_name: "Slack User",
          profile: { display_name: "Slack User" },
        });
      }
      const root = inbox.mention(
        `Admit this event once with <@${mentioned[0]}> and <@${mentioned[1]}>`,
      );
      const eventId = `EvRetry${randomUUID()}`;
      await inbox.owner.run(async () => {
        await slackDelivery(inbox.home.teamId, root, eventId);
        for (const retry of [1, 2, 3]) {
          await slackDelivery(inbox.home.teamId, root, eventId, retry);
        }
      });
      const execution = await runs.nextReceivedExecution(
        inbox.owner.runnerGroup,
      );
      inbox.owner.rememberExecution(execution.runId, execution.sandboxToken);
      for (const id of mentioned) {
        expect(execution.prompt).toContain(`@Slack User (${id})`);
      }
      expect(runs.receivedDispatches(inbox.owner.runnerGroup)).toHaveLength(1);
      const threadId = threadOf(execution);
      const listed = await threadEvents(inbox.owner.actor);
      expect(
        listed.filter((event) => {
          return event.kind === "created" && event.chatThreadId === threadId;
        }),
      ).toHaveLength(1);
      const events = await readProjectedChatEvents(context, {
        threadId,
        headers: session(inbox.owner.actor),
      });
      expect(
        events.filter((event) => {
          return (
            event.eventType === "input.prompt" &&
            event.runId === execution.runId
          );
        }),
      ).toHaveLength(1);
      await reply(execution, "Received once");
    },
  );

  it(
    "integrations.bdd-030 resumes the main Slack DM with its previous native session",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const first = await inbox.receive(inbox.dm("Remember this project", 1));
      expect(first.continueSession).toBeFalsy();
      await reply(first, "I saved the project name");
      const dm = inbox.dm("Continue the main conversation", 2);
      const second = await inbox.receive(dm);
      expect(second.continueSession).toBeTruthy();
      await reply(second, "Returned main Slack DM answer");
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: dm.channel,
          thread_ts: dm.ts,
          text: "Returned main Slack DM answer",
        }),
      );
    },
  );

  it(
    "integrations.bdd-032 (1/2) starts a Slack DM thread without inheriting the main native session",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const main = inbox.dm("Main DM context", 1);
      const first = await inbox.receive(main);
      expect(first.continueSession).toBeFalsy();
      await reply(first, "Ready to help with the project");
      const fork = await inbox.receive(
        inbox.dm("Discuss a separate topic", 2, main.ts),
      );
      expect(fork.continueSession).toBeFalsy();
      expect(threadOf(fork)).not.toBe(threadOf(first));
    },
  );

  it(
    "integrations.bdd-032 (2/2) resumes the native session of an existing Slack DM branch",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const threadTs = inbox.ts(1);
      const first = await inbox.receive(
        inbox.dm("Start this DM branch", 2, threadTs),
      );
      await callbacks.requestAgentComplete(
        {
          runId: first.runId,
          exitCode: 0,
          completion: {},
        },
        { authorization: `Bearer ${first.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      const next = await inbox.receive(
        inbox.dm("Continue the separate topic", 3, threadTs),
      );
      expect(next.continueSession).toBeTruthy();
      expect(threadOf(next)).toBe(threadOf(first));
    },
  );

  it(
    "integrations.bdd-033 (1/3) discards a queued Slack input when the initiating member stops the thread",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const root = inbox.mention("Stop this slow request", 1, "C_STOP_A");
      const first = await inbox.receive(root);
      await inbox.owner.run(() => {
        return slackDelivery(
          inbox.home.teamId,
          inbox.mention("Queued follow-up", 2, root.channel, root.ts),
        );
      });
      await slackDelivery(
        inbox.home.teamId,
        inbox.stop(root.channel, root.ts, 3),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(first),
            first.runId,
          )
        ).status,
      ).toBe("cancelled");
      const events = await readProjectedChatEvents(context, {
        threadId: threadOf(first),
        headers: session(inbox.owner.actor),
      });
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "control.revoke",
          revokesEventId: expect.any(String),
        }),
      );
      expect(
        outboundSlack().filter((post) => {
          return JSON.stringify(post).includes("Run cancelled");
        }),
      ).toHaveLength(1);
    },
  );

  it(
    "integrations.bdd-033 (2/3) leaves a separate Slack thread running when the sender stops another thread",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const root = inbox.mention("Stop this separate request", 1, "C_STOP_A");
      const first = await inbox.receive(root);
      const independent = await inbox.receive(
        inbox.mention("Keep this separate request running", 2, "C_STOP_B"),
      );
      await slackDelivery(
        inbox.home.teamId,
        inbox.stop(root.channel, root.ts, 3),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(first),
            first.runId,
          )
        ).status,
      ).toBe("cancelled");
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(independent),
            independent.runId,
          )
        ).status,
      ).toBe("running");
    },
  );

  it(
    "integrations.bdd-033 (3/3) leaves a newer Slack Run active when an earlier Stop is redelivered",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const original = inbox.mention("Start a cancellable request");
      const first = await inbox.receive(original);
      const stop = inbox.stop(original.channel, original.ts, 2);
      const deliveryId = `EvOldStop${randomUUID()}`;
      await slackDelivery(inbox.home.teamId, stop, deliveryId);
      await callbacks.requestAgentComplete(
        { runId: first.runId, exitCode: 137, error: "Run cancelled" },
        { authorization: `Bearer ${first.sandboxToken}` },
        [200],
      );
      const next = await inbox.receive(
        inbox.mention(
          "Start the replacement request",
          3,
          original.channel,
          original.ts,
        ),
      );
      await slackDelivery(inbox.home.teamId, stop, deliveryId, 1);
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(next),
            next.runId,
          )
        ).status,
      ).toBe("running");
      expect(
        outboundSlack().filter((post) => {
          return JSON.stringify(post).includes("Run cancelled");
        }),
      ).toHaveLength(1);
    },
  );

  it(
    "integrations.bdd-034 lets only the initiating Slack member in the signed workspace stop the Run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const root = inbox.mention("Start a request owned by the sender");
      const execution = await inbox.receive(root);
      const other = uniqueSlackUserId();
      await slackDelivery(
        inbox.home.teamId,
        inbox.stop(root.channel, root.ts, 2, other),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(execution),
            execution.runId,
          )
        ).status,
      ).toBe("running");
      expect(
        JSON.stringify(context.mocks.slack.chat.postEphemeral.mock.calls),
      ).toContain("You can only stop tasks you started");
      await slackDelivery(
        "T_UNRELATED_WORKSPACE",
        inbox.stop(root.channel, root.ts, 3),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(execution),
            execution.runId,
          )
        ).status,
      ).toBe("running");
      await slackDelivery(
        inbox.home.teamId,
        inbox.stop(root.channel, root.ts, 4),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(execution),
            execution.runId,
          )
        ).status,
      ).toBe("cancelled");
      expect(
        outboundSlack().filter((post) => {
          return JSON.stringify(post).includes("Run cancelled");
        }),
      ).toHaveLength(1);
      const cancellation = await runs.readRunnerCancellation(
        execution.sandboxToken,
        execution.runId,
        inbox.owner.runnerGroup,
      );
      expect(cancellation).toMatchObject({
        state: "present",
        mode: "cooperative",
      });
    },
  );

  it(
    "integrations.bdd-040 reports the concurrency limit in the waiting Slack thread",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
      const inbox = await slackInbox();
      await inbox.receive(
        inbox.mention("Occupy the only active run slot", 1, "C_OCCUPIED"),
      );
      mockEnv("APP_URL", "https://app.okou.ai");
      const waiting = inbox.mention(
        "Queue this independent request",
        2,
        "C_WAITING",
      );
      await inbox.owner.run(() => {
        return slackDelivery(inbox.home.teamId, waiting);
      });
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: waiting.channel,
          thread_ts: waiting.ts,
          text: expect.stringContaining("https://app.okou.ai/computers"),
        }),
      );
      const events = await threadEvents(inbox.owner.actor);
      for (const event of events) {
        if (event.kind === "created") {
          await chat.deleteThread(inbox.owner.actor, event.chatThreadId);
        }
      }
      await flushWaitUntilForTest();
    },
  );

  it(
    "integrations.bdd-041 renames the owner's canonical Slack chat while the Run is active",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const prompts: unknown[] = [];
      server.use(
        http.post(OPENROUTER_URL, async ({ request }) => {
          prompts.push(await request.json());
          return openRouterTextResponse("Canonical Slack Title");
        }),
      );
      const execution = await inbox.receive(
        inbox.mention("Title this canonical Slack thread"),
      );
      const threadId = threadOf(execution);
      const state = await runs.readThreadRunOutcome(
        inbox.owner.actor,
        threadId,
        execution.runId,
      );
      expect(state.status).toBe("running");
      const feed = await threadEvents(inbox.owner.actor);
      expect(feed).toContainEqual(
        expect.objectContaining({
          chatThreadId: threadId,
          kind: "renamed",
          title: "Canonical Slack Title",
        }),
      );
      expect(
        prompts.filter((value) => {
          return JSON.stringify(value).includes(
            "Title this canonical Slack thread",
          );
        }),
      ).toHaveLength(1);
      await reply(execution, "The title is visible already");
    },
  );

  it(
    "integrations.bdd-042 launches a Slack thread on its connected model and resumes the same chat",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const root = inbox.mention("Summarize the release checklist");
      const execution = await inbox.receive(root);
      expect(execution.prompt).toContain("Summarize the release checklist");
      expect(execution.cliAgentType).toBe("claude-code");
      expect(executionEnvironment(execution)).toMatchObject({
        OKOU_CURRENT_INTEGRATION: "slack",
      });
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).toContain(
        "Slack User",
      );
      await reply(execution, "Here is the original Slack summary");
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: root.channel,
          thread_ts: root.ts,
          text: "Here is the original Slack summary",
        }),
      );
      const followup = await inbox.receive(
        inbox.mention("Add a rollout detail", 2, root.channel, root.ts),
      );
      expect(followup.continueSession).toBeTruthy();
      expect(threadOf(followup)).toBe(threadOf(execution));
    },
  );

  it(
    "integrations.bdd-043 keeps the pinned Codex model when personal Slack defaults change",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      await inbox.owner.run(() => {
        return connectCodex(inbox.owner.actor);
      });
      const root = inbox.mention("Use my current model");
      const first = await inbox.receive(root);
      expect(first.cliAgentType).toBe("codex");
      expect(executionEnvironment(first).OPENAI_MODEL).toBe("gpt-6-astra");
      await callbacks.requestAgentComplete(
        {
          runId: first.runId,
          exitCode: 0,
          completion: {},
        },
        { authorization: `Bearer ${first.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      await integrations.updateUserModelPreference(
        inbox.owner.actor,
        "claude-fable-5-1",
      );
      const next = await inbox.receive(
        inbox.mention(
          "Continue despite my new default",
          2,
          root.channel,
          root.ts,
        ),
      );
      expect(next.cliAgentType).toBe("codex");
      expect(executionEnvironment(next).OPENAI_MODEL).toBe("gpt-6-astra");
      expect(next.continueSession).toBeTruthy();
    },
  );

  async function seeNewProfilelessSlackChat(directMessage: boolean) {
    integrations.configureSlackAppMocks();
    const actor = bdd.user();
    const workspace = await integrations.installSlackWorkspace(actor);
    session(actor);
    const before = await threadEvents(actor);
    const existing = new Set(
      before.map(({ chatThreadId }) => {
        return chatThreadId;
      }),
    );
    await slackDelivery(workspace.teamId, {
      ...(directMessage
        ? { type: "message", channel_type: "im", channel: "D_WITHOUT_PROFILE" }
        : { type: "app_mention", channel: "C_WITHOUT_PROFILE" }),
      user: workspace.installerSlackUserId,
      text: directMessage
        ? "A private follow-up"
        : `<@${workspace.botUserId}> Check the agenda`,
      ts: "1796000010.000100",
    });
    const events = await threadEvents(actor);
    const created = events.filter((event) => {
      return event.kind === "created" && !existing.has(event.chatThreadId);
    });
    return created;
  }

  it("integrations.bdd-046 (1/2) opens an owner chat for a Slack mention without an Okou profile", async () => {
    await expect(seeNewProfilelessSlackChat(false)).resolves.toHaveLength(1);
  });

  it("integrations.bdd-046 (2/2) opens an owner chat for a Slack DM without an Okou profile", async () => {
    await expect(seeNewProfilelessSlackChat(true)).resolves.toHaveLength(1);
  });

  it(
    "integrations.bdd-053 (1/2) delivers a standard Codex Slack reply without agent-send attribution",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      await inbox.owner.run(() => {
        return connectCodex(inbox.owner.actor);
      });
      const root = inbox.mention(
        "Start with the standard service tier",
        1,
        "C_CODEX_TIER",
      );
      const execution = await inbox.receive(root);
      expect(execution.cliAgentType).toBe("codex");
      expect(
        executionEnvironment(execution).OKOU_CODEX_SERVICE_TIER,
      ).toBeUndefined();
      const text = "Standard service answer";
      await reply(execution, text);
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: root.channel,
          thread_ts: root.ts,
          text,
          blocks: [{ type: "markdown", text }],
        }),
      );
    },
  );

  it(
    "integrations.bdd-053 (2/2) preserves agent-send attribution and the final Fast reply after clearing the tier",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      await inbox.owner.run(() => {
        return connectCodex(inbox.owner.actor, "priority");
      });
      const root = inbox.mention("Use my faster default", 1, "C_CODEX_TIER");
      const execution = await inbox.receive(root);
      expect(execution.cliAgentType).toBe("codex");
      expect(executionEnvironment(execution).OKOU_CODEX_SERVICE_TIER).toBe(
        "fast",
      );
      const text = "Agent initiated update";
      await integrations.requestSendSlackMessageAsRun(
        okouTokenFromExecution(execution),
        {
          channel: root.channel,
          threadTs: root.ts,
          text,
        },
        [200],
      );
      expect(JSON.stringify(outboundSlack())).toContain(
        `Triggered by <@${inbox.slackUserId}>`,
      );
      await chat.updateThreadModelSelection(
        inbox.owner.actor,
        threadOf(execution),
        "gpt-6-astra",
        { codexServiceTier: null },
      );
      const final = "Fast service answer";
      await reply(execution, final);
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: root.channel,
          thread_ts: root.ts,
          text: final,
          blocks: [{ type: "markdown", text: final }],
        }),
      );
    },
  );

  it.each([
    { staff: true, muted: false, archived: false },
    { staff: false, muted: false, archived: true },
    { staff: true, muted: true, archived: true },
  ])(
    "keeps Slack follow-ups read and sets archived=$archived for staff=$staff, muted=$muted",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async ({ staff, muted, archived }) => {
      const actor = bdd.user(
        staff ? { orgId: createUniqueStaffOrgIdFixture() } : {},
      );
      const inbox = await slackInbox({ actor });
      const first = await inbox.receive(inbox.dm("Track the launch", 1));
      await reply(first, "The launch has started");
      const threadId = threadOf(first);
      if (muted) {
        await chat.requestSetThreadMuted(actor, threadId, true, [204]);
      }
      await chat.requestSetThreadArchived(actor, threadId, true, [204]);

      const next = await inbox.receive(inbox.dm("How did the launch go?", 2));
      expect(threadOf(next)).toBe(threadId);
      await reply(next, "The launch is complete");

      await expect(
        chat.readThreadMetadata(actor, threadId),
      ).resolves.toMatchObject({
        archived,
        muted,
      });
      const feed = await threadEvents(actor);
      expect(
        feed.filter((event) => {
          return event.chatThreadId === threadId && event.kind === "unarchived";
        }),
      ).toHaveLength(archived ? 0 : 1);
      await expect(chat.listUnreadChatThreadIds(actor)).resolves.not.toContain(
        threadId,
      );
    },
  );

  it(
    "integrations.bdd-054 (1/2) posts a completed Runner reply to Slack with a single matching markdown block",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      inbox.owner.ownsFeatureSwitches();
      await createAuthDeviceSupportApi(context).updateFeatureSwitches(
        inbox.owner.actor,
        { [FeatureSwitchKey.MarkdownHtmlPreview]: true },
      );
      const root = inbox.mention("Write a plain text status update");
      const execution = await inbox.receive(root);
      expect(execution.appendSystemPrompt).not.toContain("html-preview");
      expect(execution.platformEnvironment.OKOU_RUN_CONTEXT).not.toContain(
        "html-preview",
      );
      const text = "The checklist is ready to review";
      await reply(execution, text);
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: root.channel,
          thread_ts: root.ts,
          text,
          blocks: [{ type: "markdown", text }],
        }),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(execution),
            execution.runId,
          )
        ).status,
      ).toBe("completed");
    },
  );

  it(
    "integrations.bdd-054 (2/2) keeps a Slack Run completed when the provider rejects its final reply",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await slackInbox();
      const root = inbox.mention(
        "Write a reply for a disappearing Slack channel",
      );
      const execution = await inbox.receive(root);
      context.mocks.slack.chat.postMessage.mockRejectedValueOnce(
        Object.assign(new Error("Slack channel_not_found"), {
          code: "slack_webapi_platform_error",
          data: { ok: false, error: "channel_not_found" },
        }),
      );
      const text = "Reply attempted after the channel closed";
      await reply(execution, text);
      expect(outboundSlack()).toContainEqual(
        expect.objectContaining({
          channel: root.channel,
          thread_ts: root.ts,
          text,
        }),
      );
      expect(
        (
          await runs.readThreadRunOutcome(
            inbox.owner.actor,
            threadOf(execution),
            execution.runId,
          )
        ).status,
      ).toBe("completed");
    },
  );

  it(
    "integrations.bdd-057 sends a Telegram billing recovery link and reopens the chat for an opted-in user",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await telegramInbox();
      const execution = await inbox.receive("Finish this task");
      const { actor } = inbox.owner;
      const threadId = threadOf(execution);
      await chat.requestSetThreadArchived(actor, threadId, true, [204]);
      inbox.owner.ownsFeatureSwitches();
      await createAuthDeviceSupportApi(context).updateFeatureSwitches(actor, {
        [FeatureSwitchKey.UnarchiveIntegrationReplies]: true,
      });
      await callbacks.requestAgentComplete(
        {
          runId: execution.runId,
          exitCode: 1,
          failureReason: "insufficient_credits",
        },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      expect(JSON.stringify(inbox.messages.at(-1)?.raw)).toContain(
        "/?settings=billing",
      );
      await expect(
        chat.readThreadMetadata(actor, threadId),
      ).resolves.toMatchObject({
        archived: false,
      });
      expect(
        (await runs.readThreadRunOutcome(actor, threadId, execution.runId))
          .status,
      ).toBe("failed");
    },
  );

  it(
    "integrations.bdd-058 keeps Telegram outbound attribution and sends one final reply after a preference change",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await telegramInbox();
      const execution = await inbox.receive("Send me the status of this task");
      expect(execution.cliAgentType).toBe("codex");
      expect(executionEnvironment(execution).OKOU_CODEX_SERVICE_TIER).toBe(
        "fast",
      );
      const sent = await integrations.requestSendTelegramMessageAsRun(
        okouTokenFromExecution(execution),
        {
          botId: OFFICIAL_TELEGRAM_BOT_ID,
          chatId: String(inbox.telegramUser),
          text: "agent-initiated message",
        },
        [200],
      );
      expect(sent.body).toMatchObject({ ok: true });
      expect(inbox.messages.at(-1)?.text).toContain("agent-initiated message");
      expect(inbox.messages.at(-1)?.text).toContain(
        `tg://user?id=${inbox.telegramUser}`,
      );
      await integrations.updateUserModelPreference(
        inbox.owner.actor,
        "gpt-6-astra",
      );
      await reply(execution, "Telegram final reply");
      expect(
        inbox.messages.filter(({ text }) => {
          return text === "Telegram final reply";
        }),
      ).toHaveLength(1);
    },
  );

  it("integrations.bdd-052 posts a threaded Upgrade to Pro Slack DM reply and toggles DM status when the workspace has no spendable credits", async () => {
    mockOptionalEnv("OPENROUTER_API_KEY", "bdd-slack-052-key");
    const actor = bdd.user();
    await bdd.completeOnboarding(actor);
    integrations.configureSlackAppMocks();
    context.mocks.slack.chat.postMessage.mockResolvedValue({
      ok: true,
      ts: "1710000000.000052",
      channel: "D_BDD_052",
    });
    context.mocks.slack.apiCall.mockResolvedValue({ ok: true });
    const home = await integrations.installSlackWorkspace(actor);
    mockSlackIdentityLookup(context, {
      id: home.installerSlackUserId,
      team_id: home.teamId,
      real_name: "Slack User",
      profile: { display_name: "Slack User", email: actor.email },
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
      {
        data: [{ publicUserData: { userId: actor.userId }, role: "org:admin" }],
        totalCount: 1,
      },
    );
    await flushWaitUntilForTest();
    integrations.clearSlackCallHistory();

    const dmEvent = {
      type: "message",
      channel_type: "im",
      channel: "D_BDD_052",
      user: home.installerSlackUserId,
      text: "please run something",
      ts: `${Math.floor(now() / 1000) + 1}.000001`,
    };
    await slackDelivery(home.teamId, dmEvent);

    const replies = outboundSlack();
    expect(replies).toHaveLength(1);
    expect(replies[0]).toMatchObject({
      channel: "D_BDD_052",
      thread_ts: dmEvent.ts,
      text: expect.stringContaining("Upgrade to Pro"),
    });
    expect(slackThreadStatuses()).toStrictEqual([
      expect.objectContaining({ status: "processing" }),
      expect.objectContaining({ status: "active" }),
    ]);
  });
});
