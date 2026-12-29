import { randomUUID, verify } from "node:crypto";
import { listImageStyles } from "@okouai/core/resource-registry";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { chatThreadFollowupContract } from "@okouai/api-contracts/contracts/chat-thread-followup";
import {
  chatThreadModelSelectionContract,
  chatThreadsContract,
  type UserMessageDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { describe, expect, it } from "vitest";
import { WebPushError } from "web-push";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { createDeferredPromise } from "../../utils";
import { chatThreadRoutes } from "../chat-threads";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import {
  channelsPublishedTo,
  publishedChannelMessages,
} from "./helpers/realtime-publications";
import { createApnsFixture, registerIosPush } from "./helpers/ios-push";
import { addPersonalSubscription } from "./helpers/personal-subscription";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import {
  OPENROUTER_URL,
  openRouterTextRequest,
  openRouterTextResponse,
} from "./helpers/openrouter";
import { HttpResponse, http } from "msw";
import { server } from "../../../mocks/server";
import {
  installS3Fixture,
  uploadTemplateFile,
} from "./helpers/template-publish-fixture";

const context = testContext();
const fixture = createChatEventsFixture(context);
const runs = createRunsApi(context);
const webhooks = createWebhookCallbackApi(context);

type ChatOwner = Awaited<ReturnType<typeof publicChatActor>>;

async function launch(
  owner: ChatOwner,
  prompt: string,
  userMessage?: UserMessageDocument,
) {
  const clientEventId = randomUUID();
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: owner.model,
        prompt,
        clientEventId,
        ...(userMessage ? { userMessage } : {}),
      },
      [201],
    ),
    [201],
  );
  const execution = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  return {
    runId: execution.runId,
    threadId: sent.body.threadId,
    clientEventId,
    executionPrompt: execution.prompt,
    sandboxToken: execution.sandboxToken,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

async function latestInputEventId(
  actor: ApiTestUser,
  threadId: string,
): Promise<string> {
  const { events } = await fixture.chat.listThreadEvents(actor, threadId);
  const latest = events
    .filter((event) => {
      return event.eventType === "input.prompt";
    })
    .at(-1);
  if (!latest) {
    throw new Error(`Expected visible input.prompt event in ${threadId}`);
  }
  return latest.id;
}

async function suggestFollowup(
  actor: ApiTestUser,
  threadId: string,
  userEventId: string,
) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  return await accept(
    setupApp({ context, routes: chatThreadRoutes })(
      chatThreadFollowupContract,
    ).suggest({
      headers: { authorization: "Bearer clerk-session" },
      params: { id: threadId },
      body: { userEventId },
    }),
    [200],
  );
}

async function failedRunReads(
  options: {
    readonly model?: string | null;
    readonly clearPreference?: boolean;
    readonly beforeSend?: (owner: ChatOwner) => Promise<void>;
    readonly afterDispatch?: (owner: ChatOwner) => Promise<void>;
  },
  failure: { readonly error: string; readonly failureReason: string },
) {
  const owner = await publicChatActor(context);
  await options.beforeSend?.(owner);
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: options.model === undefined ? owner.model : options.model,
        prompt: "Summarize the quarterly report",
        clientEventId: randomUUID(),
      },
      [201],
    ),
    [201],
  );
  const execution = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  if (options.clearPreference) {
    await fixture.api.updateUserModelPreference(owner.actor, null);
  }
  await options.afterDispatch?.(owner);
  await webhooks.requestAgentComplete(
    { runId: execution.runId, exitCode: 1, ...failure },
    { authorization: `Bearer ${execution.sandboxToken}` },
    [200],
  );
  const [{ events }, rows, outcome] = await Promise.all([
    fixture.chat.listThreadEvents(owner.actor, sent.body.threadId),
    fixture.chat.listThreadEventRows(owner.actor, sent.body.threadId),
    runs.readThreadRunOutcome(owner.actor, sent.body.threadId, execution.runId),
  ]);
  return {
    owner,
    threadId: sent.body.threadId,
    runId: execution.runId,
    execution,
    failed: events.filter((event) => {
      return (
        event.eventType === "run.failed" && event.runId === execution.runId
      );
    }),
    linkedPrompts: rows.filter((row) => {
      return row.eventType === "input.prompt" && row.runId !== null;
    }),
    outcome,
  };
}

async function expectPresentedFailure(
  failure: { readonly error: string; readonly failureReason: string },
  content: string,
) {
  const reads = await failedRunReads({ clearPreference: true }, failure);
  expect(reads.failed).toMatchObject([
    { content, failureReason: failure.failureReason },
  ]);
  expect(reads.outcome).toMatchObject({
    status: "failed",
    failureReason: failure.failureReason,
  });
  expect(reads.linkedPrompts).toHaveLength(1);
}

describe("CHAT-02: failed chat callbacks", () => {
  it(
    "chat-callbacks.bdd-045 presents a personal subscription's low balance across chat and detail reads",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedFailure(
          {
            error: "Credit balance is too low",
            failureReason: "provider_insufficient_credits",
          },
          "Your connected subscription account has insufficient balance.",
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-046 presents Okou credits exhausted during a personal subscription Run across chat and detail reads",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedFailure(
          {
            error: "insufficient_credits",
            failureReason: "insufficient_credits",
          },
          "insufficient_credits",
        ),
      ).resolves.toBeUndefined();
    },
  );

  it("chat-callbacks.bdd-082 keeps Auto credential failures out of personal subscription recovery", async () => {
    const reads = await failedRunReads(
      { model: "auto" },
      {
        error: '401: {"message":"User not found.","code":401}',
        failureReason: "invalid_credentials",
      },
    );
    expect(reads.execution.piModelConfig).toMatchObject({
      provider: "openrouter",
      catalogModel: "auto",
    });
    expect(reads.failed).toMatchObject([
      {
        failureReason: "unknown",
        content: "Oops, something went wrong. Please try again later.",
      },
    ]);
    expect(reads.outcome).toMatchObject({
      status: "failed",
      failureReason: "unknown",
    });
  });

  it(
    "chat-callbacks.bdd-059 keeps credential recovery state for revoked personal credentials",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const reads = await failedRunReads(
        { model: "claude-opus-5-5" },
        {
          error: "401 OAuth access token has been revoked",
          failureReason: "invalid_credentials",
        },
      );
      expect(reads.failed).toMatchObject([
        {
          failureReason: "invalid_credentials",
          content: "Oops, something went wrong. Please try again later.",
        },
      ]);
      expect(reads.outcome).toMatchObject({
        status: "failed",
        failureReason: "invalid_credentials",
      });
      expect(reads.execution.secretConnectorMap).toMatchObject({
        CLAUDE_CODE_OAUTH_TOKEN: "claude-code-oauth-token",
      });
    },
  );

  it(
    "chat-callbacks.bdd-060 recovers a reconnect-required personal subscription after the token is replaced",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const reads = await failedRunReads(
        { model: "claude-opus-5-5" },
        {
          error: "401 OAuth access token has been revoked",
          failureReason: "reconnect_required",
        },
      );
      expect(reads.failed).toMatchObject([
        {
          failureReason: "reconnect_required",
          content: "Oops, something went wrong. Please try again later.",
        },
      ]);
      expect(reads.outcome).toMatchObject({
        status: "failed",
        failureReason: "reconnect_required",
      });
      expect(reads.execution.secretConnectorMap).toMatchObject({
        CLAUDE_CODE_OAUTH_TOKEN: "claude-code-oauth-token",
      });
      const { owner } = reads;
      createRouteMocks(context).clerk.session(
        owner.actor.userId,
        owner.actor.orgId,
        owner.actor.orgRole,
      );
      const replaced = await accept(
        setupApp({ context, routes: meModelProvidersUpsertRoutes })(
          personalModelProvidersMainContract,
        ).upsert({
          headers: { authorization: "Bearer clerk-session" },
          body: {
            type: "claude-code-oauth-token",
            secret: "bdd-replaced-claude-token",
          },
        }),
        [200],
      );
      expect(replaced.body.provider.id).toBe(owner.providerId);
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: "claude-opus-5-5",
            prompt: "Try the report again",
            threadId: reads.threadId,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        [201],
      );
      const retry = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(retry.runId, retry.sandboxToken);
      await fixture.completeChatRunOk(retry.runId, {
        authorization: `Bearer ${retry.sandboxToken}`,
      });
      await expect(
        runs.readThreadRunOutcome(owner.actor, reads.threadId, retry.runId),
      ).resolves.toMatchObject({ status: "completed" });
    },
  );

  it(
    "chat-callbacks.bdd-053 keeps ChatGPT (Codex) subscription recovery on a Web Run after the default changes",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const reads = await failedRunReads(
        {
          model: "gpt-6-astra",
          beforeSend: async (owner) => {
            await addPersonalSubscription(
              context,
              owner.actor,
              "codex-oauth-token",
            );
            await fixture.api.updateUserModelPreference(
              owner.actor,
              "gpt-6-astra",
            );
          },
          afterDispatch: async (owner) => {
            await fixture.api.updateUserModelPreference(
              owner.actor,
              "claude-fable-5-1",
            );
          },
        },
        {
          error:
            "You've hit your usage limit. Upgrade to Pro or try again later.",
          failureReason: "usage_limit",
        },
      );
      expect(reads.failed).toMatchObject([
        {
          failureReason: "usage_limit",
          content:
            "Your model provider's usage allowance has been reached. Check your provider's usage limits or choose a different model or account.",
        },
      ]);
      expect(reads.outcome).toMatchObject({
        status: "failed",
        failureReason: "usage_limit",
      });
      expect(reads.execution.secretConnectorMap).toMatchObject({
        CHATGPT_ACCESS_TOKEN: "codex-oauth-token",
      });
      expect(reads.execution.environment?.OPENAI_MODEL).toBe("gpt-6-astra");
    },
  );
});

async function completedRunWithDevice(
  beforeCompletion: (args: {
    readonly owner: ChatOwner;
    readonly threadId: string;
  }) => Promise<void>,
) {
  const owner = await publicChatActor(context);
  const orgId = owner.actor.orgId;
  if (!orgId) {
    throw new Error("Expected the device owner's workspace");
  }
  const apns = createApnsFixture(context);
  await registerIosPush(context, { userId: owner.actor.userId, orgId });
  const run = await launch(owner, "Prepare the weekly summary");
  await beforeCompletion({ owner, threadId: run.threadId });
  await fixture.completeChatRunOk(run.runId, run.headers);
  return apns.requests.map((request) => {
    return request.payload;
  });
}

describe("CHAT-02: push notification gating", () => {
  it("keeps Web Push subscriptions on 503 and removes them on 404 or 410", async () => {
    const owner = await publicChatActor(context);
    fixture.chatCallbacks.enableVapid();
    const { registerPushSubscription } = fixture.chatCallbacks;
    const missing = await registerPushSubscription(owner.actor);
    const gone = await registerPushSubscription(owner.actor);
    const unavailable = await registerPushSubscription(owner.actor);
    const send = context.mocks.webpush.sendNotification;
    send.mockImplementation(({ endpoint }) => {
      const status = endpoint === missing ? 404 : endpoint === gone ? 410 : 503;
      return Promise.reject(
        new WebPushError(
          "Push rejected",
          status,
          { "x-request-id": "provider-request-id" },
          "Provider response",
          endpoint,
        ),
      );
    });

    const first = await launch(owner, "Check the build");
    await fixture.failChatRun(first.runId, first.headers, "Build failed");
    const targets = () => {
      return send.mock.calls
        .map(([target]) => {
          return target.endpoint;
        })
        .sort();
    };
    expect(targets()).toStrictEqual([missing, gone, unavailable].sort());

    send.mockClear();
    send.mockResolvedValue(undefined);
    const next = await launch(owner, "Check the next build");
    await fixture.failChatRun(next.runId, next.headers, "Build failed");
    expect(targets()).toStrictEqual([unavailable]);
  });

  it(
    "chat-callbacks.bdd-079 sends only a cleared badge for a muted thread",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const payloads = await completedRunWithDevice(
        async ({ owner, threadId }) => {
          await fixture.chat.requestSetThreadMuted(
            owner.actor,
            threadId,
            true,
            [204],
          );
        },
      );
      expect(payloads).toStrictEqual([{ aps: { badge: 0 } }]);
    },
  );

  it(
    "chat-callbacks.bdd-080 sends no native alert when the member has no workspace membership",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const payloads = await completedRunWithDevice(() => {
        context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue(
          { data: [] },
        );
        context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
          { data: [] },
        );
        return Promise.resolve();
      });
      expect(payloads).toStrictEqual([]);
    },
  );
});

function assistantText(sequenceNumber: number, text: string, id?: string) {
  return {
    type: "assistant",
    sequenceNumber,
    message: {
      ...(id === undefined ? {} : { id }),
      content: [{ type: "text", text }],
    },
  };
}

async function runOutputs(
  threadOwner: ChatOwner,
  threadId: string,
  runId: string,
) {
  const { events } = await fixture.chat.listThreadEvents(
    threadOwner.actor,
    threadId,
  );
  return events.filter((event) => {
    return event.eventType === "output.message" && event.runId === runId;
  });
}

describe("CHAT-02: chat output extraction and terminal callbacks", () => {
  it(
    "chat-callbacks.bdd-006 silently degrades every generated callback feature while sending the generic notification",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      captureGeneratedText({ failAll: true });
      const owner = await publicChatActor(context);
      fixture.chatCallbacks.enableVapid();
      await fixture.chatCallbacks.registerPushSubscription(owner.actor);
      const run = await launch(owner, "Explain the upcoming release plan");
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [assistantText(0, "The main answer survives")],
        },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 0,
      });
      const [{ events }, thread] = await Promise.all([
        fixture.chat.listThreadEvents(owner.actor, run.threadId),
        fixture.chat.requestReadThreadMetadata(
          owner.actor,
          run.threadId,
          [200],
        ),
      ]);
      expect(
        events
          .filter((event) => {
            return event.eventType === "output.message";
          })
          .map((event) => {
            return event.content;
          }),
      ).toStrictEqual(["The main answer survives"]);
      expect(thread.body).toMatchObject({ title: null });
      expect(
        context.mocks.webpush.sendNotification.mock.calls.map((call) => {
          return JSON.parse(String(call[1])) as unknown;
        }),
      ).toStrictEqual([
        expect.objectContaining({ body: "Your task is complete" }),
      ]);
    },
  );

  it(
    "chat-callbacks.bdd-036 keeps every acknowledged assistant event as output",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const run = await launch(owner, "Stream the answer");
      for (const event of [
        assistantText(0, "Partial streamed answer"),
        assistantText(1, "Terminal DB answer"),
      ]) {
        await webhooks.requestAgentEvents(
          { runId: run.runId, events: [event] },
          run.headers,
          [200],
        );
      }
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 1,
      });
      const outputs = await runOutputs(owner, run.threadId, run.runId);
      expect(
        outputs.map((output) => {
          return output.content;
        }),
      ).toStrictEqual(["Partial streamed answer", "Terminal DB answer"]);
    },
  );

  it(
    "chat-callbacks.bdd-038 keeps normalized Claude text blocks apart across a tool-only event",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const run = await launch(owner, "Read the file and explain");
      const messageId = `msg_${randomUUID()}`;
      const batch = [
        assistantText(0, "text A", messageId),
        {
          type: "assistant",
          sequenceNumber: 1,
          message: {
            id: messageId,
            content: [
              {
                type: "tool_use",
                id: `toolu_${randomUUID()}`,
                name: "Read",
                input: { file_path: "/workspace/notes.md" },
              },
            ],
          },
        },
        assistantText(2, "text B", messageId),
        assistantText(3, "text C", messageId),
      ];
      for (let attempt = 0; attempt < 2; attempt++) {
        await webhooks.requestAgentEvents(
          { runId: run.runId, events: batch },
          run.headers,
          [200],
        );
      }
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 3,
      });
      const outputs = await runOutputs(owner, run.threadId, run.runId);
      expect(
        outputs.map(({ content, runEventId, sequenceNumber }) => {
          return { content, runEventId, sequenceNumber };
        }),
      ).toStrictEqual([
        { content: "text A", runEventId: "event:0", sequenceNumber: 0 },
        { content: "text B", runEventId: "event:2", sequenceNumber: 2 },
        { content: "text C", runEventId: "event:3", sequenceNumber: 3 },
      ]);
      expect(
        new Set(
          outputs.map((output) => {
            return output.id;
          }),
        ).size,
      ).toBe(3);
    },
  );
});

async function runWithQueuedMessage(owner: ChatOwner, queued: string) {
  const run = await launch(owner, "Draft the release notes");
  await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: owner.model,
        prompt: queued,
        threadId: run.threadId,
        clientEventId: randomUUID(),
      },
      [201],
    ),
    [201],
  );
  return run;
}

async function promptRuns(owner: ChatOwner, threadId: string, prompt: string) {
  const rows = await fixture.chat.listThreadEventRows(owner.actor, threadId);
  return rows.filter((row) => {
    return (
      row.eventType === "input.prompt" &&
      row.runId !== null &&
      JSON.stringify(row.payload).includes(prompt)
    );
  });
}

describe("CHAT-02: queued input after terminal callbacks", () => {
  it(
    "chat-callbacks.bdd-035 auto-sends the queued message after durable assistant output",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const queued = "Then summarize the open questions";
      const owner = await publicChatActor(context);
      const run = await runWithQueuedMessage(owner, queued);
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            assistantText(0, "DB-complete streamed answer"),
            { type: "system", sequenceNumber: 1, subtype: "status" },
          ],
        },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 1,
      });
      const next = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(next.runId, next.sandboxToken);
      expect(next.runId).not.toBe(run.runId);
      expect(next.prompt).toBe(queued);
      const { events } = await fixture.chat.listThreadEvents(
        owner.actor,
        run.threadId,
      );
      const forRun = events.filter((event) => {
        return event.runId === run.runId;
      });
      expect(
        forRun
          .filter((event) => {
            return event.eventType === "output.message";
          })
          .map((event) => {
            return event.content;
          }),
      ).toStrictEqual(["DB-complete streamed answer"]);
      expect(
        forRun.filter((event) => {
          return event.eventType === "run.completed";
        }),
      ).toHaveLength(1);
    },
  );

  it.each(["before", "after"])(
    "chat-callbacks.bdd-034 recovers the interrupted turn when the cancel notification finishes %s replacement dispatch",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (order) => {
      const queued = "Continue after the cancelled run";
      const dispatched: string[] = [];
      const replacementReceived = createDeferredPromise<void>(context.signal);
      const owner = await publicChatActor(context, {
        runner: {
          reply: ({ runnerId, heartbeatGeneration, executionContext }) => {
            const { runId } = executionContext;
            dispatched.push(runId);
            if (dispatched.length === 2) {
              replacementReceived.resolve();
            }
            return HttpResponse.json({
              runnerId,
              heartbeatGeneration,
              runId,
              disposition: "accepted",
            });
          },
        },
      });
      const run = await runWithQueuedMessage(owner, queued);
      const cancellationStarted = createDeferredPromise<void>(context.signal);
      if (order === "after") {
        // Keep the cancellation callback pending until the Runner has the prompt.
        context.mocks.runnerControl.mockImplementation(async (action) => {
          if (action === "cancel") {
            cancellationStarted.resolve();
            await replacementReceived.promise;
          }
          return undefined;
        });
      }
      const cancellation = runs.requestCancelRun(owner.actor, run.runId, [200]);
      if (order === "before") {
        await cancellation;
      } else {
        await cancellationStarted.promise;
      }
      const completed = await webhooks.requestAgentComplete(
        {
          runId: run.runId,
          exitCode: 0,
          completion: {},
        },
        run.headers,
        [200],
      );
      await cancellation;
      expect(completed.body).toStrictEqual({ success: true, status: "failed" });
      const replacement = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(replacement.runId, replacement.sandboxToken);
      expect(context.mocks.runnerControl).toHaveBeenCalledWith("cancel", {
        runIds: [run.runId],
        mode: "cooperative",
      });
      expect(dispatched).toStrictEqual([run.runId, replacement.runId]);
      expect(replacement.prompt).toContain(queued);
      expect(replacement.prompt).toContain("# Incomplete Rounds Context");
      expect(replacement.prompt).toContain("RUN_STATUS: cancelled");
      expect(replacement.prompt).toContain("User: Draft the release notes");
      expect(replacement.appendSystemPrompt ?? "").not.toContain(
        "# Incomplete Rounds Context",
      );
      await expect(
        runs.readThreadRunOutcome(owner.actor, run.threadId, run.runId),
      ).resolves.toMatchObject({ status: "cancelled" });
      const rows = await fixture.chat.listThreadEventRows(
        owner.actor,
        run.threadId,
      );
      const markers = rows.filter((event) => {
        return event.runId === run.runId && event.eventType === "run.cancelled";
      });
      expect(markers).toHaveLength(1);
      expect(
        publishedChannelMessages(
          context.mocks,
          `chatThreadMessageCreated:${run.threadId}`,
        ),
      ).toContainEqual(
        expect.objectContaining({
          payload: { syncThroughSeqId: markers[0]?.seqId },
        }),
      );
      await expect(
        promptRuns(owner, run.threadId, queued),
      ).resolves.toMatchObject([{ runId: replacement.runId }]);
    },
  );
});

const jsonPrompt = "How do I parse a JSON document?";

async function completedThenRunning(owner: ChatOwner) {
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: "claude-opus-5-5",
        prompt: jsonPrompt,
        clientEventId: randomUUID(),
      },
      [201],
    ),
    [201],
  );
  const first = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(first.runId, first.sandboxToken);
  const firstHeaders = { authorization: `Bearer ${first.sandboxToken}` };
  await fixture.completeChatRunOk(first.runId, firstHeaders);
  await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: "claude-opus-5-5",
        prompt: "Now explain streaming parsers",
        threadId: sent.body.threadId,
        clientEventId: randomUUID(),
      },
      [201],
    ),
    [201],
  );
  const second = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(second.runId, second.sandboxToken);
  return {
    firstRunId: first.runId,
    threadId: sent.body.threadId,
    second: {
      runId: second.runId,
      headers: { authorization: `Bearer ${second.sandboxToken}` },
    },
  };
}

/** OpenRouter text boundary: record each generated feature's user content. */
function captureGeneratedText(replies: {
  readonly title?: string;
  readonly followup?: Readonly<Record<string, string>>;
  readonly other?: string;
  readonly failAll?: boolean;
  readonly failStatus?: number;
  readonly failFollowups?: { readonly status: number; readonly body: string };
}) {
  const recorded = {
    title: [] as string[],
    followups: [] as { readonly system: string; readonly user: string }[],
    other: [] as string[],
  };
  server.use(
    http.post(OPENROUTER_URL, async ({ request }) => {
      const parsed = openRouterTextRequest(await request.json());
      const system = parsed.messages
        .filter((message) => {
          return message.role === "system";
        })
        .map((message) => {
          return message.content;
        })
        .join("\n");
      const user = parsed.messages
        .filter((message) => {
          return message.role !== "system";
        })
        .map((message) => {
          return message.content;
        })
        .join("\n");
      const isTitle = system.includes("Generate a short, descriptive title");
      const isFollowup =
        parsed.model === "google/gemini-3.8-flash" ||
        system.includes("recommended follow-up message");
      if (isTitle) {
        recorded.title.push(user);
      } else if (isFollowup) {
        recorded.followups.push({ system, user });
      } else {
        recorded.other.push(user);
      }
      if (replies.failAll) {
        const status = replies.failStatus ?? 429;
        return HttpResponse.json(
          { error: { code: status, status: "UNAVAILABLE" } },
          { status },
        );
      }
      if (isFollowup && replies.failFollowups) {
        return new HttpResponse(replies.failFollowups.body, {
          status: replies.failFollowups.status,
        });
      }
      return openRouterTextResponse(
        isTitle
          ? (replies.title ?? "Untitled")
          : isFollowup
            ? JSON.stringify(replies.followup ?? {})
            : (replies.other ?? JSON.stringify([])),
      );
    }),
  );
  return recorded;
}

describe("first-turn chat titles", () => {
  it("keeps 29 visible characters until completion and titles the final answer once", async () => {
    const generated = captureGeneratedText({ title: "Runner handoff delays" });
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const prompt = "find work API runner delays 👩‍💻";
    const run = await launch(owner, prompt);
    const read = () => {
      return fixture.readThreadProjection(owner.actor, run.threadId);
    };
    await expect(read()).resolves.toMatchObject({ title: prompt });
    const answer = "Investigate missed runs during Runner handoff";
    await webhooks.requestAgentEvents(
      {
        runId: run.runId,
        events: [assistantText(0, "Checking logs"), assistantText(1, answer)],
      },
      run.headers,
      [200],
    );
    expect(generated.title).toStrictEqual([]);
    const complete = () => {
      return fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 1,
      });
    };
    await Promise.all([complete(), complete()]);
    await expect(read()).resolves.toMatchObject({
      title: "Runner handoff delays",
    });
    expect(generated.title).toStrictEqual([
      JSON.stringify({ userRequest: prompt, assistantReply: answer }),
    ]);
  });

  it("titles 30 characters at launch even before a reply", async () => {
    const generated = captureGeneratedText({ title: "Quarterly sales" });
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const prompt = "Review quarterly sales figures";
    const run = await launch(owner, prompt);
    expect(generated.title).toStrictEqual([prompt]);
    await expect(
      fixture.chat.readThreadMetadata(owner.actor, run.threadId),
    ).resolves.toMatchObject({ title: "Quarterly sales" });
    await webhooks.requestAgentEvents(
      { runId: run.runId, events: [assistantText(0, "Sales grew")] },
      run.headers,
      [200],
    );
    await fixture.completeChatRunOk(run.runId, run.headers, {
      lastEventSequence: 0,
    });
    expect(generated.title).toStrictEqual([prompt]);
  });

  it("skips title generation when the member renames the provisional title", async () => {
    const generated = captureGeneratedText({ title: "Unwanted rename" });
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const run = await launch(owner, "find work api service");
    await fixture.chat.renameThread(
      owner.actor,
      run.threadId,
      "My API backlog",
    );
    await webhooks.requestAgentEvents(
      {
        runId: run.runId,
        events: [assistantText(0, "Review unread project chats")],
      },
      run.headers,
      [200],
    );
    await fixture.completeChatRunOk(run.runId, run.headers, {
      lastEventSequence: 0,
    });
    await expect(
      fixture.chat.readThreadMetadata(owner.actor, run.threadId),
    ).resolves.toMatchObject({ title: "My API backlog" });
    expect(generated.title).toStrictEqual([]);
  });

  it("honors a manual rename even if the member restores the original text during generation", async () => {
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const prompt = "find work API";
    const run = await launch(owner, prompt);
    const requested = createDeferredPromise<void>(context.signal);
    const release = createDeferredPromise<string>(context.signal);
    fixture.chatCallbacks.mockOpenRouterCompletions(async (body) => {
      if (
        body.messages[0]?.content.includes(
          "Generate a short, descriptive title",
        )
      ) {
        requested.resolve();
        return await release.promise;
      }
      return "Notification summary";
    });
    fixture.chatCallbacks.mockChatOutputEvents([
      assistantText(0, "Fix unread queries"),
    ]);
    const completing = fixture.completeChatRunOk(run.runId, run.headers);
    await requested.promise;
    await fixture.chat.renameThread(
      owner.actor,
      run.threadId,
      "My API backlog",
    );
    await fixture.chat.renameThread(owner.actor, run.threadId, prompt);
    release.resolve("Stale generated title");
    await completing;
    await expect(
      fixture.readThreadProjection(owner.actor, run.threadId),
    ).resolves.toMatchObject({ title: prompt });
  });

  it.each(["failed", "cancelled"])(
    "keeps the provisional title after a %s first run",
    async (status) => {
      const generated = captureGeneratedText({});
      const owner = await publicChatActor(context, { stripeTransport: "http" });
      const prompt = "查找 API 问题";
      const run = await launch(owner, prompt);
      if (status === "cancelled") {
        await fixture.cancelChatRun(owner.actor, run.runId, run.headers);
      } else {
        await fixture.failChatRun(run.runId, run.headers, "Task failed");
      }
      await expect(
        fixture.readThreadProjection(owner.actor, run.threadId),
      ).resolves.toMatchObject({ title: prompt });
      expect(generated.title).toStrictEqual([]);
    },
  );

  it("does not retry an unavailable first title when the next prompt arrives", async () => {
    const generated = captureGeneratedText({ failAll: true });
    const owner = await publicChatActor(context, { stripeTransport: "http" });
    const { threadId, second } = await completedThenRunning(owner);
    await fixture.completeChatRunOk(second.runId, second.headers);
    await expect(
      fixture.chat.readThreadMetadata(owner.actor, threadId),
    ).resolves.toMatchObject({ title: null });
    expect(generated.title).toStrictEqual([jsonPrompt]);
  });
});

describe("CHAT-02: auto-send across a model switch", () => {
  it(
    "chat-callbacks.bdd-070 resumes the CLI session when the queued model stays in the same family",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { threadId, second } = await completedThenRunning(owner);
      createRouteMocks(context).clerk.session(
        owner.actor.userId,
        owner.actor.orgId,
        owner.actor.orgRole,
      );
      await accept(
        setupApp({ context, routes: chatThreadRoutes })(
          chatThreadModelSelectionContract,
        ).update({
          headers: { authorization: "Bearer clerk-session" },
          params: { id: threadId },
          body: { model: "claude-fable-5-1" },
        }),
        [204],
      );
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: "claude-fable-5-1",
            prompt: "Compare it with the DOM approach",
            threadId,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        [201],
      );
      await fixture.completeChatRunOk(second.runId, second.headers);
      const resumed = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(resumed.runId, resumed.sandboxToken);
      expect(resumed.prompt).toBe("Compare it with the DOM approach");
      expect(resumed.continueSession).toBeTruthy();
      expect(resumed.environment?.["ANTHROPIC_MODEL"]).toBe("claude-fable-5-1");
    },
  );

  it(
    "chat-callbacks.bdd-069 rejects a queued message whose model the workspace no longer offers",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const titleRequests = captureGeneratedText({
        title: "Working with JSON",
      });
      const owner = await publicChatActor(context);
      const { threadId, second } = await completedThenRunning(owner);
      const queued = "Then show a streaming example";
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: "claude-opus-5-5",
            prompt: queued,
            threadId,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        [201],
      );
      await createAuthDeviceSupportApi(context).deletePersonalModelProvider(
        owner.actor,
        "claude-code-oauth-token",
        [204],
      );
      const secondAnswer = "Streaming parsers emit tokens incrementally";
      await webhooks.requestAgentEvents(
        { runId: second.runId, events: [assistantText(0, secondAnswer)] },
        second.headers,
        [200],
      );
      await fixture.completeChatRunOk(second.runId, second.headers, {
        lastEventSequence: 0,
      });
      const { events } = await fixture.chat.listThreadEvents(
        owner.actor,
        threadId,
      );
      expect(events).toContainEqual(
        expect.objectContaining({
          eventType: "input.rejected",
          error: "conflict",
        }),
      );
      await expect(promptRuns(owner, threadId, queued)).resolves.toStrictEqual(
        [],
      );
      expect(titleRequests.title).toStrictEqual([
        expect.stringContaining(jsonPrompt),
      ]);
      expect(titleRequests.title[0]).not.toContain(secondAnswer);
    },
  );
});

async function completedNotifications(presenceOrg: "same-org" | "other-org") {
  captureGeneratedText({ failAll: true });
  const owner = await publicChatActor(context);
  const orgId = owner.actor.orgId;
  if (!orgId) {
    throw new Error("Expected the notified member's workspace");
  }
  const foregroundOrg =
    presenceOrg === "same-org" ? orgId : `org_${randomUUID()}`;
  const foreground = `user-org-foreground:${owner.actor.userId}:${foregroundOrg}`;
  const presenceQueries: unknown[][] = [];
  context.mocks.ably.presenceGet.mockImplementation((channel, params) => {
    presenceQueries.push([channel, params]);
    return Promise.resolve({
      items: channel === foreground ? [{ clientId: owner.actor.userId }] : [],
    });
  });
  fixture.chatCallbacks.enableVapid();
  const apns = createApnsFixture(context);
  await fixture.chatCallbacks.registerPushSubscription(owner.actor);
  // Both registrations configure the signed-in session; register in order.
  await registerIosPush(context, { userId: owner.actor.userId, orgId });
  const run = await launch(owner, "Prepare the board update");
  await webhooks.requestAgentEvents(
    {
      runId: run.runId,
      events: [assistantText(0, "The board update is ready")],
    },
    run.headers,
    [200],
  );
  await fixture.completeChatRunOk(run.runId, run.headers, {
    lastEventSequence: 0,
  });
  const { events } = await fixture.chat.listThreadEvents(
    owner.actor,
    run.threadId,
  );
  return {
    ownChannel: `user-org-foreground:${owner.actor.userId}:${orgId}`,
    run,
    presenceQueries,
    webPushes: context.mocks.webpush.sendNotification.mock.calls.length,
    apns: apns.requests.map((request) => {
      return request.payload;
    }),
    completed: events.filter((event) => {
      return event.eventType === "run.completed" && event.runId === run.runId;
    }),
  };
}

describe("CHAT-02: completed chat callback notifications", () => {
  it(
    "chat-callbacks.bdd-015 withholds Web Push for same-workspace foreground presence while delivering the native alert",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const result = await completedNotifications("same-org");
      expect(result.presenceQueries).toContainEqual([
        result.ownChannel,
        expect.objectContaining({ limit: 1 }),
      ]);
      expect(result.webPushes).toBe(0);
      expect(result.apns).toStrictEqual([
        expect.objectContaining({
          aps: expect.objectContaining({
            alert: expect.objectContaining({ body: "Your task is complete" }),
            sound: "default",
            badge: 1,
          }),
          okou: expect.objectContaining({
            threadId: result.run.threadId,
            runId: result.run.runId,
            notificationId: `${result.run.runId}:completed`,
          }),
        }),
      ]);
      expect(result.completed).toHaveLength(1);
    },
  );

  it(
    "chat-callbacks.bdd-017 sends Web Push when the member is foreground only in another workspace",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const result = await completedNotifications("other-org");
      expect(result.presenceQueries).toContainEqual([
        result.ownChannel,
        expect.objectContaining({ limit: 1 }),
      ]);
      expect(result.webPushes).toBe(1);
      expect(result.apns).toStrictEqual([
        expect.objectContaining({
          aps: expect.objectContaining({ sound: "default", badge: 1 }),
          okou: expect.objectContaining({
            notificationId: `${result.run.runId}:completed`,
          }),
        }),
      ]);
      expect(result.completed).toHaveLength(1);
    },
  );

  it(
    "chat-callbacks.bdd-081 titles and summarizes the push with the member's own request, not the injected Run context",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const generated = captureGeneratedText({ other: "Rollout risks listed" });
      const owner = await publicChatActor(context);
      fixture.chatCallbacks.enableVapid();
      await fixture.chatCallbacks.registerPushSubscription(owner.actor);
      const linked = await fixture.chat.createThread(owner.actor, {
        title: "Q3 plan",
      });
      const request = "Summarize the rollout risks for ";
      const run = await launch(owner, request, {
        version: 1,
        parts: [
          { type: "text", text: request },
          {
            type: "chat_thread",
            threadId: linked.id,
            titleSnapshot: "Q3 plan",
          },
        ],
      });
      // The Runner prompt leads with context the member did not type.
      expect(run.executionPrompt).toMatch(/^# Referenced conversations/);
      await webhooks.requestAgentEvents(
        { runId: run.runId, events: [assistantText(0, "Three risks found")] },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 0,
      });

      const ownRequest = `${request}[Q3 plan](/chats/${linked.id})`;
      expect(
        context.mocks.webpush.sendNotification.mock.calls.map((call) => {
          return JSON.parse(String(call[1])) as unknown;
        }),
      ).toStrictEqual([
        {
          title: ownRequest.slice(0, 60),
          body: "Rollout risks listed",
          url: expect.stringContaining(`/chats/${run.threadId}`),
        },
      ]);
      const summaryRequests = generated.other.filter((input) => {
        return input.includes("Three risks found");
      });
      expect(summaryRequests).toHaveLength(1);
      expect(summaryRequests[0]).toContain(`User request:\n${ownRequest}`);
      expect(summaryRequests[0]).not.toContain("# Referenced conversations");
    },
  );
});

describe("CHAT-02: auto-send after failures", () => {
  it(
    "chat-callbacks.bdd-064 keeps a failed request and its attachment in the direct Run context",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const s3 = installS3Fixture(context);
      const anchor = await launch(owner, "Anchor the conversation");
      await fixture.completeChatRunOk(anchor.runId, anchor.headers);
      const filename = "request-notes.txt";
      const fileId = await uploadTemplateFile(
        context,
        owner.actor,
        s3,
        { filename, contentType: "text/plain" },
        Buffer.from("Attachment the failed request relied on"),
      );
      const failedText = "preserve this request and its attachment";
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            threadId: anchor.threadId,
            clientEventId: randomUUID(),
            prompt: failedText,
            hasTextContent: true,
            userMessage: {
              version: 1,
              parts: [
                {
                  type: "file",
                  fileId,
                  filenameSnapshot: filename,
                  contentType: "text/plain",
                },
                { type: "text", text: failedText },
              ],
            },
          },
          [201],
        ),
        [201],
      );
      const failed = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(failed.runId, failed.sandboxToken);
      await webhooks.requestAgentComplete(
        { runId: failed.runId, exitCode: 1, error: "Sandbox crashed" },
        { authorization: `Bearer ${failed.sandboxToken}` },
        [200],
      );

      const probeText = "What happened to my last request?";
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            threadId: anchor.threadId,
            prompt: probeText,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        [201],
      );
      const probe = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(probe.runId, probe.sandboxToken);
      const runPrompt = probe.prompt;
      expect(runPrompt).toContain(probeText);
      expect(probe.continueSession).toBeTruthy();
      expect(runPrompt).toContain("# Incomplete Rounds Context");
      expect(probe.appendSystemPrompt ?? "").not.toContain(
        "# Incomplete Rounds Context",
      );
      expect(runPrompt.match(/RUN_STATUS: failed/gu)).toHaveLength(1);
      expect(runPrompt).toContain(failedText);
      expect(runPrompt).toContain(`[Web file] ${filename} (text/plain)`);
      expect(runPrompt).toContain(fileId);
    },
  );
});

describe("CHAT-02: native badge updates", () => {
  it(
    "chat-callbacks.bdd-075 updates the icon badge after reads, unread changes, muting and bulk reads without another alert",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const orgId = owner.actor.orgId;
      if (!orgId) {
        throw new Error("Expected the device owner's workspace");
      }
      const apns = createApnsFixture(context);
      await registerIosPush(context, { userId: owner.actor.userId, orgId });
      const run = await launch(owner, "Prepare the weekly summary");
      await fixture.completeChatRunOk(run.runId, run.headers);
      const { actor } = owner;
      const changes = [
        () => {
          return fixture.chat.requestMarkThreadRead(actor, run.threadId, [200]);
        },
        () => {
          return fixture.chat.requestMarkThreadUnread(
            actor,
            run.threadId,
            [200],
          );
        },
        () => {
          return fixture.chat.requestSetThreadMuted(
            actor,
            run.threadId,
            true,
            [204],
          );
        },
        () => {
          return fixture.chat.requestSetThreadMuted(
            actor,
            run.threadId,
            false,
            [204],
          );
        },
        () => {
          return fixture.chat.requestMarkAllThreadsRead(actor, [204]);
        },
      ];
      for (const change of changes) {
        await change();
      }
      const payloads = apns.requests.map((request) => {
        return request.payload;
      });
      expect(payloads[0]).toMatchObject({
        aps: { alert: expect.any(Object), badge: 1 },
      });
      expect(payloads.slice(1)).toStrictEqual(
        [0, 1, 0, 1, 0].map((badge) => {
          return { aps: { badge } };
        }),
      );
    },
  );
});

describe("CHAT-02: completed chat callback concurrency", () => {
  it(
    "chat-callbacks.bdd-032 keeps an auto-sent follow-up pending until workspace concurrency frees a slot",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 2);
      const owner = await publicChatActor(context);
      const first = await launch(owner, "Draft the launch plan");
      const blocker = await launch(owner, "Keep the second slot busy");
      const queued = "Then list the risks";
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            prompt: queued,
            threadId: first.threadId,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        [201],
      );
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 1);
      await fixture.completeChatRunOk(first.runId, first.headers);
      const pending = await fixture.chat.listThreadEventRows(
        owner.actor,
        first.threadId,
      );
      expect(
        pending.filter((row) => {
          return (
            row.eventType === "input.prompt" &&
            JSON.stringify(row.payload).includes(queued)
          );
        }),
      ).toMatchObject([{ runId: null }]);
      await expect(
        promptRuns(owner, first.threadId, queued),
      ).resolves.toStrictEqual([]);

      await fixture.cancelChatRun(owner.actor, blocker.runId, blocker.headers);
      const replacement = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(replacement.runId, replacement.sandboxToken);
      expect(replacement.prompt).toBe(queued);
      await expect(
        promptRuns(owner, first.threadId, queued),
      ).resolves.toMatchObject([{ runId: replacement.runId }]);
      await expect(
        runs.readThreadRunOutcome(
          owner.actor,
          first.threadId,
          replacement.runId,
        ),
      ).resolves.toMatchObject({ status: "running" });
    },
  );
});

async function denseRunInThread(owner: ChatOwner) {
  const anchor = await launch(owner, "Anchor the dense conversation");
  await fixture.completeChatRunOk(anchor.runId, anchor.headers);
  const densePrompt = "Stream a long numbered checklist";
  await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: owner.model,
        prompt: densePrompt,
        threadId: anchor.threadId,
        clientEventId: randomUUID(),
      },
      [201],
    ),
    [201],
  );
  const dense = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(dense.runId, dense.sandboxToken);
  const headers = { authorization: `Bearer ${dense.sandboxToken}` };
  const outputs = Array.from({ length: 205 }, (_, index) => {
    return `Checklist item ${String(index + 1)}`;
  });
  await webhooks.requestAgentEvents(
    {
      runId: dense.runId,
      events: outputs.map((text, index) => {
        return assistantText(index, text);
      }),
    },
    headers,
    [200],
  );
  return { threadId: anchor.threadId, dense, headers, outputs, densePrompt };
}

async function probeRun(owner: ChatOwner, threadId: string, prompt: string) {
  await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      { model: owner.model, prompt, threadId, clientEventId: randomUUID() },
      [201],
    ),
    [201],
  );
  const probe = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(probe.runId, probe.sandboxToken);
  return probe;
}

describe("CHAT-02: dense output across event pages", () => {
  it(
    "chat-callbacks.bdd-061 keeps dense completed output and continues its native session",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { threadId, dense, headers, outputs } =
        await denseRunInThread(owner);
      await fixture.completeChatRunOk(dense.runId, headers, {
        lastEventSequence: 204,
      });
      const { events } = await fixture.chat.listThreadEvents(
        owner.actor,
        threadId,
      );
      const forDense = events.filter((event) => {
        return event.runId === dense.runId;
      });
      expect(
        forDense
          .filter((event) => {
            return event.eventType === "output.message";
          })
          .map((event) => {
            return event.content;
          }),
      ).toStrictEqual(outputs);
      expect(
        forDense.filter((event) => {
          return event.eventType === "run.completed";
        }),
      ).toHaveLength(1);
      const probeText = "Summarize the checklist";
      const probe = await probeRun(owner, threadId, probeText);
      expect(probe.prompt).toBe(probeText);
      expect(probe.continueSession).toBeTruthy();
      const probeHeaders = { authorization: `Bearer ${probe.sandboxToken}` };
      await fixture.completeChatRunOk(probe.runId, probeHeaders);
      await expect(
        runs.readThreadRunOutcome(owner.actor, threadId, probe.runId),
      ).resolves.toMatchObject({ status: "completed" });
    },
  );

  it(
    "chat-callbacks.bdd-062 keeps dense failed output in the next Run's incomplete-round context",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { threadId, dense, headers, outputs, densePrompt } =
        await denseRunInThread(owner);
      await webhooks.requestAgentComplete(
        {
          runId: dense.runId,
          exitCode: 1,
          error: "Sandbox crashed",
          lastEventSequence: 204,
        },
        headers,
        [200],
      );
      const { events } = await fixture.chat.listThreadEvents(
        owner.actor,
        threadId,
      );
      const forDense = events.filter((event) => {
        return event.runId === dense.runId;
      });
      expect(
        forDense.filter((event) => {
          return event.eventType === "output.message";
        }),
      ).toHaveLength(205);
      expect(
        forDense.filter((event) => {
          return event.eventType === "run.failed";
        }),
      ).toHaveLength(1);
      const probeText = "What did you finish before the failure?";
      const probe = await probeRun(owner, threadId, probeText);
      expect(probe.prompt).toContain(probeText);
      const incomplete = probe.prompt;
      expect(probe.appendSystemPrompt ?? "").not.toContain(
        "# Incomplete Rounds Context",
      );
      expect(incomplete).toContain("# Incomplete Rounds Context");
      expect(incomplete).toContain(densePrompt);
      expect(incomplete.match(/RUN_STATUS: failed/gu)).toHaveLength(1);
      const partials = [
        ...incomplete.matchAll(/Assistant \(partial\): (.*)/gu),
      ].map((match) => {
        return match[1];
      });
      // The failed marker's notice follows the streamed outputs in order.
      expect(partials).toStrictEqual([
        ...outputs,
        "Oops, something went wrong. Please try again later.",
      ]);
    },
  );
});

function fileMessage(
  file: { readonly id: string; readonly filename: string },
  text: string,
) {
  return {
    prompt: text,
    hasTextContent: true,
    userMessage: {
      version: 1 as const,
      parts: [
        {
          type: "file" as const,
          fileId: file.id,
          filenameSnapshot: file.filename,
          contentType: "text/plain",
        },
        { type: "text" as const, text },
      ],
    },
  };
}

describe("CHAT-02: queued input after a failed Run", () => {
  it(
    "chat-callbacks.bdd-067 auto-sends the queued attachment after a failure with incomplete-round context and native continuation",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const s3 = installS3Fixture(context);
      const first = await launch(owner, "Start the research notes");
      await fixture.completeChatRunOk(first.runId, first.headers);
      fixture.chatCallbacks.enableVapid();
      const upload = async (filename: string, body: string) => {
        const id = await uploadTemplateFile(
          context,
          owner.actor,
          s3,
          { filename, contentType: "text/plain" },
          Buffer.from(body),
        );
        return { id, filename };
      };
      const [contextFile, queuedFile] = await Promise.all([
        upload("context-notes.txt", "Context for the long request"),
        upload("queued-notes.txt", "Notes for the queued request"),
      ]);
      await fixture.chatCallbacks.registerPushSubscription(owner.actor);
      const send = (body: Record<string, unknown>) => {
        return accept(
          fixture.chat.requestSendEvent(
            owner.actor,
            {
              model: owner.model,
              threadId: first.threadId,
              clientEventId: randomUUID(),
              prompt: "",
              ...body,
            },
            [201],
          ),
          [201],
        );
      };
      await send(fileMessage(contextFile, `Analyze this. ${"x".repeat(4200)}`));
      const failing = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(failing.runId, failing.sandboxToken);
      const queuedText = "Use the queued notes";
      await send(fileMessage(queuedFile, queuedText));
      const failure = {
        runId: failing.runId,
        exitCode: 1,
        error: "boom",
      };
      const failingHeaders = {
        authorization: `Bearer ${failing.sandboxToken}`,
      };
      await webhooks.requestAgentComplete(failure, failingHeaders, [200]);
      const resent = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(resent.runId, resent.sandboxToken);
      expect(resent.prompt).toContain(queuedText);
      expect(resent.prompt).toContain(
        `[Web file] ${queuedFile.filename} (text/plain)`,
      );
      expect(resent.prompt).toContain(queuedFile.id);
      const incomplete = resent.prompt;
      expect(resent.appendSystemPrompt ?? "").not.toContain(
        "# Incomplete Rounds Context",
      );
      for (const fragment of [
        "# Incomplete Rounds Context",
        "RUN_STATUS: failed",
        "...[truncated]",
        `[Web file] ${contextFile.filename} (text/plain)`,
      ]) {
        expect(incomplete).toContain(fragment);
      }
      expect(resent.continueSession).toBeTruthy();
      expect(context.mocks.webpush.sendNotification).toHaveBeenCalledTimes(1);

      const laterText = "Then compare both notes";
      await send({ prompt: laterText });
      await webhooks.requestAgentComplete(failure, failingHeaders, [200]);
      expect(context.mocks.webpush.sendNotification).toHaveBeenCalledTimes(1);
      await expect(
        promptRuns(owner, first.threadId, laterText),
      ).resolves.toStrictEqual([]);
    },
  );
});

function structuredMessage(
  template: { readonly id: string; readonly name: string },
  text: string,
  legacyPrompt: string,
) {
  return {
    prompt: legacyPrompt,
    hasTextContent: true,
    userMessage: {
      version: 1 as const,
      parts: [
        {
          type: "template" as const,
          titleSnapshot: template.name,
          template: {
            type: "illustration" as const,
            selection: { illustrationStyleId: template.id },
          },
        },
        { type: "text" as const, text },
      ],
    },
  };
}

describe("CHAT-02: generated follow-ups", () => {
  it(
    "chat-callbacks.bdd-003 builds titles and recommended follow-ups from structured messages",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const style = listImageStyles()[0];
      if (!style) {
        throw new Error("Expected a built-in illustration style");
      }
      const generated = captureGeneratedText({
        title: "Structured Context",
        followup: { prompt: "Try a watercolor version", kind: "talk" },
      });
      const owner = await publicChatActor(context);
      const first = await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            clientEventId: randomUUID(),
            ...structuredMessage(
              style,
              "first structured request",
              "stale legacy prompt one",
            ),
          },
          [201],
        ),
        [201],
      );
      const threadId = first.body.threadId;
      const firstRun = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(firstRun.runId, firstRun.sandboxToken);
      await fixture.completeChatRunOk(firstRun.runId, {
        authorization: `Bearer ${firstRun.sandboxToken}`,
      });
      const secondEventId = randomUUID();
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            threadId,
            clientEventId: secondEventId,
            ...structuredMessage(
              style,
              "second structured request",
              "stale legacy prompt two",
            ),
          },
          [201],
        ),
        [201],
      );
      const second = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(second.runId, second.sandboxToken);
      const secondHeaders = { authorization: `Bearer ${second.sandboxToken}` };
      await webhooks.requestAgentEvents(
        {
          runId: second.runId,
          events: [assistantText(0, "second structured answer")],
        },
        secondHeaders,
        [200],
      );
      await fixture.completeChatRunOk(second.runId, secondHeaders, {
        lastEventSequence: 0,
      });
      const userEventId = await latestInputEventId(owner.actor, threadId);
      const suggested = await suggestFollowup(
        owner.actor,
        threadId,
        userEventId,
      );
      const reused = await suggestFollowup(owner.actor, threadId, userEventId);
      expect(suggested.body).toStrictEqual({
        userEventId,
        status: "available",
        followup: { prompt: "Try a watercolor version", kind: "talk" },
      });
      expect(reused.body).toStrictEqual(suggested.body);
      const thread = await fixture.chat.requestReadThreadMetadata(
        owner.actor,
        threadId,
        [200],
      );
      expect(thread.body).toMatchObject({ title: "Structured Context" });
      const templateLabel = `[Template: ${style.name}]`;
      expect(generated.title).toStrictEqual([
        expect.stringContaining("first structured request"),
      ]);
      expect(generated.title[0]).toContain(templateLabel);
      expect(generated.followups).toHaveLength(1);
      const [followup] = generated.followups;
      for (const rule of [
        "Predict one concise, directly sendable next message the human user is most likely to send",
        "Write strictly from the human USER perspective addressing the assistant",
        "Match the user's language and conversational tone.",
        'Return {"kind":"none"} when:',
      ]) {
        expect(followup?.system).toContain(rule);
      }
      for (const text of [
        "first structured request",
        "second structured request",
        "second structured answer",
        templateLabel,
      ]) {
        expect(followup?.user).toContain(text);
      }
      for (const request of [...generated.title, followup?.user ?? ""]) {
        expect(request).not.toContain("stale legacy prompt");
      }
    },
  );
});

function decodeJwtPart(part: string | undefined): unknown {
  return JSON.parse(Buffer.from(part ?? "", "base64url").toString("utf8"));
}

describe("CHAT-02: native push envelope", () => {
  it(
    "chat-callbacks.bdd-073 delivers native completion without VAPID in a versioned envelope and retires only invalid tokens",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const orgId = owner.actor.orgId;
      if (!orgId) {
        throw new Error("Expected the device owner's workspace");
      }
      const actor = { userId: owner.actor.userId, orgId };
      const apns = createApnsFixture(context);
      const binding = await registerIosPush(context, actor);
      await registerIosPush(context, actor, {
        environment: "sandbox",
        deviceToken: "cd".repeat(32),
      });
      apns.responses.push({ status: 410, reason: "Unregistered", pause: true });
      const first = await launch(owner, "Prepare the board update");
      const arrived = apns.nextRequest();
      const completion = fixture.completeChatRunOk(first.runId, first.headers);
      const firstResult = await Promise.race([
        arrived.then(() => {
          return "delivery";
        }),
        completion.then(() => {
          return "response";
        }),
      ]);
      expect(firstResult).toBe("delivery");
      const newToken = "ef".repeat(32);
      await registerIosPush(context, actor, {
        installationId: binding.installationId,
        revision: 2,
        deviceToken: newToken,
      });
      apns.reply();
      await completion;

      apns.responses.push({ status: 410, reason: "Unregistered" });
      const second = await launch(owner, "Retry the board update");
      await webhooks.requestAgentComplete(
        { runId: second.runId, exitCode: 1, error: "Board export failed" },
        second.headers,
        [200],
      );
      const third = await launch(owner, "Share the board update");
      await fixture.completeChatRunOk(third.runId, third.headers);

      expect(apns.requests).toHaveLength(2);
      const [completed, failed] = apns.requests;
      expect(completed?.origin).toBe("https://api.push.apple.com");
      expect(completed?.path).toBe(`/3/device/${binding.deviceToken}`);
      expect(JSON.stringify(completed?.headers)).not.toContain(
        binding.deviceToken,
      );
      expect(completed?.headers).toMatchObject({
        "content-type": "application/json",
        "apns-id": expect.stringMatching(/^[0-9a-f-]{36}$/u),
        "apns-topic": "ai.okou.ios",
        "apns-push-type": "alert",
        "apns-priority": "10",
        "apns-collapse-id": `${first.runId}:completed`,
      });
      const jwt = String(completed?.headers.authorization ?? "").replace(
        /^bearer /iu,
        "",
      );
      const [header, claims, signature] = jwt.split(".");
      expect(decodeJwtPart(header)).toMatchObject({
        alg: "ES256",
        kid: apns.keyId,
      });
      expect(decodeJwtPart(claims)).toMatchObject({ iss: "TESTTEAM01" });
      expect(
        verify(
          "sha256",
          Buffer.from(`${header ?? ""}.${claims ?? ""}`),
          { key: apns.publicKey, dsaEncoding: "ieee-p1363" },
          Buffer.from(signature ?? "", "base64url"),
        ),
      ).toBeTruthy();
      expect(completed?.payload).toMatchObject({
        aps: { "content-available": 1, "mutable-content": 1, badge: 1 },
        okou: {
          version: 1,
          userId: owner.actor.userId,
          workspaceId: orgId,
          threadId: first.threadId,
          runId: first.runId,
          notificationId: `${first.runId}:completed`,
        },
      });
      expect(failed?.path).toBe(`/3/device/${newToken}`);
      expect(failed?.payload).toMatchObject({
        aps: {
          alert: {
            body: "Task failed: Oops, something went wrong. Please try again later.",
          },
        },
        okou: { notificationId: `${second.runId}:failed` },
      });
      expect(context.mocks.webpush.sendNotification).not.toHaveBeenCalled();
    },
  );
});

async function completedOutputs(
  owner: ChatOwner,
  events: readonly {
    readonly type: string;
    readonly sequenceNumber: number;
    readonly [field: string]: unknown;
  }[],
  lastEventSequence: number,
) {
  const run = await launch(owner, "Explain the latest deployment logs");
  await webhooks.requestAgentEvents(
    { runId: run.runId, events: [...events] },
    run.headers,
    [200],
  );
  await fixture.completeChatRunOk(run.runId, run.headers, {
    lastEventSequence,
  });
  const outputs = await runOutputs(owner, run.threadId, run.runId);
  return {
    run,
    outputs: outputs.map((output) => {
      return output.content;
    }),
  };
}

describe("CHAT-02: assistant output extraction fallbacks", () => {
  it(
    "chat-callbacks.bdd-044 (1/4) publishes no reply when the Run streamed only a framework result",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const run = await launch(owner, "Explain the deployment logs");
      expect(
        channelsPublishedTo(
          context.mocks,
          `chatThreadMessageCreated:${run.threadId}`,
        ),
      ).not.toHaveLength(0);
      await webhooks.requestAgentHeartbeat(
        { runId: run.runId },
        run.headers,
        [200],
      );
      const rows = await fixture.chat.listThreadEventRows(
        owner.actor,
        run.threadId,
      );
      expect(
        rows
          .filter((row) => {
            return row.eventType === "input.prompt";
          })
          .map((row) => {
            return row.runId;
          }),
      ).toStrictEqual([null, run.runId]);
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            assistantText(0, "   "),
            {
              type: "assistant",
              sequenceNumber: 1,
              message: {
                content: [
                  {
                    type: "tool_use",
                    id: `toolu_${randomUUID()}`,
                    name: "Bash",
                    input: { command: "cat deploy.log" },
                  },
                ],
              },
            },
            {
              type: "result",
              sequenceNumber: 2,
              result: "final framework result",
            },
          ],
        },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 2,
      });
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            { type: "result", sequenceNumber: 3, result: "late result" },
          ],
        },
        run.headers,
        [200],
      );
      // Only output messages are replies; a framework result never becomes one.
      const outputs = await runOutputs(owner, run.threadId, run.runId);
      expect(outputs).toStrictEqual([]);
      const detail = await runs.readThreadRunOutcome(
        owner.actor,
        run.threadId,
        run.runId,
      );
      expect(detail).toMatchObject({ status: "completed" });
    },
  );

  it(
    "chat-callbacks.bdd-044 (2/4) extracts a Codex agent_message item",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { outputs } = await completedOutputs(
        owner,
        [
          {
            type: "item.completed",
            sequenceNumber: 0,
            item: {
              id: `msg_${randomUUID()}`,
              type: "agent_message",
              text: "Codex answer",
            },
          },
        ],
        0,
      );
      expect(outputs).toStrictEqual(["Codex answer"]);
    },
  );

  it(
    "chat-callbacks.bdd-044 (3/4) keeps already streamed output instead of the terminal result",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { outputs } = await completedOutputs(
        owner,
        [
          assistantText(0, "Already streamed."),
          {
            type: "result",
            sequenceNumber: 1,
            result: "Unknown command: /aaa",
          },
        ],
        1,
      );
      expect(outputs).toStrictEqual(["Already streamed."]);
    },
  );

  it(
    "chat-callbacks.bdd-044 (4/4) completes a result-only Run while title generation fails",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      captureGeneratedText({ failAll: true });
      const owner = await publicChatActor(context);
      const { run } = await completedOutputs(
        owner,
        [
          {
            type: "result",
            sequenceNumber: 0,
            result: "Deployment is healthy",
          },
        ],
        0,
      );
      const [detail, thread, { events }] = await Promise.all([
        runs.readThreadRunOutcome(owner.actor, run.threadId, run.runId),
        fixture.chat.requestReadThreadMetadata(
          owner.actor,
          run.threadId,
          [200],
        ),
        fixture.chat.listThreadEvents(owner.actor, run.threadId),
      ]);
      expect(detail).toMatchObject({ status: "completed" });
      expect(
        events.filter((event) => {
          return (
            event.eventType === "run.completed" && event.runId === run.runId
          );
        }),
      ).toHaveLength(1);
      expect(thread.body).toMatchObject({ title: null });
    },
  );
});

describe("CHAT-02: terminal callbacks after earlier revisits", () => {
  it(
    "chat-callbacks.bdd-037 keeps a repeated assistant event batch idempotent",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const run = await launch(owner, "Store the answer once");
      for (let attempt = 0; attempt < 2; attempt++) {
        await webhooks.requestAgentEvents(
          { runId: run.runId, events: [assistantText(0, "Stored once")] },
          run.headers,
          [200],
        );
      }
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 0,
      });
      const outputs = await runOutputs(owner, run.threadId, run.runId);
      expect(
        outputs.map((output) => {
          return output.content;
        }),
      ).toStrictEqual(["Stored once"]);
    },
  );

  it(
    "chat-callbacks.bdd-071 skips terminal processing when the thread is deleted during the Run",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const run = await launch(owner, "Draft the cleanup plan");
      expect(
        channelsPublishedTo(
          context.mocks,
          `chatThreadMessageCreated:${run.threadId}`,
        ),
      ).not.toHaveLength(0);
      await fixture.chat.requestDeleteThread(owner.actor, run.threadId, [204]);
      await expect(
        runs.readRunnerCancellation(
          run.sandboxToken,
          run.runId,
          owner.runnerGroup,
        ),
      ).resolves.toMatchObject({ state: "present", mode: "hard" });
      await fixture.chat.requestReadThread(owner.actor, run.threadId, [404]);
    },
  );

  it(
    "chat-callbacks.bdd-011 omits recommended follow-ups after rejected credentials without exposing the provider detail",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const privateDetail = "private-credential-detail-key-abc123";
      captureGeneratedText({
        failFollowups: {
          status: 401,
          body: JSON.stringify({ error: { message: privateDetail } }),
        },
      });
      const owner = await publicChatActor(context);
      fixture.chatCallbacks.enableVapid();
      await fixture.chatCallbacks.registerPushSubscription(owner.actor);
      const run = await launch(owner, "Explain the release plan");
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [assistantText(0, "The main answer survives")],
        },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 0,
      });
      const { events } = await fixture.chat.listThreadEvents(
        owner.actor,
        run.threadId,
      );
      expect(
        events
          .filter((event) => {
            return event.eventType === "output.message";
          })
          .map((event) => {
            return event.content;
          }),
      ).toStrictEqual(["The main answer survives"]);
      const userEventId = await latestInputEventId(owner.actor, run.threadId);
      const suggested = await suggestFollowup(
        owner.actor,
        run.threadId,
        userEventId,
      );
      expect(suggested.body).toStrictEqual({
        userEventId,
        followup: null,
        status: "unavailable",
      });
      expect(JSON.stringify(suggested.body)).not.toContain(privateDetail);
      expect(JSON.stringify(events)).not.toContain(privateDetail);
    },
  );

  it(
    "chat-callbacks.bdd-022 keeps the completed output after a push delivery failure",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      captureGeneratedText({ failAll: true, failStatus: 503 });
      const owner = await publicChatActor(context);
      fixture.chatCallbacks.enableVapid();
      await fixture.chatCallbacks.registerPushSubscription(owner.actor);
      context.mocks.webpush.sendNotification.mockRejectedValue(
        new Error("Push service unavailable"),
      );
      const run = await launch(owner, "Finish the quarterly summary");
      await webhooks.requestAgentEvents(
        { runId: run.runId, events: [assistantText(0, "Completed answer")] },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 0,
      });
      expect(
        context.mocks.webpush.sendNotification.mock.calls.map((call) => {
          return JSON.parse(String(call[1])) as unknown;
        }),
      ).toStrictEqual([
        expect.objectContaining({ body: "Your task is complete" }),
      ]);
      const outputs = await runOutputs(owner, run.threadId, run.runId);
      expect(
        outputs.map((output) => {
          return output.content;
        }),
      ).toStrictEqual(["Completed answer"]);
    },
  );

  it(
    "chat-callbacks.bdd-041 completes a Run that posted only a user event without output",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const run = await launch(owner, "Check the build quietly");
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [
            {
              type: "user",
              sequenceNumber: 0,
              message: { content: [{ type: "text", text: "tool result" }] },
            },
          ],
        },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 0,
      });
      const { events } = await fixture.chat.listThreadEvents(
        owner.actor,
        run.threadId,
      );
      const forRun = events.filter((event) => {
        return event.runId === run.runId;
      });
      expect(
        forRun.filter((event) => {
          return event.eventType === "run.completed";
        }),
      ).toHaveLength(1);
      expect(
        forRun.filter((event) => {
          return event.eventType === "output.message";
        }),
      ).toStrictEqual([]);
    },
  );
});

async function archivedTerminal(
  terminal: "complete" | "fail" | "cancel" | "fail-cancelled",
) {
  const owner = await publicChatActor(context);
  const run = await launch(owner, "Prepare the archive summary");
  await fixture.chat.requestSetThreadArchived(
    owner.actor,
    run.threadId,
    true,
    [204],
  );
  if (terminal === "complete") {
    await fixture.completeChatRunOk(run.runId, run.headers);
  } else if (terminal === "cancel") {
    await fixture.cancelChatRun(owner.actor, run.runId);
  } else {
    await webhooks.requestAgentComplete(
      {
        runId: run.runId,
        exitCode: 1,
        error: terminal === "fail" ? "Archive export failed" : "Run cancelled",
      },
      run.headers,
      [200],
    );
  }
  const [{ events }, sidebar] = await Promise.all([
    fixture.chat.listThreadEvents(owner.actor, run.threadId),
    fixture.chat.requestReadThreadMetadata(owner.actor, run.threadId, [200]),
  ]);
  if (!("archived" in sidebar.body)) {
    throw new Error("Expected the archived thread's metadata");
  }
  return { owner, run, events, archived: sidebar.body.archived };
}

async function unarchivedEvents(owner: ApiTestUser, threadId: string) {
  createRouteMocks(context).clerk.session(
    owner.userId,
    owner.orgId,
    owner.orgRole,
  );
  const { body } = await accept(
    setupApp({ context, routes: chatThreadRoutes })(chatThreadsContract).events(
      { headers: { authorization: "Bearer clerk-session" }, query: {} },
    ),
    [200],
  );
  return body.events.filter((event) => {
    return event.kind === "unarchived" && event.chatThreadId === threadId;
  });
}

async function expectArchivedTerminal(
  terminal: "complete" | "fail" | "cancel" | "fail-cancelled",
  marker: "run.completed" | "run.failed" | "run.cancelled",
  unarchived: boolean,
) {
  const { owner, run, events, archived } = await archivedTerminal(terminal);
  expect(
    events.filter((event) => {
      return event.eventType === marker && event.runId === run.runId;
    }),
  ).toHaveLength(1);
  expect(
    publishedChannelMessages(context.mocks, "chatRunFinished"),
  ).toStrictEqual([
    {
      channel: `user-org:${owner.actor.userId}:${owner.actor.orgId}`,
      payload: { threadId: run.threadId },
    },
  ]);
  expect(archived).toBe(!unarchived);
  await expect(
    unarchivedEvents(owner.actor, run.threadId),
  ).resolves.toHaveLength(unarchived ? 1 : 0);
}

describe("CHAT-02: automatic unarchive on terminal callbacks", () => {
  it(
    "chat-callbacks.bdd-027 (1/4) unarchives a completed Run's thread once",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectArchivedTerminal("complete", "run.completed", true),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-027 (2/4) unarchives a failed Run's thread once",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectArchivedTerminal("fail", "run.failed", true),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-027 (3/4) keeps a cancelled Run's thread archived",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectArchivedTerminal("cancel", "run.cancelled", false),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-027 (4/4) unarchives a Run failed with cancellation text",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectArchivedTerminal("fail-cancelled", "run.failed", true),
      ).resolves.toBeUndefined();
    },
  );
});

async function expectMutedArchivedTerminal(terminal: "complete" | "fail") {
  const owner = await publicChatActor(context);
  fixture.chatCallbacks.enableVapid();
  await fixture.chatCallbacks.registerPushSubscription(owner.actor);
  const run = await launch(owner, "Prepare the muted summary");
  const { actor } = owner;
  await fixture.chat.requestSetThreadMuted(actor, run.threadId, true, [204]);
  await fixture.chat.requestSetThreadArchived(actor, run.threadId, true, [204]);
  const indicators = async () => {
    const { body } = await fixture.chat.requestIndicators(actor, [200]);
    if (!("threads" in body)) {
      throw new Error("Expected the member's indicators");
    }
    return {
      state: body.threads[run.threadId],
      unreadAt: body.unreadAt[run.threadId],
    };
  };
  const thread = async () => {
    const { body } = await fixture.chat.requestReadThreadMetadata(
      actor,
      run.threadId,
      [200],
    );
    if (!("archived" in body)) {
      throw new Error("Expected the muted thread's metadata");
    }
    return { archived: body.archived, muted: body.muted };
  };
  await expect(indicators()).resolves.toMatchObject({ state: "active" });
  if (terminal === "complete") {
    await fixture.completeChatRunOk(run.runId, run.headers);
  } else {
    await webhooks.requestAgentComplete(
      { runId: run.runId, exitCode: 1, error: "Summary export failed" },
      run.headers,
      [200],
    );
  }
  await expect(indicators()).resolves.toStrictEqual({
    state: undefined,
    unreadAt: undefined,
  });
  expect(context.mocks.webpush.sendNotification).not.toHaveBeenCalled();
  await expect(thread()).resolves.toStrictEqual({
    archived: true,
    muted: true,
  });
  await expect(unarchivedEvents(actor, run.threadId)).resolves.toHaveLength(0);
  await fixture.chat.requestMarkAllThreadsRead(actor, [204]);
  await fixture.chat.requestSetThreadMuted(actor, run.threadId, false, [204]);
  await expect(indicators()).resolves.toMatchObject({ state: "unread" });
  await expect(thread()).resolves.toStrictEqual({
    archived: true,
    muted: false,
  });
}

describe("CHAT-02: muted terminal callbacks", () => {
  it(
    "chat-callbacks.bdd-026 (1/2) keeps a completed muted Run silent and archived until unmuted",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectMutedArchivedTerminal("complete"),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-026 (2/2) keeps a failed muted Run silent and archived until unmuted",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectMutedArchivedTerminal("fail"),
      ).resolves.toBeUndefined();
    },
  );
});

describe("CHAT-02: workflow and email follow-ups", () => {
  it(
    "chat-callbacks.bdd-004 recommends one workflow and one email follow-up for an ordinary member",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const generated = captureGeneratedText({
        followup: {
          prompt: "Save invoice reconciliation as a workflow",
          kind: "workflow",
          generationType: "website",
        },
      });
      const owner = await publicChatActor(context);
      const run = await launch(
        owner,
        "Reconcile this month's invoices and draft an email to the vendor",
      );
      await webhooks.requestAgentEvents(
        {
          runId: run.runId,
          events: [assistantText(0, "The invoices are reconciled.")],
        },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 0,
      });
      const userEventId = await latestInputEventId(owner.actor, run.threadId);
      const suggested = await suggestFollowup(
        owner.actor,
        run.threadId,
        userEventId,
      );
      expect(generated.followups).toHaveLength(1);
      expect(generated.followups[0]?.system).toContain('- "workflow":');
      expect(generated.followups[0]?.system).toContain('- "email":');
      expect(suggested.body).toStrictEqual({
        userEventId,
        status: "available",
        followup: {
          prompt: "Save invoice reconciliation as a workflow",
          kind: "workflow",
        },
      });
    },
  );
});

const genericFailure = "Oops, something went wrong. Please try again later.";

/**
 * One failed Web Run per reason: the presented marker, the raw row and the
 * Run read agree, a late conflicting overload does not replace the first
 * failure, and one Web Push carries the presented text and thread URL.
 */
async function expectPresentedRunFailure(
  failure: { readonly error: string; readonly failureReason?: string },
  presented: { readonly content: string; readonly failureReason: string },
  model?: "gpt-6-astra",
) {
  const owner = await publicChatActor(context);
  if (model) {
    await addPersonalSubscription(context, owner.actor, "codex-oauth-token");
  }
  fixture.chatCallbacks.enableVapid();
  await fixture.chatCallbacks.registerPushSubscription(owner.actor);
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: model ?? owner.model,
        prompt: "Run the nightly report",
        clientEventId: randomUUID(),
      },
      [201],
    ),
    [201],
  );
  const threadId = sent.body.threadId;
  const execution = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  const headers = { authorization: `Bearer ${execution.sandboxToken}` };
  await webhooks.requestAgentComplete(
    { runId: execution.runId, exitCode: 1, ...failure },
    headers,
    [200],
  );
  if (failure.failureReason !== undefined) {
    await webhooks.requestAgentComplete(
      {
        runId: execution.runId,
        exitCode: 1,
        error: "Late overload",
        failureReason: "provider_overloaded",
      },
      headers,
      [200],
    );
  }
  expect(
    channelsPublishedTo(context.mocks, `chatThreadMessageCreated:${threadId}`),
  ).not.toHaveLength(0);
  const [{ events }, rows, detail] = await Promise.all([
    fixture.chat.listThreadEvents(owner.actor, threadId),
    fixture.chat.listThreadEventRows(owner.actor, threadId),
    runs.readThreadRunOutcome(owner.actor, threadId, execution.runId),
  ]);
  expect(
    events
      .filter((event) => {
        return event.eventType === "run.failed";
      })
      .map(({ content, failureReason }) => {
        return { content, failureReason };
      }),
  ).toStrictEqual([presented]);
  expect(
    rows
      .filter((row) => {
        return row.eventType === "run.failed";
      })
      .map(({ failureReason, payload }) => {
        return { failureReason, payload };
      }),
  ).toStrictEqual([
    {
      failureReason: presented.failureReason,
      payload: { content: presented.content },
    },
  ]);
  expect(
    rows
      .filter((row) => {
        return row.eventType === "input.prompt";
      })
      .map((row) => {
        return row.runId;
      }),
  ).toStrictEqual([null, execution.runId]);
  expect(detail).toMatchObject({
    status: "failed",
    failureReason: presented.failureReason,
  });
  expect(
    context.mocks.webpush.sendNotification.mock.calls.map((call) => {
      return JSON.parse(String(call[1])) as unknown;
    }),
  ).toStrictEqual([
    expect.objectContaining({
      body: expect.stringMatching(/^Task failed: .+/u),
      url: expect.stringContaining(`/chats/${threadId}`),
    }),
  ]);
}

describe("CHAT-02: presented failed-run errors", () => {
  it(
    "chat-callbacks.bdd-055 (1/9) presents the generic error for a failure without a reason",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          { error: "Connection reset" },
          { content: genericFailure, failureReason: "unknown" },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (2/9) maps an unknown future reason to the generic error",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          { error: "Future failure", failureReason: "future_reason" },
          { content: genericFailure, failureReason: "unknown" },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (3/9) presents the execution time limit",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          { error: "Run exceeded time", failureReason: "execution_timeout" },
          {
            content: "This run reached its execution time limit.",
            failureReason: "execution_timeout",
          },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (4/9) presents the generic error for a provider rate limit",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          {
            error: "429 Too Many Requests",
            failureReason: "provider_rate_limited",
          },
          { content: genericFailure, failureReason: "provider_rate_limited" },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (5/9) presents the provider usage allowance",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          { error: "Usage limit hit", failureReason: "usage_limit" },
          {
            content:
              "Your model provider's usage allowance has been reached. Check your provider's usage limits or choose a different model or account.",
            failureReason: "usage_limit",
          },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (6/9) presents insufficient credits",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          {
            error: "insufficient_credits",
            failureReason: "insufficient_credits",
          },
          {
            content: "insufficient_credits",
            failureReason: "insufficient_credits",
          },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (7/9) presents the generic error for a provider overload",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          { error: "Overloaded", failureReason: "provider_overloaded" },
          { content: genericFailure, failureReason: "provider_overloaded" },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (8/9) presents the content safety refusal",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          { error: "Refused", failureReason: "safety_policy_refusal" },
          {
            content:
              "The model provider rejected this request under its content safety policy. Retrying the same input will fail again. Try rephrasing the request, starting a new conversation, or switching to a different model.",
            failureReason: "safety_policy_refusal",
          },
        ),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-055 (9/9) presents the unavailable Codex access program on a Codex Run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectPresentedRunFailure(
          {
            error: "Codex access program unavailable",
            failureReason: "codex_access_program_unavailable",
          },
          {
            content:
              "Codex sent an access-program selector that is unavailable for this account. The same conversation may be retried; no entitlement or account-setting change is required.",
            failureReason: "codex_access_program_unavailable",
          },
          "gpt-6-astra",
        ),
      ).resolves.toBeUndefined();
    },
  );
});

describe("CHAT-02: completed chat callback chain", () => {
  it(
    "chat-callbacks.bdd-001 persists output, titles, recommends follow-ups, notifies and auto-sends the queued template message",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const generated = captureGeneratedText({
        title: "Debugging Node Apps",
        other: "Generated summary",
      });
      const owner = await publicChatActor(context);
      fixture.chatCallbacks.enableVapid();
      await fixture.chatCallbacks.registerPushSubscription(owner.actor);
      const prompt = "How do I debug my Node app locally?";
      const first = await launch(owner, prompt);
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            threadId: first.threadId,
            clientEventId: randomUUID(),
            prompt: "queued next turn",
            hasTextContent: true,
            userMessage: {
              version: 1,
              parts: [
                {
                  type: "template",
                  titleSnapshot: "Playful Launch",
                  template: {
                    type: "presentation",
                    selection: {
                      templateId: "template:html-ppt-playful-launch",
                    },
                  },
                },
                { type: "text", text: "queued next turn" },
              ],
            },
          },
          [201],
        ),
        [201],
      );
      const sentinel = await launch(owner, "Sentinel thread");
      await fixture.cancelChatRun(
        owner.actor,
        sentinel.runId,
        sentinel.headers,
      );
      await webhooks.requestAgentEvents(
        { runId: first.runId, events: [assistantText(0, "final answer")] },
        first.headers,
        [200],
      );
      await fixture.completeChatRunOk(first.runId, first.headers, {
        lastEventSequence: 0,
      });
      const resent = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(resent.runId, resent.sandboxToken);
      const [{ events }, rows, thread] = await Promise.all([
        fixture.chat.listThreadEvents(owner.actor, first.threadId),
        fixture.chat.listThreadEventRows(owner.actor, first.threadId),
        fixture.chat.requestReadThreadMetadata(
          owner.actor,
          first.threadId,
          [200],
        ),
      ]);
      createRouteMocks(context).clerk.session(
        owner.actor.userId,
        owner.actor.orgId,
        owner.actor.orgRole,
      );
      const sidebar = await accept(
        setupApp({ context, routes: chatThreadRoutes })(
          chatThreadsContract,
        ).events({
          headers: { authorization: "Bearer clerk-session" },
          query: {},
        }),
        [200],
      );
      const forRun = events.filter((event) => {
        return event.runId === first.runId;
      });
      expect(
        forRun
          .filter((event) => {
            return event.eventType !== "input.prompt";
          })
          .map((event) => {
            return [event.eventType, event.content];
          }),
      ).toStrictEqual([
        ["output.message", "final answer"],
        ["run.completed", null],
      ]);
      expect(
        channelsPublishedTo(context.mocks, "desktopShellAuthorizationChanged"),
      ).not.toHaveLength(0);
      expect(
        generated.title.filter((request) => {
          return request.includes(prompt);
        }),
      ).toHaveLength(1);
      expect(thread.body).toMatchObject({ title: "Debugging Node Apps" });
      expect(sidebar.body.events.at(-1)).toMatchObject({
        kind: "sort_touched",
        chatThreadId: first.threadId,
      });
      expect(
        context.mocks.webpush.sendNotification.mock.calls
          .map((call) => {
            return JSON.parse(String(call[1])) as { readonly url?: string };
          })
          .filter((push) => {
            return push.url?.endsWith(`/chats/${first.threadId}`);
          }),
      ).toStrictEqual([
        {
          title: prompt,
          body: "Generated summary",
          url: expect.stringContaining(`/chats/${first.threadId}`),
        },
      ]);
      expect(resent.prompt).toContain(
        "[Template #1: Playful Launch Presentation (presentation)]queued next turn",
      );
      expect(resent.prompt).toContain("presentation-html");
      expect(resent.prompt).toContain(
        "okou resource pull template:html-ppt-playful-launch",
      );
      expect(resent.appendSystemPrompt ?? "").not.toContain(
        "okou resource pull template:html-ppt-playful-launch",
      );
      expect(resent.environment?.["CLAUDE_CODE_OAUTH_TOKEN"]).toBeDefined();
      const queuedRows = rows.filter((row) => {
        return (
          row.eventType === "input.prompt" &&
          JSON.stringify(row.payload).includes("queued next turn")
        );
      });
      expect(
        queuedRows.map((row) => {
          return row.runId;
        }),
      ).toStrictEqual([null, resent.runId]);
      expect(
        channelsPublishedTo(
          context.mocks,
          `chatThreadMessageCreated:${first.threadId}`,
        ),
      ).not.toHaveLength(0);
    },
  );
});
