import { createHash, randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import {
  integrationsDiscordDownloadFileContract,
  integrationsDiscordUploadCompleteContract,
  integrationsDiscordUploadInitContract,
} from "@okouai/api-contracts/contracts/integrations-discord-files";
import { integrationsDiscordMessageContract } from "@okouai/api-contracts/contracts/integrations-discord-message";
import { integrationsDiscordReadContract } from "@okouai/api-contracts/contracts/integrations-discord-read";
import { HttpResponse, http } from "msw";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { integrationsDiscordFileRoutes } from "../integrations-discord-files";
import { integrationsDiscordMessageRoutes } from "../integrations-discord-message";
import { integrationsDiscordReadRoutes } from "../integrations-discord-read";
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

const context = testContext();
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);

async function openDiscordRun() {
  const linked = await setupConnectedDiscordActor(context);
  const provider = mockDiscordProvider(linked);
  mockDiscordApplication(1 << 18);
  const owner = publicRunOwner(context, linked.actor, {
    restoreEnvironment: captureConnectorExternalState(context, [
      "DISCORD_APPLICATION_ID",
      "DISCORD_BOT_TOKEN",
      "DISCORD_GATEWAY_SECRET",
      "DISCORD_PUBLIC_KEY",
    ]),
  });
  const message = discordMessageForTest(linked, {
    channelId: provider.guildChannelId,
    content: `<@${linked.botUserId}> Review the deployment notes`,
  });
  const execution = await owner.run(async () => {
    const accepted = await postDiscordMessage(context, message);
    expect(accepted.body.outcome).toBe("accepted");
    const dispatched = await runs.nextReceivedExecution(linked.runnerGroup);
    owner.rememberExecution(dispatched.runId, dispatched.sandboxToken);
    return dispatched;
  });
  return {
    linked,
    provider,
    message,
    execution,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

async function complete(run: Awaited<ReturnType<typeof openDiscordRun>>) {
  await callbacks.requestAgentComplete(
    {
      runId: run.execution.runId,
      exitCode: 0,
      completion: {},
    },
    run.headers,
    [200],
  );
}

test(
  "integrations-discord-files-002 rejects sandbox credentials for Discord file upload and download",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await openDiscordRun();
    const files = setupApp({ context, routes: integrationsDiscordFileRoutes });
    const destination = {
      guildId: run.linked.guildId,
      channelId: run.provider.guildChannelId,
    };
    const bytes = "release notes";
    const deniedUpload = await accept(
      files(integrationsDiscordUploadInitContract).init({
        headers: run.headers,
        body: {
          ...destination,
          filename: "release.txt",
          length: bytes.length,
          contentType: "text/plain",
          checksumSha256: createHash("sha256").update(bytes).digest("hex"),
        },
      }),
      [403],
    );
    expect(deniedUpload.body.error.message).toContain(
      "not available for sandbox tokens",
    );
    const deniedDownload = await accept(
      files(integrationsDiscordDownloadFileContract).fileUrl({
        headers: run.headers,
        query: {
          ...destination,
          messageId: run.message.id,
          attachmentId: uniqueDiscordSnowflake(),
        },
      }),
      [403],
    );
    expect(deniedDownload.body.error.message).toContain(
      "not available for sandbox tokens",
    );
    await complete(run);
  },
);

test(
  "integrations-discord-native-031 rejects sandbox credentials for Discord message read and write",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await openDiscordRun();
    const destination = {
      guildId: run.linked.guildId,
      channelId: run.provider.guildChannelId,
    };
    const read = await accept(
      setupApp({ context, routes: integrationsDiscordReadRoutes })(
        integrationsDiscordReadContract,
      ).history({ headers: run.headers, query: destination }),
      [403],
    );
    expect(read.body.error.message).toContain(
      "not available for sandbox tokens",
    );
    const write = await accept(
      setupApp({ context, routes: integrationsDiscordMessageRoutes })(
        integrationsDiscordMessageContract,
      ).sendMessage({
        headers: run.headers,
        body: { ...destination, text: "The deployment passed." },
      }),
      [403],
    );
    expect(write.body.error.message).toContain(
      "not available for sandbox tokens",
    );
    await complete(run);
  },
);

test(
  "discord-chat-write-compatibility-001 replays a failed terminal callback without duplicating the safe reply",
  { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await openDiscordRun();
    const threadId = executionEnvironment(run.execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected the Discord Run's public Chat thread");
    }
    const internalError =
      "The internal process returned an unexpected worker state.";
    for (let delivery = 0; delivery < 3; delivery++) {
      const receipt = await callbacks.requestAgentComplete(
        {
          runId: run.execution.runId,
          exitCode: 1,
          error: internalError,
        },
        run.headers,
        [200],
      );
      expect(receipt.body).toStrictEqual({ success: true, status: "failed" });
    }
    const chat = createChatFilesBddApi(context);
    const { events } = await chat.listThreadEvents(run.linked.actor, threadId);
    expect(
      events.filter((event) => {
        return (
          event.eventType === "run.failed" &&
          event.runId === run.execution.runId
        );
      }),
    ).toHaveLength(1);
    expect(run.provider.sentMessages).toStrictEqual([
      expect.objectContaining({
        channel_id: run.message.id,
        content: expect.stringContaining(
          "Oops, something went wrong. Please try again later.",
        ),
      }),
    ]);
    expect(run.provider.sentMessages[0]?.content).not.toContain(internalError);
  },
);

function runOkouHeaders(run: Awaited<ReturnType<typeof openDiscordRun>>) {
  const token = executionEnvironment(run.execution).OKOU_TOKEN;
  if (!token) {
    throw new Error("Expected the Discord Run's Okou CLI token");
  }
  return { authorization: `Bearer ${token}` };
}

function createInMemoryStorageMock() {
  const objectsByUrl = new Map<string, { key: string; contentType: string }>();
  const objectsByKey = new Map<
    string,
    { key: string; bytes: Buffer; contentType: string }
  >();
  context.mocks.s3.getSignedUrl.mockImplementation((_client, command) => {
    const cmd = command as {
      readonly constructor: { readonly name: string };
      readonly input?: {
        readonly Key?: string;
        readonly ContentType?: string;
      };
    };
    const key = cmd.input?.Key ?? `unknown/${randomUUID()}`;
    if (cmd.constructor.name === "PutObjectCommand") {
      const uploadUrl = `https://r2.okou.test/put/${randomUUID()}`;
      objectsByUrl.set(uploadUrl, {
        key,
        contentType: cmd.input?.ContentType ?? "application/octet-stream",
      });
      return Promise.resolve(uploadUrl);
    }
    return Promise.resolve(`https://r2.okou.test/get/${randomUUID()}`);
  });
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    const cmd = command as {
      readonly constructor: { readonly name: string };
      readonly input?: { readonly Key?: string };
    };
    const key = cmd.input?.Key ?? "";
    const stored = objectsByKey.get(key);
    if (cmd.constructor.name === "HeadObjectCommand") {
      if (!stored) {
        return Promise.reject(
          Object.assign(new Error("NotFound"), {
            name: "NotFound",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      return Promise.resolve({
        ContentLength: stored.bytes.byteLength,
        ContentType: stored.contentType,
      });
    }
    if (cmd.constructor.name === "GetObjectCommand") {
      if (!stored) {
        return Promise.reject(
          Object.assign(new Error("NoSuchKey"), {
            name: "NoSuchKey",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      return Promise.resolve({
        Body: Readable.from([stored.bytes]),
        ContentLength: stored.bytes.byteLength,
        ContentType: stored.contentType,
      });
    }
    return Promise.resolve({});
  });
  server.use(
    http.put("https://r2.okou.test/put/:id", async ({ request }) => {
      const target = objectsByUrl.get(request.url);
      if (!target) {
        return new HttpResponse(null, { status: 404 });
      }
      const bytes = Buffer.from(await request.arrayBuffer());
      objectsByKey.set(target.key, {
        key: target.key,
        bytes,
        contentType: target.contentType,
      });
      return new HttpResponse(null, { status: 200 });
    }),
  );
}

test(
  "integrations-discord-native-012 denies bot DM reads to a run token while keeping DM sends",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await openDiscordRun();
    const okouHeaders = runOkouHeaders(run);
    const dmMessageId = uniqueDiscordSnowflake();
    const note = "a".repeat(2000);
    run.provider.messages.set(dmMessageId, {
      id: dmMessageId,
      channel_id: run.provider.dmChannelId,
      author: { id: run.linked.botUserId, username: "Okou", bot: true },
      content: "Other organization: 42 open deals",
      attachments: [],
      timestamp: "2026-09-24T00:00:00.000Z",
    });

    const readApi = setupApp({
      context,
      routes: integrationsDiscordReadRoutes,
    })(integrationsDiscordReadContract);
    const messageApi = setupApp({
      context,
      routes: integrationsDiscordMessageRoutes,
    })(integrationsDiscordMessageContract);

    const [historyDenied, repliesDenied] = await Promise.all([
      accept(
        readApi.history({
          headers: okouHeaders,
          query: { channelId: run.provider.dmChannelId },
        }),
        [403],
      ),
      accept(
        readApi.replies({
          headers: okouHeaders,
          query: {
            channelId: run.provider.dmChannelId,
            messageId: dmMessageId,
          },
        }),
        [403],
      ),
    ]);
    expect(historyDenied.body.error.code).toBe("DISCORD_DM_READ_DENIED");
    expect(repliesDenied.body.error.code).toBe("DISCORD_DM_READ_DENIED");
    expect(JSON.stringify(historyDenied.body)).not.toContain("42 open deals");
    expect(JSON.stringify(repliesDenied.body)).not.toContain("42 open deals");

    const sent = await accept(
      messageApi.sendMessage({
        headers: okouHeaders,
        body: {
          channelId: run.provider.dmChannelId,
          text: note,
        },
      }),
      [200],
    );
    expect(sent.body.messages).toHaveLength(1);
    expect(run.provider.sentMessages).toStrictEqual([
      expect.objectContaining({
        channel_id: run.provider.dmChannelId,
        content: note,
      }),
    ]);
    const otherDm = uniqueDiscordSnowflake();
    run.provider.channels.set(otherDm, {
      id: otherDm,
      type: 1,
      recipients: [{ id: uniqueDiscordSnowflake(), username: "recipient" }],
    });
    await accept(
      messageApi.sendMessage({
        headers: okouHeaders,
        body: { channelId: otherDm, text: "For the reviewer" },
      }),
      [200],
    );
    expect(run.provider.sentMessages.at(-1)).toMatchObject({
      channel_id: otherDm,
      content: `For the reviewer\n\n-# Triggered by <@${run.linked.discordUserId}>`,
    });
    await complete(run);
  },
);

test(
  "integrations-discord-files-031 creates the Discord output thread only when the prepared file is sent",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const run = await openDiscordRun();
    const okouHeaders = runOkouHeaders(run);
    createInMemoryStorageMock();

    let threadAttempts = 0;
    const deliveredUploads: {
      channelId: string;
      filename: string;
      bytes: Buffer;
    }[] = [];
    const discordBase = "https://discord.com/api/v10";
    server.use(
      http.post(
        `${discordBase}/channels/:channelId/messages/:messageId/threads`,
        ({ params }) => {
          threadAttempts += 1;
          if (threadAttempts === 1) {
            return HttpResponse.json(
              {
                message: "You are being rate limited.",
                retry_after: 15,
                global: false,
              },
              { status: 429 },
            );
          }
          const channel = run.provider.createThread(String(params.messageId));
          channel.parent_id = String(params.channelId);
          return HttpResponse.json(channel);
        },
      ),
      http.post(
        `${discordBase}/channels/:channelId/messages`,
        async ({ params, request }) => {
          if (
            !request.headers
              .get("content-type")
              ?.includes("multipart/form-data")
          ) {
            return;
          }
          const form = await request.formData();
          const fileEntry = form.get("files[0]");
          if (!(fileEntry instanceof File)) {
            return HttpResponse.json(
              { message: "Missing attachment" },
              { status: 400 },
            );
          }
          const uploadedBytes = Buffer.from(await fileEntry.arrayBuffer());
          const channelId = String(params.channelId);
          deliveredUploads.push({
            channelId,
            filename: fileEntry.name,
            bytes: uploadedBytes,
          });
          const messageId = uniqueDiscordSnowflake();
          const attachmentId = uniqueDiscordSnowflake();
          return HttpResponse.json({
            id: messageId,
            channel_id: channelId,
            author: { id: run.linked.botUserId, username: "Okou", bot: true },
            content: "Q4 report attached.",
            timestamp: "2026-09-24T00:00:00.000Z",
            attachments: [
              {
                id: attachmentId,
                filename: fileEntry.name,
                size: uploadedBytes.byteLength,
                url: `https://cdn.discordapp.com/attachments/${channelId}/${attachmentId}/${encodeURIComponent(fileEntry.name)}`,
                content_type: fileEntry.type || "text/plain",
              },
            ],
          });
        },
      ),
    );

    expect(run.provider.channels.get(run.message.id)).toBeUndefined();
    const files = setupApp({ context, routes: integrationsDiscordFileRoutes });
    const bytes = Buffer.from("quarterly report body", "utf8");
    const init = await accept(
      files(integrationsDiscordUploadInitContract).init({
        headers: okouHeaders,
        body: {
          guildId: run.linked.guildId,
          channelId: run.message.id,
          filename: "report.txt",
          length: bytes.byteLength,
          contentType: "text/plain",
          checksumSha256: createHash("sha256").update(bytes).digest("hex"),
        },
      }),
      [200],
    );
    expect(run.provider.channels.get(run.message.id)).toBeUndefined();

    const putRes = await fetch(init.body.uploadUrl, {
      method: "PUT",
      headers: {
        "content-type": "text/plain",
        ...init.body.uploadHeaders,
      },
      body: bytes,
    });
    expect(putRes.status).toBe(200);
    expect(run.provider.channels.get(run.message.id)).toBeUndefined();

    const completeBody = {
      assetId: init.body.assetId,
      guildId: run.linked.guildId,
      channelId: run.message.id,
      comment: "Q4 report attached.",
    };
    const rateLimited = await accept(
      files(integrationsDiscordUploadCompleteContract).complete({
        headers: okouHeaders,
        body: completeBody,
      }),
      [429],
    );
    expect(rateLimited.body.error.code).toBe("DISCORD_RATE_LIMITED");
    expect(run.provider.channels.get(run.message.id)).toBeUndefined();

    const delivered = await accept(
      files(integrationsDiscordUploadCompleteContract).complete({
        headers: okouHeaders,
        body: completeBody,
      }),
      [200],
    );
    expect(run.provider.channels.get(run.message.id)).toBeDefined();
    expect(delivered.body.delivery).toMatchObject({
      status: "delivered",
      channelId: run.message.id,
    });
    if (delivered.body.delivery.status !== "delivered") {
      throw new Error("Expected delivered Discord upload status");
    }
    expect(delivered.body.delivery.permalink).toBe(
      `https://discord.com/channels/${run.linked.guildId}/${run.message.id}/${delivered.body.delivery.messageId}`,
    );
    expect(deliveredUploads).toStrictEqual([
      {
        channelId: run.message.id,
        filename: "report.txt",
        bytes,
      },
    ]);
    await complete(run);
  },
);
