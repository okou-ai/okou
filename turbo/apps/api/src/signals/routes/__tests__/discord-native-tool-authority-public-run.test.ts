import { createHash } from "node:crypto";
import {
  integrationsDiscordDownloadFileContract,
  integrationsDiscordUploadInitContract,
} from "@okouai/api-contracts/contracts/integrations-discord-files";
import { integrationsDiscordMessageContract } from "@okouai/api-contracts/contracts/integrations-discord-message";
import { integrationsDiscordReadContract } from "@okouai/api-contracts/contracts/integrations-discord-read";
import { expect, test } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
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
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: `native-files-${run.execution.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    run.headers,
    [200],
  );
  await flushWaitUntilForTest();
}

test(
  "integrations-discord-files-002 requires tool capabilities for Discord file upload and download",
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
    expect(deniedUpload.body.error.message).toContain("discord:write");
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
    expect(deniedDownload.body.error.message).toContain("discord:read");
    await complete(run);
  },
);

test(
  "integrations-discord-native-031 requires tool capabilities for Discord message read and write",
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
    expect(read.body.error.message).toContain("discord:read");
    const write = await accept(
      setupApp({ context, routes: integrationsDiscordMessageRoutes })(
        integrationsDiscordMessageContract,
      ).sendMessage({
        headers: run.headers,
        body: { ...destination, text: "The deployment passed." },
      }),
      [403],
    );
    expect(write.body.error.message).toContain("discord:write");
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
    await flushWaitUntilForTest();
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
