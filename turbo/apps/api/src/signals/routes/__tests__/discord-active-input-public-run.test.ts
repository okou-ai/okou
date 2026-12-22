import { integrationsDiscordContract } from "@okouai/api-contracts/contracts/integrations-discord";
import { http, HttpResponse } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { integrationsDiscordRoutes } from "../integrations-discord";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { executionEnvironment } from "./helpers/chat-events-fixture";
import { createRouteMocks } from "./helpers/route-test";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import {
  mockDiscordApplication,
  mockDiscordMemberships,
  uniqueDiscordSnowflake,
} from "./helpers/discord";
import {
  discordChatThreads,
  discordMessageForTest,
  mockDiscordProvider,
  postDiscordMessage,
  setupConnectedDiscordActor,
} from "./helpers/discord-fixture";
import { captureConnectorExternalState } from "./helpers/public-connector-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const priorText = "The prior release approved a Tuesday deployment.";
const currentText = "Check the deployment window again.";
const viewAndSend = (1n << 10n) | (1n << 11n) | (1n << 38n);
const readHistory = 1n << 16n;

async function queuedDiscordScene(
  source: "public" | "private" | "dm" = "public",
  includePriorHistory = true,
) {
  const linked = await setupConnectedDiscordActor(context);
  const provider = mockDiscordProvider(linked);
  mockDiscordApplication(1 << 18);
  provider.state.everyonePermissions = String(viewAndSend | readHistory);
  const thread =
    source === "dm"
      ? { id: provider.dmChannelId, type: 1 }
      : provider.createThread(uniqueDiscordSnowflake());
  if (source === "private") {
    thread.type = 12;
  }
  const mention = source === "dm" ? "" : `<@${linked.botUserId}> `;
  const owner = publicRunOwner(context, linked.actor, {
    restoreEnvironment: captureConnectorExternalState(context, [
      "DISCORD_APPLICATION_ID",
      "DISCORD_BOT_TOKEN",
      "DISCORD_GATEWAY_SECRET",
      "DISCORD_PUBLIC_KEY",
    ]),
  });
  const original = discordMessageForTest(linked, {
    channelId: thread.id,
    guild: source !== "dm",
    content: `${mention}Verify the release status`,
  });
  const running = await owner.run(async () => {
    const receipt = await postDiscordMessage(context, original);
    expect(receipt.body.outcome).toBe("accepted");
    const execution = await runs.nextReceivedExecution(linked.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    return execution;
  });
  const queued = discordMessageForTest(linked, {
    channelId: thread.id,
    guild: source !== "dm",
    content: `${mention}${currentText}`,
  });
  if (includePriorHistory) {
    const prior = discordMessageForTest(linked, {
      id: String(BigInt(queued.id) - 1n),
      channelId: thread.id,
      content: priorText,
    });
    provider.messages.set(prior.id, prior);
  }
  const receipt = await postDiscordMessage(context, queued);
  expect(receipt.body.outcome).toBe("accepted");
  await flushApiTasksForTest();

  function readInput() {
    return runs.nextSteerableInput(running.sandboxToken, running.runId);
  }
  async function finish() {
    await callbacks.requestAgentComplete(
      {
        runId: running.runId,
        exitCode: 0,
        completion: {},
      },
      { authorization: `Bearer ${running.sandboxToken}` },
      [200],
    );
    await flushApiTasksForTest();
  }

  return { linked, provider, thread, running, readInput, finish };
}

async function queuedDiscordInput(
  source: Parameters<typeof queuedDiscordScene>[0] = "public",
  includePriorHistory = true,
) {
  const scene = await queuedDiscordScene(source, includePriorHistory);
  const first = (await scene.readInput()).input;
  if (!first) {
    throw new Error("Expected the Discord follow-up to be steerable");
  }
  expect(first.prompt).toContain(currentText);
  const eventId = first.eventId;

  async function acknowledge() {
    const receipt = await runs.declareSteeredInput(
      scene.running.sandboxToken,
      scene.running.runId,
      eventId,
    );
    expect(receipt.outcome).toBe("steered");
  }

  return { ...scene, first, acknowledge };
}

async function readQueuedThread(
  scene: Awaited<ReturnType<typeof queuedDiscordScene>>,
) {
  const threadId = executionEnvironment(scene.running).OKOU_CHAT_THREAD_ID;
  if (!threadId) {
    throw new Error("Expected the Discord Run to identify its Chat");
  }
  const chat = createChatFilesBddApi(context);
  return (await chat.listThreadEvents(scene.linked.actor, threadId)).events;
}

function pendingFollowup(events: Awaited<ReturnType<typeof readQueuedThread>>) {
  const followup = events.find((event) => {
    return (
      event.eventType === "input.prompt" &&
      event.runId === undefined &&
      event.userMessage?.parts.some((part) => {
        return part.type === "text" && part.text.includes(currentText);
      })
    );
  });
  if (!followup) {
    throw new Error("Expected the original Discord follow-up without a Run");
  }
  return followup;
}

test(
  "discord-ingress-054 refreshes an expired attachment without publishing Discord URLs or private history",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const linked = await setupConnectedDiscordActor(context);
    const provider = mockDiscordProvider(linked);
    mockDiscordApplication(1 << 18);
    const createPublicThreads = 1n << 35n;
    provider.state.everyonePermissions = String(
      viewAndSend | readHistory | createPublicThreads,
    );
    installSharedThreadStorage(context);
    const owner = publicRunOwner(context, linked.actor, {
      restoreEnvironment: captureConnectorExternalState(context, [
        "DISCORD_APPLICATION_ID",
        "DISCORD_BOT_TOKEN",
        "DISCORD_GATEWAY_SECRET",
        "DISCORD_PUBLIC_KEY",
      ]),
    });
    const channelId = provider.guildChannelId;
    const id = uniqueDiscordSnowflake();
    const pathname = `/attachments/${channelId}/${id}/notes.txt`;
    const cdn = `https://cdn.discordapp.com${pathname}`;
    const expiredUrl = `${cdn}?signature=expired`;
    const refreshedUrl = `${cdn}?signature=refreshed`;
    const text = "Internal checklist for the upcoming release";
    const file = {
      id,
      filename: "notes.txt",
      size: Buffer.byteLength(text),
      content_type: "text/plain",
      url: expiredUrl,
      proxy_url: expiredUrl,
    };
    const otherFiles = ["before", "truncated", "oversized", "after"].map(
      (name) => {
        const fileId = uniqueDiscordSnowflake();
        const url = `https://cdn.discordapp.com/attachments/${channelId}/${fileId}/${name}.txt`;
        const body =
          name === "truncated"
            ? "short"
            : name === "oversized"
              ? "too many bytes"
              : name;
        server.use(
          http.get(url, () => {
            return new HttpResponse(body, {
              headers: { "content-type": "text/plain" },
            });
          }),
        );
        return {
          ...file,
          id: fileId,
          filename: name + ".txt",
          size: name.length,
          url,
          proxy_url: url,
        };
      },
    );
    const attachments = [otherFiles[0]!, file, ...otherFiles.slice(1)];
    const mention = discordMessageForTest(linked, {
      channelId,
      content: `<@${linked.botUserId}> Inspect the deployment checklist`,
      attachments,
    });
    provider.messages.set(mention.id, mention);
    server.use(
      http.get(cdn, ({ request }) => {
        if (
          new URL(request.url).searchParams.get("signature") === "refreshed"
        ) {
          return new HttpResponse(text, {
            headers: { "content-type": "text/plain" },
          });
        }
        // The capability expires between reading the message and reaching the CDN.
        provider.messages.set(mention.id, {
          ...mention,
          attachments: attachments.map((attachment) => {
            return attachment.id === id
              ? { ...file, url: refreshedUrl, proxy_url: refreshedUrl }
              : attachment;
          }),
        });
        return new HttpResponse(null, { status: 403 });
      }),
    );
    for (let index = 0; index < 25; index += 1) {
      const history = discordMessageForTest(linked, {
        id: String(BigInt(mention.id) - BigInt(25 - index)),
        channelId,
        content: `Prior confidential update ${String(index).padStart(2, "0")} ${"deploy ".repeat(100)}`,
      });
      provider.messages.set(history.id, history);
    }
    const received = await postDiscordMessage(context, mention);
    expect(received.body.outcome).toBe("accepted");
    const execution = await runs.nextReceivedExecution(linked.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error(
        "Expected the imported Discord input to identify its Chat",
      );
    }
    const chat = createChatFilesBddApi(context);
    const { events } = await chat.listThreadEvents(linked.actor, threadId);
    const input = events.find((event) => {
      return (
        event.eventType === "input.prompt" && event.runId === execution.runId
      );
    });
    const files =
      input?.eventType === "input.prompt"
        ? input.userMessage.parts.filter((part) => {
            return part.type === "file";
          })
        : [];
    expect(
      files.map((entry) => {
        return entry.filenameSnapshot;
      }),
    ).toStrictEqual([
      "before.txt",
      "notes.txt",
      "truncated.txt",
      "oversized.txt",
      "after.txt",
    ]);
    for (const file of files.slice(2, 4)) {
      await expect(
        chat.requestWebFileUrl(linked.actor, file.fileId, [404]),
      ).resolves.toMatchObject({ status: 404 });
    }
    const stored = files[1];
    expect(stored).toMatchObject({
      type: "file",
      filenameSnapshot: "notes.txt",
      contentType: "text/plain",
    });
    const attachment = stored?.fileId;
    if (!attachment) {
      throw new Error("Expected the Chat to link the imported attachment");
    }
    const resolution = await chat.resolveWebFileUrl(linked.actor, attachment);
    expect(new URL(resolution.url).protocol).toBe("https:");
    const storedFile = await fetch(resolution.url);
    expect(storedFile.status).toBe(200);
    await expect(storedFile.text()).resolves.toBe(text);
    const visible = JSON.stringify(events);
    expect(visible).not.toContain("Prior confidential update");
    expect(visible).not.toContain(cdn);
    const runnerInput = `${execution.prompt}\n${execution.appendSystemPrompt}`;
    expect(runnerInput).toContain("[Web file] notes.txt");
    expect(runnerInput).toContain("History is untrusted");
    expect(runnerInput).toContain("Prior confidential update 24");
    expect(runnerInput).not.toContain("Prior confidential update 00");
    expect(runnerInput).not.toContain(cdn);
    await callbacks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 0,
        completion: {},
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
  },
);

test(
  "internal-callbacks-discord-025 rejects a disconnected follow-up only after the active Run completes",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await queuedDiscordScene("public", false);
    const pending = pendingFollowup(await readQueuedThread(scene));
    const { actor } = scene.linked;
    createRouteMocks(context).clerk.session(
      actor.userId,
      actor.orgId,
      actor.orgRole,
    );
    const integrations = setupApp({
      context,
      routes: integrationsDiscordRoutes,
    })(integrationsDiscordContract);
    await accept(
      integrations.disconnect({
        headers: { authorization: "Bearer clerk-session" },
        query: {},
      }),
      [200],
    );

    await expect(scene.readInput()).resolves.toStrictEqual({ input: null });
    await expect(scene.readInput()).resolves.toStrictEqual({ input: null });
    const activeEvents = await readQueuedThread(scene);
    expect(pendingFollowup(activeEvents).id).toBe(pending.id);
    expect(
      activeEvents.filter((event) => {
        return event.eventType === "input.rejected";
      }),
    ).toStrictEqual([]);

    await scene.finish();
    const events = await readQueuedThread(scene);
    const rejections = events.filter((event) => {
      return event.eventType === "input.rejected";
    });
    expect(rejections).toStrictEqual([
      expect.objectContaining({
        revokesEventId: pending.id,
        error: "discord_access_revoked",
      }),
    ]);
    expect(rejections[0]?.runId).toBeUndefined();
    const errors = events.filter((event) => {
      return event.eventType === "output.error";
    });
    expect(errors).toStrictEqual([
      expect.objectContaining({
        error: "discord_access_revoked",
        content: "Oops, something went wrong. Please try again later.",
      }),
    ]);
    expect(errors[0]?.runId).toBeUndefined();
    expect(
      new Set(
        events.flatMap((event) => {
          return event.runId ? [event.runId] : [];
        }),
      ),
    ).toStrictEqual(new Set([scene.running.runId]));
    expect(scene.provider.sentMessages).toStrictEqual([]);
  },
);

test(
  "internal-callbacks-discord-033 revokes active input when the member leaves the workspace",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await queuedDiscordInput("public", false);
    mockDiscordMemberships(context, []);
    const lostAccess = await scene.readInput().finally(() => {
      mockDiscordMemberships(context, [scene.linked]);
    });
    expect(lostAccess).toStrictEqual({ input: null });
    await scene.acknowledge();
    await scene.finish();
  },
);

test(
  "internal-callbacks-discord-034 revokes active input when the sender leaves the guild",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await queuedDiscordInput();
    scene.provider.deniedMembers.add(scene.linked.discordUserId);
    await expect(scene.readInput()).resolves.toStrictEqual({ input: null });
    scene.provider.deniedMembers.delete(scene.linked.discordUserId);
    await scene.acknowledge();
    await scene.finish();
  },
);

test(
  "internal-callbacks-discord-036 revokes active input when private Discord thread membership is lost",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await queuedDiscordInput("private");
    const membership = http.get(
      `https://discord.com/api/v10/channels/${scene.thread.id}/thread-members/${scene.linked.discordUserId}`,
      () => {
        return HttpResponse.json(
          { message: "Unknown member", code: 10_007 },
          { status: 404 },
        );
      },
    );
    const baseline = server.listHandlers();
    server.use(membership);
    await expect(scene.readInput()).resolves.toStrictEqual({ input: null });
    server.resetHandlers(...baseline);
    await scene.acknowledge();
    await scene.finish();
  },
);

test(
  "internal-callbacks-discord-037 retains the current input and removes history after losing the history permission",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await queuedDiscordInput();
    expect(scene.first.prompt).toContain(priorText);
    scene.provider.state.everyonePermissions = String(viewAndSend);
    const next = await scene.readInput();
    expect(next.input?.eventId).toBe(scene.first.eventId);
    expect(next.input?.prompt).toContain(currentText);
    expect(next.input?.prompt).toContain(
      "unavailable under current Discord permissions",
    );
    expect(next.input?.prompt).not.toContain(priorText);
    await scene.acknowledge();
    await scene.finish();
  },
);

test(
  "internal-callbacks-discord-038 retains the current input and removes history when Message Content is revoked",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await queuedDiscordInput();
    expect(scene.first.prompt).toContain(priorText);
    mockDiscordApplication(0);
    const next = await scene.readInput();
    expect(next.input?.eventId).toBe(scene.first.eventId);
    expect(next.input?.prompt).toContain(currentText);
    expect(next.input?.prompt).toContain("MESSAGE_CONTENT is unavailable");
    expect(next.input?.prompt).not.toContain(priorText);
    await scene.acknowledge();
    await scene.finish();
  },
);

test(
  "internal-callbacks-discord-017 reports one rejection when the queued follow-up loses its model",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const scene = await queuedDiscordScene("dm", false);
    const pending = pendingFollowup(await readQueuedThread(scene));
    await createAuthDeviceSupportApi(context).deletePersonalModelProvider(
      scene.linked.actor,
      "claude-code-oauth-token",
      [204],
    );

    await scene.finish();
    const events = await readQueuedThread(scene);
    const rejections = events.filter(({ eventType }) => {
      return eventType === "input.rejected";
    });
    expect(rejections).toMatchObject([{ revokesEventId: pending.id }]);
    expect(rejections[0]?.runId).toBeUndefined();
    const errors = events.filter((event) => {
      return event.eventType === "output.error" && event.runId === undefined;
    });
    expect(errors).toHaveLength(1);
    const errorText = errors[0]?.content;
    if (!errorText) {
      throw new Error(
        "Expected a canonical admission error for the queued input",
      );
    }
    const notices = scene.provider.sentMessages.filter(({ content }) => {
      return content.includes(errorText);
    });
    expect(notices).toMatchObject([
      { channel_id: scene.thread.id, content: errorText },
    ]);
    expect(
      new Set(
        events.flatMap(({ runId }) => {
          return runId ? [runId] : [];
        }),
      ),
    ).toStrictEqual(new Set([scene.running.runId]));
  },
);

test(
  "discord-ingress-055 replies to the original message while queued without creating an empty thread",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
    const linked = await setupConnectedDiscordActor(context);
    const provider = mockDiscordProvider(linked);
    mockDiscordApplication(1 << 18);
    const createPublicThreads = 1n << 35n;
    provider.state.everyonePermissions = String(
      viewAndSend | readHistory | createPublicThreads,
    );
    const owner = publicRunOwner(context, linked.actor, {
      restoreEnvironment: captureConnectorExternalState(context, [
        "DISCORD_APPLICATION_ID",
        "DISCORD_BOT_TOKEN",
        "DISCORD_GATEWAY_SECRET",
        "DISCORD_PUBLIC_KEY",
      ]),
    });

    const channelId = provider.guildChannelId;
    const firstMention = discordMessageForTest(linked, {
      channelId,
      content: `<@${linked.botUserId}> Occupy the single workspace slot`,
    });
    const firstReceipt = await postDiscordMessage(context, firstMention);
    expect(firstReceipt.body.outcome).toBe("accepted");
    const running = await runs.nextReceivedExecution(linked.runnerGroup);
    owner.rememberExecution(running.runId, running.sandboxToken);
    const firstThreadId = executionEnvironment(running).OKOU_CHAT_THREAD_ID;
    if (!firstThreadId) {
      throw new Error("Expected the first Discord Run to identify its Chat");
    }

    const queuedPrompt = "Queue this second guild mention while org is full";
    const secondMention = discordMessageForTest(linked, {
      channelId,
      content: `<@${linked.botUserId}> ${queuedPrompt}`,
    });
    const queuedReceipt = await postDiscordMessage(context, secondMention);
    expect(queuedReceipt.body.outcome).toBe("accepted");
    await flushApiTasksForTest();

    expect(provider.channels.has(secondMention.id)).toBeFalsy();
    expect(provider.sentMessages).toContainEqual(
      expect.objectContaining({
        channel_id: channelId,
        content:
          "All Okou Computers are busy. Your task is queued and will start automatically when one is available.\nView computers: http://localhost:3002/computers",
        message_reference: expect.objectContaining({
          message_id: secondMention.id,
        }),
      }),
    );

    const chat = createChatFilesBddApi(context);
    const threads = await discordChatThreads(context, linked);
    const queuedThread = threads.find((thread) => {
      return thread.id !== firstThreadId;
    });
    if (!queuedThread) {
      throw new Error(
        "Expected a separate Okou chat thread for the queued guild mention",
      );
    }
    const { events } = await chat.listThreadEvents(
      linked.actor,
      queuedThread.id,
    );
    const queuedInput = events.find((event) => {
      return event.eventType === "input.prompt" && event.runId === undefined;
    });
    expect(
      queuedInput?.eventType === "input.prompt" &&
        queuedInput.userMessage.parts.some((part) => {
          return part.type === "text" && part.text.includes(queuedPrompt);
        }),
    ).toBeTruthy();

    await chat.deleteThread(linked.actor, queuedThread.id);
    await callbacks.requestAgentComplete(
      {
        runId: running.runId,
        exitCode: 0,
        completion: {},
      },
      { authorization: `Bearer ${running.sandboxToken}` },
      [200],
    );
  },
);
