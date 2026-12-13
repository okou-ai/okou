import type {
  ChatEvent,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { describe, expect, it } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { executionEnvironment } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { uniqueSlackUserId } from "./helpers/slack-public-install";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";

const context = testContext();

function sourcesOf(events: readonly ChatEvent[]): UserMessagePart[] {
  return events.flatMap((event) => {
    if (event.eventType !== "input.prompt") {
      return [];
    }
    return event.userMessage.parts.filter((part) => {
      return part.type === "source";
    });
  });
}

describe("chat event source annotations", () => {
  it("chat-event-annotations-008 keeps a GitHub issue-comment source with its anchor", async () => {
    const actor = createBddApi(context).user({ orgRole: "org:admin" });
    const chat = createChatFilesBddApi(context);
    const href =
      "https://github.com/okou-ai/okou/issues/123#issuecomment-456789";

    const sent = await chat.requestSendEvent(
      actor,
      {
        prompt: "github linked",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "github linked" },
            { type: "source", kind: "github", href },
          ],
        },
      },
      [201],
    );
    if (sent.status !== 201) {
      throw new Error("Expected the prompt to be accepted");
    }
    const { events } = await chat.listThreadEvents(actor, sent.body.threadId);

    expect(sourcesOf(events)).toContainEqual({
      type: "source",
      kind: "github",
      href,
    });
  });
  it("chat-event-annotations-009 keeps a GitHub pull request source link", async () => {
    const actor = createBddApi(context).user({ orgRole: "org:admin" });
    const chat = createChatFilesBddApi(context);
    const href = "https://github.com/okou-ai/okou/pull/4242";

    const sent = await chat.requestSendEvent(
      actor,
      {
        prompt: "review this pull request",
        userMessage: {
          version: 1,
          parts: [
            { type: "text", text: "review this pull request" },
            { type: "source", kind: "github", href },
          ],
        },
      },
      [201],
    );
    if (sent.status !== 201) {
      throw new Error("Expected the prompt to be accepted");
    }
    const { events } = await chat.listThreadEvents(actor, sent.body.threadId);

    expect(sourcesOf(events)).toStrictEqual([
      { type: "source", kind: "github", href },
    ]);
  });
  it(
    "chat-event-annotations-001 keeps the precise Slack permalink on the member's dispatched message",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const slack = createBddIntegrationApi(context);
      const registered: { installed?: boolean } = {};
      const actor = await publicChatActor(context, {
        beforeWorkspaceCleanup: async (member) => {
          if (registered.installed) {
            await slack.requestSlackDisconnect(member, "uninstall", [200]);
          }
        },
      });
      const member = actor.actor;
      const runs = createRunsApi(context);
      const callbacks = createWebhookCallbackApi(context);
      slack.configureSlackAppMocks();
      context.mocks.slack.chat.postMessage.mockResolvedValue({
        ok: true,
        channel: "C123",
        ts: "1753257600.000200",
      });
      const person = uniqueSlackUserId();
      const workspace = await actor.run(() => {
        return slack.installSlackWorkspace(member, {
          installerSlackUserId: person,
        });
      });
      registered.installed = true;
      await actor.run(() => {
        return slack.postSlackEvent(workspace.teamId, {
          type: "app_mention",
          user: person,
          channel: "C123",
          channel_type: "channel",
          ts: "1753257600.000100",
          text: `<@${workspace.botUserId}> Review the release checklist`,
        });
      });
      const execution = await runs.nextReceivedExecution(actor.runnerGroup);
      actor.rememberExecution(execution.runId, execution.sandboxToken);
      const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
      if (!threadId) {
        throw new Error(
          "Expected a public conversation linked to the Slack mention",
        );
      }
      const chat = createChatFilesBddApi(context);
      const { events } = await chat.listThreadEvents(member, threadId);
      const launched = events.filter((event) => {
        return (
          event.eventType === "input.prompt" && event.runId === execution.runId
        );
      });
      expect(sourcesOf(launched)).toStrictEqual([
        {
          type: "source",
          kind: "slack",
          href: "https://vm0.slack.com/archives/C123/p1753257600000100",
        },
      ]);

      const headers = { authorization: `Bearer ${execution.sandboxToken}` };
      await callbacks.requestAgentEvents(
        {
          runId: execution.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: {
                content: [
                  { type: "text", text: "The release checklist is ready." },
                ],
              },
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
          lastEventSequence: 1,
          completion: {
            cliAgentType: "claude-code",
            cliAgentSessionId: threadId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        headers,
        [200],
      );
      await flushWaitUntilForTest();
      await expect(
        runs.readThreadRunOutcome(member, threadId, execution.runId),
      ).resolves.toMatchObject({ status: "completed" });
    },
  );
});
