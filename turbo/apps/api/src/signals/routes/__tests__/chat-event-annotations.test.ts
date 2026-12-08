import { revokedChatEventIds } from "@okouai/api-contracts/contracts/chat-events";
import type {
  ChatEvent,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it, test } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import { TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE } from "../../../__tests__/test-timeouts";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createComputerUseBddApi } from "./helpers/api-bdd-computer-use";
import {
  executionEnvironment,
  okouTokenFromExecution,
} from "./helpers/chat-events-fixture";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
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

test(
  "computer-use.bdd-011 applies the Slack Runner's Desktop request to its launched Chat",
  { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
  async () => {
    const slack = createBddIntegrationApi(context);
    const computer = createComputerUseBddApi(context);
    const runs = createRunsApi(context);
    const chat = createChatFilesBddApi(context);
    const callbacks = createWebhookCallbackApi(context);
    const install: { ready?: boolean } = {};
    const owner = await publicChatActor(context, {
      beforeWorkspaceCleanup: async (actor) => {
        if (install.ready) {
          await slack.requestSlackDisconnect(actor, "uninstall", [200]);
        }
      },
    });
    const actor = owner.actor;
    if (!actor.orgId) {
      throw new Error("Expected an organization member");
    }
    await updateFeatureSwitchesForUser(
      context,
      { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
      { [FeatureSwitchKey.RemoteDevices]: false },
    );
    slack.configureSlackAppMocks();
    context.mocks.slack.chat.postMessage.mockResolvedValue({
      ok: true,
      channel: "C123",
      ts: "1753257600.000101",
    });
    const sender = uniqueSlackUserId();
    const workspace = await owner.run(() => {
      return slack.installSlackWorkspace(actor, {
        installerSlackUserId: sender,
      });
    });
    install.ready = true;
    const host = await computer.startComputerUseHost(actor, {
      hostName: "Canonical Slack Desktop",
    });

    const before = await chat.requestThreadEvents(actor, {}, [200]);
    if (before.status !== 200) {
      throw new Error("Expected the member's current Chat lifecycle");
    }
    const cursor = before.body.events.at(-1)?.seqId;
    const prompt = "Review the release now";
    await owner.run(() => {
      return slack.postSlackEvent(workspace.teamId, {
        type: "app_mention",
        user: sender,
        channel: "C123",
        channel_type: "channel",
        ts: "1753257600.000100",
        text: `<@${workspace.botUserId}> ${prompt}`,
      });
    });
    const execution = await runs.nextReceivedExecution(owner.runnerGroup);
    owner.rememberExecution(execution.runId, execution.sandboxToken);
    expect(execution.prompt).toContain(prompt);
    const threadId = executionEnvironment(execution).OKOU_CHAT_THREAD_ID;
    if (!threadId) {
      throw new Error("Expected a Chat for the Slack Run");
    }
    const request = await computer.createComputerUseAuthorizationRequest({
      bearer: okouTokenFromExecution(execution),
    });
    expect(request.source).toBe("chat");
    const path = new URL(request.authorizationUrl).pathname;
    expect(path).toMatch(/^\/computer-use\/authorize\/[^/]+$/u);
    const requestToken = decodeURIComponent(
      path.slice("/computer-use/authorize/".length),
    );
    await expect(
      computer.applyComputerUseAuthorizationRequest(
        actor,
        requestToken,
        host.hostId,
      ),
    ).resolves.toStrictEqual({
      ok: true,
      source: "chat",
      computerUseHostId: host.hostId,
    });

    const [after, events, runOutcome, metadata] = await Promise.all([
      chat.requestThreadEvents(
        actor,
        cursor === undefined ? {} : { sinceSeqId: cursor },
        [200],
      ),
      chat.listThreadEvents(actor, threadId),
      runs.readThreadRunOutcome(actor, threadId, execution.runId),
      chat.readThreadMetadata(actor, threadId),
    ]);
    if (after.status !== 200) {
      throw new Error("Expected the new Slack Chat lifecycle");
    }
    expect(
      after.body.events.filter(({ kind }) => {
        return kind === "created";
      }),
    ).toMatchObject([{ chatThreadId: threadId }]);
    const revoked = revokedChatEventIds(events.events);
    const inputs = events.events.filter(({ eventType, id }) => {
      return eventType === "input.prompt" && !revoked.has(id);
    });
    expect(inputs).toMatchObject([{ runId: execution.runId }]);
    expect(sourcesOf(inputs)).toMatchObject([
      { type: "source", kind: "slack" },
    ]);
    expect(runOutcome).toMatchObject({ status: "running" });
    expect(metadata.computerUseHostId).toBe(host.hostId);
    await callbacks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 0,
        completion: {
          cliAgentType: "claude-code",
          cliAgentSessionId: threadId,
          cliAgentSessionHistoryDisposition: "native_only",
        },
      },
      { authorization: `Bearer ${execution.sandboxToken}` },
      [200],
    );
    await flushWaitUntilForTest();
  },
);
