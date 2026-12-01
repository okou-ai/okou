import { randomUUID } from "node:crypto";
import { chatThreadsContract } from "@okouai/api-contracts/contracts/chat-threads";
import { feishuConnectContract } from "@okouai/api-contracts/contracts/feishu-connect";
import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { http, HttpResponse } from "msw";
import { describe, expect, it } from "vitest";
import { boolean, object, string } from "zod";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { settleIncludingAbort } from "../../utils";
import { chatThreadRoutes } from "../chat-threads";
import { feishuConnectRoutes } from "../feishu-connect";
import { createBddApi } from "./helpers/api-bdd";
import { createRunReadsApi } from "./helpers/api-bdd-run-reads";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createArtifactFeishuInstaller } from "./helpers/feishu-artifact-install";
import { deleteFeatureSwitchesForUser } from "./helpers/feature-switches";
import { publicChatActor } from "./helpers/public-chat-actor";
import {
  createFeishuPublicInbox,
  feishuSession,
} from "./helpers/public-feishu-inbox";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const installer = createArtifactFeishuInstaller(context);

function hasExactContentValue(value: unknown, expected: string): boolean {
  if (Array.isArray(value)) {
    return value.some((entry) => {
      return hasExactContentValue(entry, expected);
    });
  }
  if (typeof value === "object" && value !== null) {
    if (
      "content" in value &&
      (value as { readonly content?: unknown }).content === expected
    ) {
      return true;
    }
    return Object.values(value).some((entry) => {
      return hasExactContentValue(entry, expected);
    });
  }
  return false;
}

async function runHostBrandedDelivery(platform: FeishuPlatform) {
  const orgId = `org_feishu_brand_${randomUUID()}`;
  const admin = { ...bdd.user({ orgId }), orgId };
  type Installation = Awaited<ReturnType<typeof installer.install>>;
  const fixture: { installation?: Installation } = {};
  const owner = await publicChatActor(context, {
    actor: admin,
    optionalEnvironmentNames: ["FEISHU_CALLBACK_BASE_URL"],
    beforeWorkspaceCleanup: async () => {
      const removed = await settleIncludingAbort(() => {
        return fixture.installation?.remove() ?? Promise.resolve();
      });
      await deleteFeatureSwitchesForUser(context, admin);
      if (!removed.ok) {
        throw removed.error;
      }
    },
  });
  const installation = await owner.run(() => {
    return installer.install(admin, platform, {
      botName: "Okou Feishu",
    });
  });
  fixture.installation = installation;

  const sentBodies: { readonly content: string }[] = [];
  const apiUrl = `${installation.apiOrigin}/open-apis/im/v1`;
  server.use(
    http.post(`${apiUrl}/messages/:messageId/reply`, async ({ request }) => {
      const body = object({
        content: string(),
        reply_in_thread: boolean().optional(),
      }).parse(await request.json());
      sentBodies.push(body);
      return HttpResponse.json({
        code: 0,
        data: { message_id: `om_${randomUUID()}`, chat_id: "oc_dm" },
      });
    }),
    http.post(`${apiUrl}/messages`, async ({ request }) => {
      const body = object({ content: string() }).parse(await request.json());
      sentBodies.push(body);
      return HttpResponse.json({
        code: 0,
        data: { message_id: `om_${randomUUID()}`, chat_id: "oc_dm" },
      });
    }),
  );

  const messageId = `om_${randomUUID()}`;
  const prompt = "run with the Okou default identity";
  const execution = await owner.run(async () => {
    await installation.event(
      "im.message.receive_v1",
      {
        sender: {
          sender_id: { open_id: installation.ownerOpenId },
          sender_type: "user",
        },
        message: {
          message_id: messageId,
          chat_id: `oc_brand_${randomUUID()}`,
          chat_type: "p2p",
          message_type: "text",
          content: JSON.stringify({ text: prompt }),
        },
      },
      randomUUID(),
    );
    await flushWaitUntilForTest();
    const received = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(received.runId, received.sandboxToken);
    return received;
  });

  const answer = "Host-branded Feishu response";
  const sandboxHeaders = {
    authorization: `Bearer ${execution.sandboxToken}`,
  };
  const [activeRuns] = await Promise.all([
    createRunReadsApi(context).requestListLogs(
      admin,
      { triggerSource: platform, limit: 20 },
      [200],
    ),
    callbacks.requestAgentEvents(
      {
        runId: execution.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 1,
            message: { content: [{ type: "text", text: answer }] },
          },
        ],
      },
      sandboxHeaders,
      [200],
    ),
  ]);
  expect(
    activeRuns.body.data.some((entry) => {
      return entry.id === execution.runId && entry.prompt.includes(prompt);
    }),
  ).toBeTruthy();
  expect(execution.appendSystemPrompt ?? "").toContain("Your name is Okou.");

  await callbacks.requestAgentComplete(
    {
      runId: execution.runId,
      exitCode: 0,
      lastEventSequence: 1,
      completion: {
        cliAgentType: "claude-code",
        cliAgentSessionId: `brand-${execution.runId}`,
        cliAgentSessionHistoryDisposition: "native_only",
      },
    },
    sandboxHeaders,
    [200],
  );
  await flushWaitUntilForTest();

  const matchingReply = sentBodies.find((entry) => {
    return entry.content.includes(answer);
  });
  if (!matchingReply) {
    throw new Error(`Expected ${platform} reply containing "${answer}"`);
  }
  expect(
    hasExactContentValue(JSON.parse(matchingReply.content), "Okou"),
  ).toBeTruthy();
}

describe("Feishu and Lark branding and shared conversation public runs", () => {
  it(
    "feishu-branding-connection-004 uses Okou for Feishu asynchronous delivery",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(runHostBrandedDelivery("feishu")).resolves.toBeUndefined();
    },
  );

  it(
    "feishu-branding-connection-017 uses Okou for Lark asynchronous delivery",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(runHostBrandedDelivery("lark")).resolves.toBeUndefined();
    },
  );

  it(
    "feishu-shared-conversation-001 reuses one Feishu DM thread for concurrent input and a changed chat destination",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const inbox = await createFeishuPublicInbox(context, "feishu");
      const threadsApi = setupApp({ context, routes: chatThreadRoutes })(
        chatThreadsContract,
      );
      const beforeEvents = await accept(
        threadsApi.events({
          headers: feishuSession(context, inbox.admin),
          query: {},
        }),
        [200],
      );
      const beforeThreadIds = new Set(
        beforeEvents.body.events
          .filter((event) => {
            return event.kind === "created";
          })
          .map((event) => {
            return event.chatThreadId;
          }),
      );

      const first = inbox.message("First concurrent Feishu DM");
      const second = inbox.message("Second concurrent Feishu DM");

      const firstExec = await inbox.owner.run(async () => {
        await Promise.all([first.deliver(), second.deliver()]);
        return await inbox.next();
      });

      const movedChatId = `oc_moved_${randomUUID()}`;
      await inbox.installation.event(
        "im.message.receive_v1",
        {
          sender: {
            sender_id: { open_id: inbox.installation.ownerOpenId },
            sender_type: "user",
          },
          message: {
            message_id: `om_${randomUUID()}`,
            chat_id: movedChatId,
            chat_type: "p2p",
            message_type: "text",
            content: JSON.stringify({ text: "Third DM after chat change" }),
          },
        },
        randomUUID(),
      );
      await flushWaitUntilForTest();

      const threadEvents = await accept(
        threadsApi.events({
          headers: feishuSession(context, inbox.admin),
          query: {},
        }),
        [200],
      );
      const newThreadIds = new Set(
        threadEvents.body.events
          .filter((event) => {
            return (
              event.kind === "created" &&
              !beforeThreadIds.has(event.chatThreadId)
            );
          })
          .map((event) => {
            return event.chatThreadId;
          }),
      );
      expect(newThreadIds.size).toBe(1);

      const projected = await inbox.projected(firstExec);
      const serialized = JSON.stringify(projected);
      expect(serialized).toContain("First concurrent Feishu DM");
      expect(serialized).toContain("Second concurrent Feishu DM");
      expect(serialized).toContain("Third DM after chat change");

      const connectApi = setupApp({ context, routes: feishuConnectRoutes })(
        feishuConnectContract,
      );
      const status = await accept(
        connectApi.getStatus({ headers: feishuSession(context, inbox.admin) }),
        [200],
      );
      expect(status.body.isConnected).toBeTruthy();
    },
  );
});
