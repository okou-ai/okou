import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import { generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { array, number, object, string } from "zod";
import {
  discordInteractionsContract,
  type DiscordComponentInteraction,
} from "@okouai/api-contracts/contracts/discord-interactions";
import { mockEnv } from "../../../lib/env";
import { discordInteractionsRoutes } from "../discord-interactions";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { integrationsDiscordMessageContract } from "@okouai/api-contracts/contracts/integrations-discord-message";
import { integrationsDiscordContract } from "@okouai/api-contracts/contracts/integrations-discord";
import { integrationsDiscordMessageRoutes } from "../integrations-discord-message";
import { integrationsDiscordRoutes } from "../integrations-discord";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createMiscRoutesApi } from "./helpers/api-bdd-misc";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import {
  removePublicDiscordBinding,
  mockDiscordMemberships,
  mockDiscordApplication,
  uniqueDiscordSnowflake,
} from "./helpers/discord";
import {
  discordChatThreads,
  discordMessageForTest,
  mockDiscordProvider,
  postDiscordMessage,
  setupConnectedDiscordActor,
  type ConnectedDiscordActor,
} from "./helpers/discord-fixture";
import { createFixtureTracker } from "./helpers/route-test";

const context = testContext();
const runs = createRunsApi(context);
const misc = createMiscRoutesApi(context);
const webhooks = createWebhookCallbackApi(context);
const trackDiscordFixture = createFixtureTracker(
  async (fixture: { actor: ConnectedDiscordActor; deleted: boolean }) => {
    if (!fixture.deleted) {
      mockDiscordMemberships(context, [fixture.actor]);
      await removePublicDiscordBinding(context, fixture.actor.fixture);
    }
  },
);

async function startDiscordRun(
  options: {
    readonly channelType?: "channel" | "thread" | "dm";
    readonly configureProvider?: (
      provider: ReturnType<typeof mockDiscordProvider>,
    ) => void;
  } = {},
) {
  const fixture = await trackDiscordFixture(
    setupConnectedDiscordActor(context).then((actor) => {
      return { actor, deleted: false };
    }),
  );
  const { actor } = fixture;
  runs.acceptTelemetryIngest();
  const provider = mockDiscordProvider(actor);
  options.configureProvider?.(provider);
  const channelId =
    options.channelType === "channel"
      ? provider.guildChannelId
      : options.channelType === "dm"
        ? provider.dmChannelId
        : provider.createThread(uniqueDiscordSnowflake()).id;
  const message = discordMessageForTest(actor, {
    channelId,
    guild: options.channelType !== "dm",
    content: `<@${actor.botUserId}> Finish the Discord task`,
  });
  provider.messages.set(message.id, message);
  await postDiscordMessage(context, message);
  await flushWaitUntilForTest();
  const [thread] = await discordChatThreads(context, actor);
  if (!thread) {
    throw new Error("Discord ingress did not create a canonical chat");
  }
  const events = await readProjectedChatEvents(context, {
    threadId: thread.id,
    headers: { authorization: "Bearer clerk-session" },
  });
  const input = events.find((event) => {
    return event.eventType === "input.prompt" && event.runId !== undefined;
  });
  if (!input?.runId) {
    throw new Error("Discord ingress did not launch a canonical run");
  }
  return {
    actor,
    fixture,
    provider,
    runId: input.runId,
    threadId: thread.id,
    channelId: options.channelType === "channel" ? message.id : channelId,
    sourceChannelId: channelId,
    message,
  };
}

async function readRunExecution(actor: ConnectedDiscordActor, runId: string) {
  await runs.heartbeatRunner(actor.runnerGroup);
  return runs.executionInput(runId);
}

async function completeRun(args: {
  readonly runId: string;
  readonly sandboxToken: string;
  readonly text?: string;
  readonly error?: string;
  readonly failureReason?: string;
}) {
  const headers = { authorization: `Bearer ${args.sandboxToken}` };
  if (args.error !== undefined) {
    await webhooks.requestAgentComplete(
      {
        runId: args.runId,
        exitCode: 1,
        error: args.error,
        ...(args.failureReason ? { failureReason: args.failureReason } : {}),
      },
      headers,
      [200],
    );
    await flushWaitUntilForTest();
    return;
  }
  if (args.text !== undefined) {
    await webhooks.requestAgentEvents(
      {
        runId: args.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 0,
            message: {
              id: `discord-answer-${args.runId}`,
              content: [{ type: "text", text: args.text }],
            },
          },
          { type: "system", sequenceNumber: 1 },
        ],
      },
      headers,
      [200],
    );
  }

  const completion = {
    runId: args.runId,
    exitCode: 0,
    completion: {
      cliAgentType: "claude-code" as const,
      cliAgentSessionId: `discord-session-${args.runId}`,
      cliAgentSessionHistoryDisposition: "native_only" as const,
    },
    ...(args.text === undefined ? {} : { lastEventSequence: 1 }),
  };
  await webhooks.requestAgentComplete(completion, headers, [200]);
  await flushWaitUntilForTest();
  return completion;
}

function sentContents(started: Awaited<ReturnType<typeof startDiscordRun>>) {
  return started.provider.sentMessages.map((message) => {
    return message.content;
  });
}

// A non-moderator member: can view, send, read history and send in threads,
// but lacks MANAGE_THREADS, so a moderator lock closes the thread.
const MEMBER_PERMISSIONS = (
  (1n << 10n) |
  (1n << 11n) |
  (1n << 16n) |
  (1n << 38n)
).toString();

function setThreadState(
  started: Awaited<ReturnType<typeof startDiscordRun>>,
  state: { readonly archived: boolean; readonly locked: boolean },
) {
  const thread = started.provider.channels.get(started.channelId);
  if (!thread?.thread_metadata) {
    throw new Error("Discord ingress did not create a native thread");
  }
  thread.thread_metadata = { ...thread.thread_metadata, ...state };
}

describe("lazy Discord reply threads", () => {
  it.each(["channel", "thread", "dm"] as const)(
    "keeps typing in the source %s and creates a thread only for an actual channel reply",
    async (channelType) => {
      const started = await startDiscordRun({ channelType });
      expect(started.provider.typingChannels).toContain(
        started.sourceChannelId,
      );
      expect(started.provider.channels.has(started.channelId)).toBe(
        channelType !== "channel",
      );
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      mockNow(now() + 9000);
      await webhooks.requestIntegrationHeartbeat(
        "discord",
        { runId: started.runId },
        { authorization: `Bearer ${receivedExecution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      expect(new Set(started.provider.typingChannels)).toStrictEqual(
        new Set([started.sourceChannelId]),
      );
      expect(started.provider.sentMessages).toHaveLength(0);
      expect(started.provider.channels.has(started.channelId)).toBe(
        channelType !== "channel",
      );
      const completion = await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "Ready to deliver.",
      });
      if (!completion) {
        throw new Error("Expected successful completion");
      }
      await webhooks.requestAgentComplete(
        completion,
        { authorization: `Bearer ${receivedExecution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();
      expect(started.provider.channels.has(started.channelId)).toBeTruthy();
      expect(started.provider.sentMessages).toMatchObject([
        {
          channel_id: started.channelId,
          content: expect.stringContaining("Ready to deliver."),
        },
      ]);
    },
  );

  it("delivers the next DM reply once to the moved physical channel", async () => {
    const started = await startDiscordRun({ channelType: "dm" });
    const firstExecution = await readRunExecution(started.actor, started.runId);
    const firstText = "The answer in the original DM.";
    await completeRun({
      runId: started.runId,
      sandboxToken: firstExecution.sandboxToken,
      text: firstText,
    });
    expect(started.provider.sentMessages).toHaveLength(1);
    expect(started.provider.sentMessages[0]).toMatchObject({
      channel_id: started.channelId,
      content: firstText,
    });

    const channelId = uniqueDiscordSnowflake();
    started.provider.channels.set(channelId, {
      id: channelId,
      type: 1,
      recipients: [{ id: started.actor.discordUserId, username: "member" }],
    });
    started.provider.channels.delete(started.channelId);
    const next = discordMessageForTest(started.actor, {
      channelId,
      guild: false,
      content: "Continue the conversation in the moved DM.",
    });
    started.provider.messages.set(next.id, next);
    const receipt = await postDiscordMessage(context, next);
    expect(receipt.body.outcome).toBe("accepted");
    await flushWaitUntilForTest();
    await expect(
      discordChatThreads(context, started.actor),
    ).resolves.toMatchObject([
      { id: started.threadId, selectedModel: "claude-fable-5-1" },
    ]);
    const events = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    const revokedIds = revokedChatEventIds(events);
    const inputs = events
      .filter((event) => {
        return event.eventType === "input.prompt";
      })
      .filter((event) => {
        return !revokedIds.has(event.id);
      });
    expect(inputs).toHaveLength(2);
    const input = inputs.find((event) => {
      return event.userMessage.parts.some((part) => {
        return part.type === "text" && part.text === next.content;
      });
    });
    if (!input?.runId) {
      throw new Error("Expected the moved DM input to launch a run");
    }
    expect(input.runId).not.toBe(started.runId);
    expect(
      input.userMessage.parts.filter((part) => {
        return part.type === "source";
      }),
    ).toStrictEqual([
      {
        type: "source",
        kind: "discord",
        href: `https://discord.com/channels/@me/${channelId}/${next.id}`,
      },
    ]);
    const receivedExecution = await readRunExecution(
      started.actor,
      input.runId,
    );
    expect(receivedExecution.prompt).toBe(next.content);
    const text = "The answer in the moved DM.";
    const completion = await completeRun({
      runId: input.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text,
    });
    if (!completion) {
      throw new Error("Expected successful completion in the moved DM");
    }
    const replies = started.provider.sentMessages.filter((message) => {
      return message.content.includes(text);
    });
    expect(
      replies.map((message) => {
        return { channelId: message.channel_id, content: message.content };
      }),
    ).toStrictEqual([{ channelId, content: text }]);
    const completedEvents = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(completedEvents).toContainEqual(
      expect.objectContaining({
        eventType: "run.completed",
        runId: input.runId,
      }),
    );
    await webhooks.requestAgentComplete(
      completion,
      { authorization: `Bearer ${receivedExecution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    expect(
      started.provider.sentMessages.map((message) => {
        return { channelId: message.channel_id, content: message.content };
      }),
    ).toStrictEqual([
      {
        channelId: started.channelId,
        content: firstText,
      },
      { channelId, content: text },
    ]);
  });

  it("reuses a thread created by the user while the answer is being prepared", async () => {
    const started = await startDiscordRun({ channelType: "channel" });
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    const thread = started.provider.createThread(started.channelId);
    thread.name = "User-created discussion";
    // An existing thread needs neither thread-creation nor parent send permission.
    started.provider.state.everyonePermissions = (
      BigInt(MEMBER_PERMISSIONS) & ~(1n << 11n)
    ).toString();
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "Continue in your thread.",
    });
    expect(started.provider.channels.get(started.channelId)?.name).toBe(
      "User-created discussion",
    );
    expect(started.provider.sentMessages).toMatchObject([
      {
        channel_id: started.channelId,
        content: expect.stringContaining("Continue in your thread."),
      },
    ]);
  });

  it.each(["created concurrently", "create response lost"] as const)(
    "recovers the first reply when the thread is %s",
    async (scenario) => {
      const started = await startDiscordRun({ channelType: "channel" });
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      if (scenario === "created concurrently") {
        server.use(
          http.post(
            `https://discord.com/api/v10/channels/${started.sourceChannelId}/messages/${started.message.id}/threads`,
            () => {
              const thread = started.provider.createThread(started.channelId);
              thread.name = "Created during the race";
              return HttpResponse.json(
                { code: 160_004, message: "Thread already exists" },
                { status: 400 },
              );
            },
          ),
        );
      } else {
        started.provider.state.afterThreadCreated = () => {
          return HttpResponse.error();
        };
      }
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "Recovered reply.",
      });
      expect(started.provider.sentMessages).toMatchObject([
        {
          channel_id: started.channelId,
          content: expect.stringContaining("Recovered reply."),
        },
      ]);
      expect(
        [...started.provider.channels.values()].filter((channel) => {
          return channel.type === 11;
        }),
      ).toHaveLength(1);
    },
  );

  it("retries a rate-limited thread creation before sending the reply once", async () => {
    const started = await startDiscordRun({ channelType: "channel" });
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    server.use(
      http.post(
        `https://discord.com/api/v10/channels/${started.sourceChannelId}/messages/${started.message.id}/threads`,
        () => {
          return HttpResponse.json(
            { message: "Rate limited", retry_after: 0, global: false },
            { status: 429 },
          );
        },
        { once: true },
      ),
    );
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "Created after the rate limit.",
    });
    expect(started.provider.sentMessages).toMatchObject([
      {
        channel_id: started.channelId,
        content: expect.stringContaining("Created after the rate limit."),
      },
    ]);
  });

  it("moves typing and the final reply to the thread opened by an in-run message", async () => {
    const started = await startDiscordRun({ channelType: "channel" });
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    const token = receivedExecution.platformEnvironment.OKOU_TOKEN;
    if (!token) {
      throw new Error("Expected the run's Okou token");
    }
    const delivered = await accept(
      setupApp({ context, routes: integrationsDiscordMessageRoutes })(
        integrationsDiscordMessageContract,
      ).sendMessage({
        headers: { authorization: `Bearer ${token}` },
        body: {
          channelId: started.channelId,
          text: "An update before completion.",
        },
      }),
      [200],
    );
    expect(delivered.body.messages[0]?.channelId).toBe(started.channelId);
    mockNow(now() + 9000);
    await webhooks.requestIntegrationHeartbeat(
      "discord",
      { runId: started.runId },
      { authorization: `Bearer ${receivedExecution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    expect(started.provider.typingChannels.at(-1)).toBe(started.channelId);
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "The final answer.",
    });
    expect(started.provider.sentMessages).toHaveLength(2);
    expect(
      new Set(
        started.provider.sentMessages.map((message) => {
          return message.channel_id;
        }),
      ),
    ).toStrictEqual(new Set([started.channelId]));
  });
});

describe("canonical Discord terminal replies", () => {
  it("recovers a model failure through a private native selector", async () => {
    const started = await startDiscordRun({
      channelType: "dm",
    });
    const execution = await readRunExecution(started.actor, started.runId);
    await completeRun({
      runId: started.runId,
      sandboxToken: execution.sandboxToken,
      error: "Claude verification required",
      failureReason: "account_verification_required",
    });
    const control =
      started.provider.sentMessages.at(-1)?.components?.[0]?.components[0];
    if (!control?.custom_id) {
      throw new Error("Expected a model recovery control on the Discord error");
    }
    const keys = generateKeyPairSync("ed25519");
    mockEnv(
      "DISCORD_PUBLIC_KEY",
      keys.publicKey
        .export({ format: "der", type: "spki" })
        .subarray(-32)
        .toString("hex"),
    );
    const acknowledgements: unknown[] = [];
    const privateMessages: unknown[] = [];
    server.use(
      http.post(
        "https://discord.com/api/v10/interactions/:id/:token/callback",
        async ({ request }) => {
          acknowledgements.push(await request.json());
          return new HttpResponse(null, { status: 204 });
        },
      ),
      http.patch(
        "https://discord.com/api/v10/webhooks/:applicationId/:token/messages/@original",
        async ({ request }) => {
          const message = object({
            content: string(),
            components: array(
              object({
                type: number(),
                components: array(
                  object({
                    type: number(),
                    custom_id: string().optional(),
                    options: array(
                      object({ label: string(), value: string() }),
                    ).optional(),
                  }),
                ),
              }),
            ),
          }).parse(await request.json());
          privateMessages.push(message);
          return HttpResponse.json({
            id: uniqueDiscordSnowflake(),
            channel_id: started.channelId,
            author: {
              id: started.actor.botUserId,
              username: "okou",
              bot: true,
            },
            content: message.content,
            timestamp: new Date(now()).toISOString(),
            attachments: [],
          });
        },
      ),
    );
    async function press(
      data: DiscordComponentInteraction["data"],
      sender = started.actor.discordUserId,
    ) {
      const payload: DiscordComponentInteraction = {
        id: uniqueDiscordSnowflake(),
        application_id: started.actor.botUserId,
        token: randomUUID(),
        type: 3,
        version: 1,
        channel_id: started.channelId,
        user: { id: sender },
        data,
      };
      const body = JSON.stringify(payload);
      const timestamp = String(Math.floor(now() / 1000));
      const signature = sign(
        null,
        Buffer.from(`${timestamp}${body}`),
        keys.privateKey,
      ).toString("hex");
      await accept(
        setupApp({ context, routes: discordInteractionsRoutes })(
          discordInteractionsContract,
        ).post({
          body,
          headers: {
            "content-type": "application/json",
            "x-signature-timestamp": timestamp,
            "x-signature-ed25519": signature,
          },
        }),
        [202],
      );
      await flushWaitUntilForTest();
      return privateMessages.at(-1);
    }
    const denied = await press(
      { component_type: 2, custom_id: control.custom_id },
      uniqueDiscordSnowflake(),
    );
    expect(denied).toMatchObject({
      content: expect.stringContaining("no longer current"),
    });
    const opened = await press({
      component_type: 2,
      custom_id: control.custom_id,
    });
    expect(acknowledgements.at(-1)).toStrictEqual({
      type: 5,
      data: { flags: 64 },
    });
    const picker = object({
      components: array(
        object({
          components: array(
            object({
              custom_id: string().optional(),
              options: array(object({ value: string() })).optional(),
            }),
          ),
        }),
      ),
    }).parse(opened);
    const menu = picker.components[0]?.components[0];
    if (!menu?.custom_id) {
      throw new Error("Expected the private model selector");
    }
    expect(menu.options).toContainEqual({ value: "auto" });
    const typingBeforeRecovery = started.provider.typingChannels.length;
    mockNow(now() + 2000);
    const saved = await press({
      component_type: 3,
      custom_id: menu.custom_id,
      values: ["auto"],
    });
    expect(saved).toMatchObject({
      content: expect.stringContaining("Switched to Auto"),
    });
    expect(
      (
        await createChatFilesBddApi(context).readThreadMetadata(
          started.actor.actor,
          started.threadId,
        )
      ).selectedModel,
    ).toBe("auto");
    const continued = (
      await readProjectedChatEvents(context, {
        threadId: started.threadId,
        headers: { authorization: "Bearer clerk-session" },
      })
    ).find((event) => {
      return (
        event.eventType === "input.prompt" &&
        event.runId &&
        event.runId !== started.runId
      );
    });
    expect(continued).toMatchObject({
      userMessage: {
        parts: expect.arrayContaining([{ type: "text", text: "continue" }]),
      },
    });
    expect(started.provider.typingChannels.length).toBeGreaterThan(
      typingBeforeRecovery,
    );
    const replayed = await press({
      component_type: 3,
      custom_id: menu.custom_id,
      values: ["claude-sonnet-5-5"],
    });
    expect(replayed).toMatchObject({
      content: expect.stringContaining("no longer current"),
    });
    expect(started.provider.sentMessages).toHaveLength(1);
  });

  it("delivers canonical output after a long task to the native thread exactly once", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    mockNow(now() + 16 * 60_000);
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "The Discord task is complete.",
    });
    expect(started.provider.sentMessages).toHaveLength(1);
    expect(started.provider.sentMessages[0]).toMatchObject({
      channel_id: started.channelId,
      content: expect.stringContaining("The Discord task is complete."),
    });
    expect(started.provider.sentMessages[0]?.content).toBe(
      "The Discord task is complete.",
    );
    const events = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "run.completed",
        runId: started.runId,
      }),
    );
  });

  it("keeps canonical completion without sending or replaying a reply when Discord access fails with 502", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    const headers = {
      authorization: `Bearer ${receivedExecution.sandboxToken}`,
    };
    started.provider.state.channelResponse = (channelId) => {
      return channelId === started.channelId
        ? HttpResponse.json({ message: "Bad gateway" }, { status: 502 })
        : undefined;
    };
    await (async () => {
      await webhooks.requestAgentEvents(
        {
          runId: started.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 0,
              message: {
                id: `discord-answer-${started.runId}`,
                content: [
                  {
                    type: "text",
                    text: "The completed reply remains in chat.",
                  },
                ],
              },
            },
            { type: "system", sequenceNumber: 1 },
          ],
        },
        headers,
        [200],
      );
      for (let attempt = 0; attempt < 2; attempt += 1) {
        await webhooks.requestAgentComplete(
          {
            runId: started.runId,
            exitCode: 0,
            lastEventSequence: 1,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: `discord-session-${started.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          headers,
          [200],
        );
        await flushWaitUntilForTest();
        expect(started.provider.sentMessages).toStrictEqual([]);
      }
      const events = await readProjectedChatEvents(context, {
        threadId: started.threadId,
        headers: { authorization: "Bearer clerk-session" },
      });
      expect(
        events.filter((event) => {
          return (
            event.eventType === "run.completed" && event.runId === started.runId
          );
        }),
      ).toHaveLength(1);
    })().finally(() => {
      delete started.provider.state.channelResponse;
    });
  });

  it("delivers a long reply in order to the original destination", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    const text = "A long Discord answer. ".repeat(180);
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text,
    });
    expect(started.provider.sentMessages.length).toBeGreaterThan(1);
    expect(
      new Set(
        started.provider.sentMessages.map((message) => {
          return message.channel_id;
        }),
      ),
    ).toStrictEqual(new Set([started.channelId]));
    expect(sentContents(started).join("")).toBe(text);
  });

  it("delivers the canonical safe run error without exposing the internal failure", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      error: "Discord test execution failed",
    });
    expect(started.provider.sentMessages).toHaveLength(1);
    const events = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    const failed = events.filter((event) => {
      return event.eventType === "run.failed" && event.runId === started.runId;
    });
    expect(failed).toHaveLength(1);
    const canonicalError = failed[0]?.content;
    if (!canonicalError) {
      throw new Error("Discord run failure must have canonical error text");
    }
    expect(started.provider.sentMessages[0]?.content).toContain(canonicalError);
    expect(canonicalError).not.toContain("Discord test execution failed");
    expect(started.provider.sentMessages[0]?.content).not.toContain(
      "Discord test execution failed",
    );
  });

  it("offers billing recovery when a running Discord task runs out of credits", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      error: "Upstream execution stopped",
      failureReason: "insufficient_credits",
    });
    expect(started.provider.sentMessages).toHaveLength(1);
    expect(started.provider.sentMessages[0]?.content).toContain(
      "Insufficient credits",
    );
    expect(started.provider.sentMessages[0]?.content).toContain(
      "/?settings=billing",
    );
  });

  it("delivers cancellation before queued Run dispatch", async () => {
    const started = await startDiscordRun();
    await runs.requestCancelRun(started.actor.actor, started.runId, [200]);
    await flushWaitUntilForTest();
    expect(started.provider.sentMessages).toHaveLength(1);
    expect(started.provider.sentMessages[0]?.content.toLowerCase()).toContain(
      "cancel",
    );
  });

  it("delivers a queued admission failure once without launching another run", async () => {
    const started = await startDiscordRun({});
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    const followup = discordMessageForTest(started.actor, {
      channelId: started.channelId,
      content: `<@${started.actor.botUserId}> Reject this queued follow-up.`,
    });
    started.provider.messages.set(followup.id, followup);
    await postDiscordMessage(context, followup);
    await flushWaitUntilForTest();
    const pending = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    const revokedIds = revokedChatEventIds(pending);
    expect(
      pending.filter((event) => {
        return (
          event.eventType === "input.prompt" &&
          event.runId === undefined &&
          !revokedIds.has(event.id)
        );
      }),
    ).toHaveLength(1);
    await misc.deletePersonalModelProvider(
      started.actor.actor,
      "claude-code-oauth-token",
      [204],
    );
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "The original task finished.",
    });
    const events = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    const rejected = events.filter((event) => {
      return event.eventType === "input.rejected";
    });
    expect(rejected).toHaveLength(1);
    expect(rejected[0]?.runId).toBeUndefined();
    expect(
      new Set(
        events.flatMap((event) => {
          return event.runId === undefined ? [] : [event.runId];
        }),
      ),
    ).toStrictEqual(new Set([started.runId]));
    const errors = events.filter((event) => {
      return event.eventType === "output.error" && event.runId === undefined;
    });
    expect(errors).toHaveLength(1);
    const errorText = errors[0]?.content;
    if (!errorText) {
      throw new Error(
        "Discord admission failure must have canonical error text",
      );
    }
    const notices = started.provider.sentMessages.filter((message) => {
      return message.content.includes(errorText);
    });
    expect(notices).toHaveLength(1);
    expect(notices[0]?.content).toBe(errorText);
  });

  it.each(["binding", "channel", "dm-recipient"] as const)(
    "suppresses a final reply after %s revocation without losing canonical completion",
    async (revocation) => {
      const started = await startDiscordRun(
        revocation === "dm-recipient" ? { channelType: "dm" } : {},
      );
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      if (revocation === "binding") {
        await removePublicDiscordBinding(context, started.actor.fixture);
        started.fixture.deleted = true;
      } else if (revocation === "dm-recipient") {
        started.provider.channels.set(started.channelId, {
          id: started.channelId,
          type: 1,
          recipients: [
            { id: uniqueDiscordSnowflake(), username: "another-user" },
          ],
        });
      } else {
        started.provider.deniedChannels.add(started.channelId);
      }
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "This output belongs to the original user.",
      });
      expect(started.provider.sentMessages).toHaveLength(0);
      const events = await readProjectedChatEvents(context, {
        threadId: started.threadId,
        headers: { authorization: "Bearer clerk-session" },
      });
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "run.completed",
          runId: started.runId,
        }),
      );
    },
  );

  it("delivers the final reply after the thread auto-archives during the run", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    setThreadState(started, { archived: true, locked: false });
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "The archived-thread task is complete.",
    });
    expect(started.provider.sentMessages).toHaveLength(1);
    expect(started.provider.sentMessages[0]).toMatchObject({
      channel_id: started.channelId,
      content: expect.stringContaining("The archived-thread task is complete."),
    });
  });

  it.each([
    { sender: "member", delivered: 0 },
    { sender: "moderator", delivered: 1 },
  ] as const)(
    "delivers into a thread locked during the run only for a MANAGE_THREADS $sender",
    async ({ sender, delivered }) => {
      const started = await startDiscordRun();
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      // The sender's only authority comes from @everyone; the bot keeps its
      // administrator role, which alone must not reopen the lock.
      started.provider.state.everyonePermissions =
        sender === "member"
          ? MEMBER_PERMISSIONS
          : (BigInt(MEMBER_PERMISSIONS) | (1n << 34n)).toString();
      setThreadState(started, { archived: true, locked: true });
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "The locked-thread task is complete.",
      });
      expect(started.provider.sentMessages).toHaveLength(delivered);
      const events = await readProjectedChatEvents(context, {
        threadId: started.threadId,
        headers: { authorization: "Bearer clerk-session" },
      });
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "run.completed",
          runId: started.runId,
        }),
      );
    },
  );

  it("launches a queued follow-up after the thread auto-archives", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    started.provider.state.everyonePermissions = MEMBER_PERMISSIONS;
    const followup = discordMessageForTest(started.actor, {
      channelId: started.channelId,
      content: `<@${started.actor.botUserId}> Continue after the archive.`,
    });
    started.provider.messages.set(followup.id, followup);
    await postDiscordMessage(context, followup);
    await flushWaitUntilForTest();
    setThreadState(started, { archived: true, locked: false });
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "The first task is complete.",
    });
    expect(started.provider.sentMessages).toHaveLength(1);
    const events = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(
      events.filter((event) => {
        return event.eventType === "input.rejected";
      }),
    ).toHaveLength(0);
    const launchedRunIds = events.flatMap((event) => {
      return event.eventType === "input.prompt" && event.runId
        ? [event.runId]
        : [];
    });
    expect(launchedRunIds).toHaveLength(2);
    expect(launchedRunIds[0]).toBe(started.runId);
    expect(launchedRunIds[1]).not.toBe(started.runId);
  });

  it.each(["pending", "read"] as const)(
    "keeps a revoked %s active input queued until the next pick rejects it",
    async (phase) => {
      const started = await startDiscordRun();
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      const followup = discordMessageForTest(started.actor, {
        channelId: started.channelId,
        content: `<@${started.actor.botUserId}> Use the confidential follow-up details.`,
      });
      started.provider.messages.set(followup.id, followup);
      await postDiscordMessage(context, followup);
      await flushWaitUntilForTest();
      if (phase === "read") {
        const read = await runs.nextSteerableInput(
          receivedExecution.sandboxToken,
          started.runId,
        );
        expect(read.input?.prompt).toContain(
          "Use the confidential follow-up details.",
        );
      }
      await removePublicDiscordBinding(context, started.actor.fixture);
      started.fixture.deleted = true;
      await expect(
        runs.nextSteerableInput(receivedExecution.sandboxToken, started.runId),
      ).resolves.toStrictEqual({ input: null });
      await expect(
        runs.nextSteerableInput(receivedExecution.sandboxToken, started.runId),
      ).resolves.toStrictEqual({ input: null });
      const whileRunning = await readProjectedChatEvents(context, {
        threadId: started.threadId,
        headers: { authorization: "Bearer clerk-session" },
      });
      expect(
        whileRunning.filter((event) => {
          return event.eventType === "input.rejected";
        }),
      ).toHaveLength(0);
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "The original task is complete.",
      });
      const events = await readProjectedChatEvents(context, {
        threadId: started.threadId,
        headers: { authorization: "Bearer clerk-session" },
      });
      expect(
        events.filter((event) => {
          return event.eventType === "input.rejected";
        }),
      ).toHaveLength(1);
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "input.rejected",
          error: "discord_access_revoked",
        }),
      );
      expect(
        events.filter((event) => {
          return (
            event.eventType === "input.prompt" && event.runId !== undefined
          );
        }),
      ).toHaveLength(1);
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "output.error",
          error: "discord_access_revoked",
          content: "Oops, something went wrong. Please try again later.",
        }),
      );
      expect(started.provider.sentMessages).toHaveLength(0);
    },
  );

  it.each(["thread", "dm"] as const)(
    "reads each provider resource once per active input in a %s",
    async (kind) => {
      const started = await startDiscordRun({ channelType: kind });
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      mockDiscordApplication(1 << 19);
      const followup = discordMessageForTest(started.actor, {
        channelId: started.sourceChannelId,
        guild: kind !== "dm",
        content: `<@${started.actor.botUserId}> Continue this task.`,
      });
      const history = discordMessageForTest(started.actor, {
        id: (BigInt(followup.id) - 1n).toString(),
        channelId: started.sourceChannelId,
        guild: kind !== "dm",
        content: "History for the active follow-up.",
      });
      started.provider.messages.set(history.id, history);
      started.provider.messages.set(followup.id, followup);
      await postDiscordMessage(context, followup);
      await flushWaitUntilForTest();
      const reads: string[] = [];
      const observe = ({ request }: { request: Request }) => {
        if (
          request.method === "GET" &&
          request.url.startsWith("https://discord.com/api/v10/")
        ) {
          reads.push(request.url);
        }
      };
      server.events.on("request:start", observe);
      onTestFinished(() => {
        server.events.removeListener("request:start", observe);
      });
      const memberships =
        context.mocks.clerk.organizations.getOrganizationMembershipList;
      memberships.mockClear();
      const { input } = await runs.nextSteerableInput(
        receivedExecution.sandboxToken,
        started.runId,
      );
      expect(input?.prompt).toContain("Continue this task.");
      if (kind === "dm") {
        expect(input?.prompt).not.toContain(history.content);
      } else {
        expect(input?.prompt).toContain(history.content);
      }
      expect(reads).toHaveLength(kind === "dm" ? 2 : 8);
      expect(new Set(reads).size).toBe(reads.length);
      expect(memberships).toHaveBeenCalledTimes(1);
    },
  );

  it.each([403, 404, 429, 502])(
    "handles a current MESSAGE_CONTENT lookup returning %s without losing the queued input",
    async (status) => {
      const started = await startDiscordRun();
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      mockDiscordApplication(1 << 19);
      const followup = discordMessageForTest(started.actor, {
        channelId: started.channelId,
        content: `<@${started.actor.botUserId}> Keep this current input.`,
      });
      const history = discordMessageForTest(started.actor, {
        id: (BigInt(followup.id) - 1n).toString(),
        channelId: started.channelId,
        content: "Context retained for recovery.",
      });
      started.provider.messages.set(history.id, history);
      started.provider.messages.set(followup.id, followup);
      await postDiscordMessage(context, followup);
      await flushWaitUntilForTest();
      server.use(
        http.get("https://discord.com/api/v10/applications/@me", () => {
          return HttpResponse.json(
            { message: "Unavailable", retry_after: 1 },
            { status },
          );
        }),
      );
      // A failed application lookup is not evidence of a disabled intent.
      // Keep the provider failure retryable instead of consuming the input.
      await runs.requestNextSteerableInputAs(
        `Bearer ${receivedExecution.sandboxToken}`,
        started.runId,
        [500],
      );
      mockDiscordApplication(1 << 19);
      const { input } = await runs.nextSteerableInput(
        receivedExecution.sandboxToken,
        started.runId,
      );
      expect(input?.prompt).toContain("Keep this current input.");
      expect(input?.prompt).toContain(history.content);
    },
  );

  it.each([
    "organization membership",
    "guild membership",
    "source view",
    "private thread membership",
  ] as const)("rechecks %s on each active-input delivery", async (revoked) => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    if (revoked === "private thread membership") {
      const channel = started.provider.channels.get(started.channelId);
      if (!channel) {
        throw new Error("Expected the native Discord thread");
      }
      channel.type = 12;
      started.provider.state.everyonePermissions = MEMBER_PERMISSIONS;
    }
    const followup = discordMessageForTest(started.actor, {
      channelId: started.channelId,
      content: `<@${started.actor.botUserId}> Revalidate this follow-up.`,
    });
    started.provider.messages.set(followup.id, followup);
    await postDiscordMessage(context, followup);
    await flushWaitUntilForTest();
    const initial = await runs.nextSteerableInput(
      receivedExecution.sandboxToken,
      started.runId,
    );
    expect(initial.input?.prompt).toContain("Revalidate this follow-up.");
    if (revoked === "organization membership") {
      mockDiscordMemberships(context, []);
    } else if (revoked === "guild membership") {
      started.provider.deniedMembers.add(started.actor.discordUserId);
    } else if (revoked === "source view") {
      started.provider.state.everyonePermissions = "0";
    } else {
      server.use(
        http.get(
          `https://discord.com/api/v10/channels/${started.channelId}/thread-members/${started.actor.discordUserId}`,
          () => {
            return HttpResponse.json(
              { message: "Unknown member" },
              { status: 404 },
            );
          },
        ),
      );
    }
    await expect(
      runs.nextSteerableInput(receivedExecution.sandboxToken, started.runId),
    ).resolves.toStrictEqual({ input: null });
  });

  it.each(["history permission", "message-content grant"])(
    "drops previously read history when the current %s is revoked",
    async (revoked) => {
      const started = await startDiscordRun();
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      mockDiscordApplication(1 << 19);
      const followup = discordMessageForTest(started.actor, {
        channelId: started.channelId,
        content: `<@${started.actor.botUserId}> Continue with the current message.`,
      });
      const history = discordMessageForTest(started.actor, {
        id: (BigInt(followup.id) - 1n).toString(),
        channelId: started.channelId,
        content: "History that is no longer readable.",
      });
      started.provider.messages.set(history.id, history);
      started.provider.messages.set(followup.id, followup);
      await postDiscordMessage(context, followup);
      await flushWaitUntilForTest();
      const initial = await runs.nextSteerableInput(
        receivedExecution.sandboxToken,
        started.runId,
      );
      expect(initial.input?.prompt).toContain(history.content);
      if (revoked === "message-content grant") {
        mockDiscordApplication(0);
      } else {
        started.provider.state.everyonePermissions = (
          (1n << 10n) |
          (1n << 11n) |
          (1n << 38n)
        ).toString();
      }
      const { input: narrowed } = await runs.nextSteerableInput(
        receivedExecution.sandboxToken,
        started.runId,
      );
      if (!narrowed) {
        throw new Error("Current Discord input should remain steerable");
      }
      expect(narrowed.prompt).toContain("Continue with the current message.");
      expect(narrowed.prompt).not.toContain(history.content);
      expect(narrowed.prompt).toContain(
        revoked === "message-content grant"
          ? "MESSAGE_CONTENT is unavailable"
          : "current Discord permissions",
      );
      await runs.declareSteeredInput(
        receivedExecution.sandboxToken,
        started.runId,
        narrowed.eventId,
      );
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "The current task is complete.",
      });
    },
  );

  it("does not retry a reply that Discord rate-limits", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    let attempts = 0;
    started.provider.state.beforeMessageCreate = () => {
      attempts += 1;
      return HttpResponse.json(
        { message: "Rate limited", retry_after: 1, global: false },
        { status: 429 },
      );
    };
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "Reply that Discord rate-limits.",
    });
    expect(attempts).toBe(1);
    expect(started.provider.sentMessages).toHaveLength(0);
    const events = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    expect(events).toContainEqual(
      expect.objectContaining({
        eventType: "run.completed",
        runId: started.runId,
      }),
    );
  });

  it("sends each part once and stops at the first part Discord does not accept", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    let sendRequests = 0;
    started.provider.state.beforeMessageCreate = () => {
      sendRequests += 1;
      return sendRequests === 2
        ? HttpResponse.json({ message: "Bad gateway" }, { status: 502 })
        : undefined;
    };
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "A long Discord answer. ".repeat(180),
    });
    expect(sendRequests).toBe(2);
    expect(sentContents(started)).toHaveLength(1);
    expect(sentContents(started)[0]).toContain("A long Discord answer.");
  });

  it("does not repeat a lost send whose response never arrived", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    let sendRequests = 0;
    started.provider.state.beforeMessageCreate = () => {
      sendRequests += 1;
      return undefined;
    };
    started.provider.state.afterMessageCreated = () => {
      return HttpResponse.error();
    };
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "A reply whose Discord response is lost.",
    });
    expect(sendRequests).toBe(1);
    expect(started.provider.sentMessages).toHaveLength(1);
  });
});

describe("Discord processing status", () => {
  const TYPING_REFRESH_GAP_MS = 9000;
  const TYPING_ACCESS_REUSE_MS = 45_000;

  async function heartbeat(runId: string, sandboxToken: string) {
    const response = await webhooks.requestIntegrationHeartbeat(
      "discord",
      { runId },
      { authorization: `Bearer ${sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    return response.body;
  }

  it("shows typing on admission and refreshes it from integration heartbeats until the reply", async () => {
    const started = await startDiscordRun();
    expect(started.provider.typingChannels).toContain(started.channelId);
    expect(new Set(started.provider.typingChannels)).toStrictEqual(
      new Set([started.channelId]),
    );
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    expect(receivedExecution.integrationHeartbeat).toStrictEqual({
      type: "discord",
      intervalSeconds: 6,
    });

    mockNow(now() + TYPING_REFRESH_GAP_MS);
    const typedBeforeHeartbeat = started.provider.typingChannels.length;
    const mainHeartbeat = await webhooks.requestAgentHeartbeat(
      { runId: started.runId },
      { authorization: `Bearer ${receivedExecution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
    expect(mainHeartbeat.body).toStrictEqual({ ok: true });
    expect(started.provider.typingChannels).toHaveLength(typedBeforeHeartbeat);

    await expect(
      heartbeat(started.runId, receivedExecution.sandboxToken),
    ).resolves.toStrictEqual({ ok: true, active: true });
    expect(started.provider.typingChannels).toHaveLength(
      typedBeforeHeartbeat + 1,
    );

    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "The status task is complete.",
    });
    expect(started.provider.sentMessages).toHaveLength(1);
    const typedAtReply = started.provider.typingChannels.length;
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await expect(
      heartbeat(started.runId, receivedExecution.sandboxToken),
    ).resolves.toStrictEqual({ ok: true, active: false });
    expect(started.provider.typingChannels).toHaveLength(typedAtReply);
  });

  it.each([500, 4000])(
    "keeps typing fresh when the first heartbeat arrives after %s ms",
    async (firstHeartbeatAfterMs) => {
      mockNow(now());
      const started = await startDiscordRun();
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      const typedOnAdmission = started.provider.typingChannels.length;

      mockNow(now() + firstHeartbeatAfterMs);
      const first = await heartbeat(
        started.runId,
        receivedExecution.sandboxToken,
      );
      expect(started.provider.typingChannels).toHaveLength(
        typedOnAdmission + (firstHeartbeatAfterMs === 500 ? 0 : 1),
      );
      expect(first).toStrictEqual({
        ok: true,
        active: true,
      });

      mockNow(now() + 6000);
      const typedBeforeRefresh = started.provider.typingChannels.length;
      await heartbeat(started.runId, receivedExecution.sandboxToken);
      expect(started.provider.typingChannels).toHaveLength(
        typedBeforeRefresh + 1,
      );
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "Typing remained active until the reply.",
      });
      expect(started.provider.sentMessages.at(-1)?.content).toContain(
        "Typing remained active until the reply.",
      );
    },
  );

  it.each(["server", "network"] as const)(
    "recovers a %s typing failure at the first heartbeat",
    async (failure) => {
      mockNow(now());
      const started = await startDiscordRun({
        configureProvider: (provider) => {
          provider.state.typingResponse = () => {
            return failure === "network"
              ? HttpResponse.error()
              : HttpResponse.json({ message: "Unavailable" }, { status: 500 });
          };
        },
      });
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      started.provider.state.typingResponse = undefined;
      mockNow(now() + 4000);
      await heartbeat(started.runId, receivedExecution.sandboxToken);
      expect(started.provider.typingChannels).toStrictEqual([
        started.channelId,
      ]);
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "Delivered after typing recovered.",
      });
      expect(started.provider.sentMessages.at(-1)?.content).toContain(
        "Delivered after typing recovered.",
      );
    },
  );

  it("shows typing when a queued Discord follow-up is admitted and when it launches", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    const typedBeforeFollowup = started.provider.typingChannels.length;
    const followup = discordMessageForTest(started.actor, {
      channelId: started.channelId,
      content: `<@${started.actor.botUserId}> Continue after the first task.`,
    });
    started.provider.messages.set(followup.id, followup);
    await postDiscordMessage(context, followup);
    await flushWaitUntilForTest();
    expect(started.provider.typingChannels).toHaveLength(
      typedBeforeFollowup + 1,
    );

    mockNow(now() + TYPING_REFRESH_GAP_MS);
    const typedBeforeLaunch = started.provider.typingChannels.length;
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "The first task is complete.",
    });
    const events = await readProjectedChatEvents(context, {
      threadId: started.threadId,
      headers: { authorization: "Bearer clerk-session" },
    });
    const launched = events.filter((event) => {
      return (
        event.eventType === "input.prompt" &&
        event.runId !== undefined &&
        event.runId !== started.runId
      );
    });
    expect(launched).toHaveLength(1);
    expect(started.provider.sentMessages).toHaveLength(1);
    expect(started.provider.typingChannels).toHaveLength(typedBeforeLaunch + 1);
    expect(started.provider.typingChannels.at(-1)).toBe(started.channelId);
  });

  it.each([403, 500] as const)(
    "delivers the reply when Discord rejects typing with HTTP %s",
    async (status) => {
      let typingRequests = 0;
      const started = await startDiscordRun({
        configureProvider: (provider) => {
          provider.state.typingResponse = () => {
            typingRequests += 1;
            return HttpResponse.json({ message: "Rejected" }, { status });
          };
        },
      });
      const { provider } = started;
      expect(typingRequests).toBeGreaterThan(0);
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      mockNow(now() + TYPING_REFRESH_GAP_MS);
      await heartbeat(started.runId, receivedExecution.sandboxToken);
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        text: "Delivered despite a typing failure.",
      });
      expect(provider.typingChannels).toHaveLength(0);
      expect(provider.sentMessages).toHaveLength(1);
      expect(provider.sentMessages[0]?.content).toContain(
        "Delivered despite a typing failure.",
      );
    },
  );

  it("waits out a typing rate limit without delaying the reply", async () => {
    let typingRequests = 0;
    const started = await startDiscordRun({
      configureProvider: (provider) => {
        provider.state.typingResponse = () => {
          typingRequests += 1;
          return typingRequests === 1
            ? HttpResponse.json(
                { message: "Rate limited", retry_after: 60, global: false },
                { status: 429 },
              )
            : undefined;
        };
      },
    });
    const { provider } = started;
    expect(typingRequests).toBe(1);
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(typingRequests).toBe(1);

    mockNow(now() + 60_000);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(typingRequests).toBe(2);
    expect(provider.typingChannels).toStrictEqual([started.channelId]);

    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "Delivered after a typing rate limit.",
    });
    expect(provider.sentMessages).toHaveLength(1);
  });

  it.each(["binding", "member"] as const)(
    "stops typing after %s revocation",
    async (revocation) => {
      const started = await startDiscordRun();
      const receivedExecution = await readRunExecution(
        started.actor,
        started.runId,
      );
      let typingRequests = 0;
      started.provider.state.typingResponse = () => {
        typingRequests += 1;
        return undefined;
      };
      if (revocation === "binding") {
        await removePublicDiscordBinding(context, started.actor.fixture);
        started.fixture.deleted = true;
      } else {
        started.provider.deniedMembers.add(started.actor.discordUserId);
      }
      mockNow(now() + TYPING_REFRESH_GAP_MS);
      await heartbeat(started.runId, receivedExecution.sandboxToken);
      expect(typingRequests).toBe(0);
    },
  );

  it("stops typing after binding revocation while permission reuse is warm", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    onTestFinished(async () => {
      await completeRun({
        runId: started.runId,
        sandboxToken: receivedExecution.sandboxToken,
        error: "Test-owned Discord run cleanup",
      });
      await webhooks.requestAgentHeartbeat(
        { runId: started.runId },
        { authorization: `Bearer ${receivedExecution.sandboxToken}` },
        [404],
      );
      await flushWaitUntilForTest();
    });
    let channelReads = 0;
    let typingRequests = 0;
    started.provider.state.channelResponse = () => {
      channelReads += 1;
      return undefined;
    };
    started.provider.state.typingResponse = () => {
      typingRequests += 1;
      return undefined;
    };
    const typedBeforeRefresh = started.provider.typingChannels.length;
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    const reuseStartedAt = now();
    const readsPerFullCheck = channelReads;
    expect(readsPerFullCheck).toBeGreaterThan(0);
    expect(typingRequests).toBe(1);
    expect(started.provider.typingChannels).toHaveLength(
      typedBeforeRefresh + 1,
    );
    expect(started.provider.typingChannels.at(-1)).toBe(started.channelId);

    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(channelReads).toBe(readsPerFullCheck);
    expect(typingRequests).toBe(2);
    expect(started.provider.typingChannels).toHaveLength(
      typedBeforeRefresh + 2,
    );

    await removePublicDiscordBinding(context, started.actor.fixture);
    const status = await accept(
      setupApp({ context, routes: integrationsDiscordRoutes })(
        integrationsDiscordContract,
      ).getStatus({ headers: { authorization: "Bearer clerk-session" } }),
      [200],
    );
    expect(status.body).toMatchObject({
      isAvailable: true,
      isAdmin: true,
      isConnected: false,
      guildId: null,
      discordUserId: null,
    });
    started.fixture.deleted = true;

    mockNow(now() + TYPING_REFRESH_GAP_MS);
    expect(now() - reuseStartedAt).toBeLessThan(TYPING_ACCESS_REUSE_MS);
    await expect(
      heartbeat(started.runId, receivedExecution.sandboxToken),
    ).resolves.toStrictEqual({ ok: true, active: true });
    expect(typingRequests).toBe(2);
    expect(started.provider.typingChannels).toHaveLength(
      typedBeforeRefresh + 2,
    );
  });

  it("refreshes typing without repeating Discord permission reads inside the reuse window", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    let channelReads = 0;
    started.provider.state.channelResponse = () => {
      channelReads += 1;
      return undefined;
    };
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    const readsPerFullCheck = channelReads;
    expect(readsPerFullCheck).toBeGreaterThan(0);
    const typedAfterFirstRefresh = started.provider.typingChannels.length;

    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    // One refresh costs one typing request while the permission reads are reused.
    expect(channelReads).toBe(readsPerFullCheck);
    expect(started.provider.typingChannels).toHaveLength(
      typedAfterFirstRefresh + 1,
    );

    mockNow(now() + TYPING_ACCESS_REUSE_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(channelReads).toBe(readsPerFullCheck * 2);
  });

  it("stops typing after member revocation once the reuse window ends", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    started.provider.deniedMembers.add(started.actor.discordUserId);
    mockNow(now() + TYPING_ACCESS_REUSE_MS);
    const typedAtRevocationCheck = started.provider.typingChannels.length;
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(started.provider.typingChannels).toHaveLength(
      typedAtRevocationCheck,
    );
  });

  it("pauses all typing after a rate limit on a Discord permission read", async () => {
    const started = await startDiscordRun();
    const receivedExecution = await readRunExecution(
      started.actor,
      started.runId,
    );
    let limited = true;
    let limitedReads = 0;
    server.use(
      http.get(
        "https://discord.com/api/v10/guilds/:guildId/members/:userId",
        () => {
          if (!limited) {
            return undefined;
          }
          limitedReads += 1;
          return HttpResponse.json(
            { message: "Rate limited", retry_after: 30, global: false },
            { status: 429 },
          );
        },
      ),
    );
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    const typedBeforeLimit = started.provider.typingChannels.length;
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(limitedReads).toBeGreaterThan(0);
    limited = false;

    // A new conversation in another channel is admitted during the pause.
    const other = discordMessageForTest(started.actor, {
      channelId: started.provider.guildChannelId,
      content: `<@${started.actor.botUserId}> Start a separate task`,
    });
    started.provider.messages.set(other.id, other);
    await postDiscordMessage(context, other);
    await flushWaitUntilForTest();
    mockNow(now() + TYPING_REFRESH_GAP_MS);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(started.provider.typingChannels).toHaveLength(typedBeforeLimit);

    mockNow(now() + 30_000);
    await heartbeat(started.runId, receivedExecution.sandboxToken);
    expect(started.provider.typingChannels).toHaveLength(typedBeforeLimit + 1);
    await completeRun({
      runId: started.runId,
      sandboxToken: receivedExecution.sandboxToken,
      text: "Delivered after typing yielded to a rate limit.",
    });
    expect(started.provider.sentMessages.at(-1)?.content).toContain(
      "Delivered after typing yielded to a rate limit.",
    );
  });
});
