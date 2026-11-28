import { randomUUID, verify } from "node:crypto";
import { listImageStyles } from "@okouai/core/resource-registry";
import { logsByIdContract } from "@okouai/api-contracts/contracts/logs";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import {
  chatThreadModelSelectionContract,
  chatThreadsContract,
} from "@okouai/api-contracts/contracts/chat-threads";
import { beforeAll, describe, expect, it, onTestFinished } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createApiTestKmsClient } from "../../../__tests__/secret-kms";
import { clearMockedEnv, mockEnv } from "../../../lib/env";
import { setSecretKmsClientForTests } from "../../../lib/secret-kms-client";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { chatThreadRoutes } from "../chat-threads";
import { logsRoutes } from "../logs";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { channelsPublishedTo } from "./helpers/realtime-publications";
import { createApnsFixture, registerIosPush } from "./helpers/ios-push";
import { addRecoverySubscription } from "./helpers/subscription-recovery";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
import { createBddIntegrationApi } from "./helpers/api-bdd-integrations";
import { uniqueSlackUserId } from "./helpers/slack-public-install";
import {
  mockGoogleText,
  VERTEX_TEXT_URL,
  vertexTextRequest,
  vertexTextResponse,
} from "./helpers/google-text";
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
const logs = setupApp({ context, routes: logsRoutes })(logsByIdContract);

type ChatOwner = Awaited<ReturnType<typeof publicChatActor>>;

async function launch(owner: ChatOwner, prompt: string) {
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      { model: owner.model, prompt, clientEventId: randomUUID() },
      [201],
    ),
    [201],
  );
  const execution = await runs.nextReceivedExecution(owner.runnerGroup);
  owner.rememberExecution(execution.runId, execution.sandboxToken);
  return {
    runId: execution.runId,
    threadId: sent.body.threadId,
    headers: { authorization: `Bearer ${execution.sandboxToken}` },
  };
}

async function readLog(actor: ApiTestUser, runId: string) {
  createRouteMocks(context).clerk.session(
    actor.userId,
    actor.orgId,
    actor.orgRole,
  );
  const response = await accept(
    logs.getById({
      headers: { authorization: "Bearer clerk-session" },
      params: { id: runId },
    }),
    [200],
  );
  return response.body;
}

beforeAll(async () => {
  // A dedicated warmup actor initializes the public entitlement, subscription,
  // Runner registration, dispatch and completion paths by running one real Run
  // to completion. No scenario reads or asserts the warmup actor's data. An
  // unfunded send then initializes rejected admission, and unauthenticated
  // requests initialize request validation.
  mockEnv("SECRETS_KMS_KEY_ID", "alias/okou-secrets-test");
  setSecretKmsClientForTests(createApiTestKmsClient());
  await (async () => {
    const warmup = fixture.bdd.user();
    const [, runnerGroup] = await Promise.all([
      fixture.api.grantProEntitlement(warmup),
      fixture.api.configureRunnerGroup(),
    ]);
    const { model } = await fixture.api.ensurePersonalSubscriptionModel(warmup);
    await addRecoverySubscription(context, warmup, "codex-oauth-token");
    fixture.chatCallbacks.acceptChatObjectStorage();
    fixture.api.acceptStorageDownloads();
    fixture.api.acceptTelemetryIngest();
    fixture.chatCallbacks.disableVapid();
    await accept(
      fixture.chat.requestSendEvent(
        warmup,
        { model, prompt: "Initialize dispatch", clientEventId: randomUUID() },
        [201],
      ),
      [201],
    );
    const execution = await runs.nextReceivedExecution(runnerGroup);
    await fixture.completeChatRunOk(execution.runId, {
      authorization: `Bearer ${execution.sandboxToken}`,
    });
    await flushWaitUntilForTest();
    const unfunded = fixture.bdd.user();
    fixture.chatCallbacks.acceptChatObjectStorage();
    await accept(
      fixture.chat.requestSendEvent(
        unfunded,
        { model: null, prompt: "Initialize", clientEventId: randomUUID() },
        [201],
      ),
      [201],
    );
    await flushWaitUntilForTest();
  })().finally(() => {
    clearMockedEnv();
    setSecretKmsClientForTests(undefined);
  });
  await Promise.all([
    fixture.chat.requestSendEvent(
      null,
      { model: null, prompt: "Initialize", clientEventId: randomUUID() },
      [401],
    ),
    webhooks.requestAgentComplete(
      { runId: randomUUID(), exitCode: 0 },
      { authorization: "Bearer invalid-sandbox-token" },
      [401],
    ),
    runs.requestReadRun(null, randomUUID(), [401]),
  ]);
});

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
  await flushWaitUntilForTest();
  const [{ events }, rows, detail, log] = await Promise.all([
    fixture.chat.listThreadEvents(owner.actor, sent.body.threadId),
    fixture.chat.listThreadEventRows(owner.actor, sent.body.threadId),
    runs.readRun(owner.actor, execution.runId),
    readLog(owner.actor, execution.runId),
  ]);
  return {
    owner,
    threadId: sent.body.threadId,
    runId: execution.runId,
    failed: events.filter((event) => {
      return (
        event.eventType === "run.failed" && event.runId === execution.runId
      );
    }),
    linkedPrompts: rows.filter((row) => {
      return row.eventType === "input.prompt" && row.runId !== null;
    }),
    detail,
    log,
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
  for (const detail of [reads.detail, reads.log]) {
    expect(detail).toMatchObject({
      status: "failed",
      failureReason: failure.failureReason,
    });
  }
  expect(reads.linkedPrompts).toHaveLength(1);
}

describe("CHAT-02: failed chat callbacks", () => {
  it(
    "chat-callbacks.bdd-045 presents a personal subscription's low balance across chat and detail reads",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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

  it(
    "chat-callbacks.bdd-059 keeps credential recovery state for revoked personal credentials",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      expect(reads.detail).toMatchObject({
        status: "failed",
        failureReason: "invalid_credentials",
        source: { providerType: "claude-code-oauth-token" },
      });
    },
  );

  it(
    "chat-callbacks.bdd-060 recovers a reconnect-required personal subscription after the token is replaced",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      expect(reads.detail).toMatchObject({
        status: "failed",
        failureReason: "reconnect_required",
        source: { providerType: "claude-code-oauth-token" },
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
      await flushWaitUntilForTest();
      await expect(
        runs.readRun(owner.actor, retry.runId),
      ).resolves.toMatchObject({ status: "completed" });
    },
  );

  it(
    "chat-callbacks.bdd-053 keeps ChatGPT (Codex) subscription recovery on a Web Run after the default changes",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const reads = await failedRunReads(
        {
          model: "gpt-6-astra",
          beforeSend: async (owner) => {
            await addRecoverySubscription(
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
      expect(reads.failed[0]?.content).not.toContain("Upgrade to Pro");
      expect(reads.detail).toMatchObject({
        status: "failed",
        failureReason: "usage_limit",
        source: { providerType: "codex-oauth-token", model: "gpt-6-astra" },
      });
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
  const [apns] = await Promise.all([
    createApnsFixture(context),
    registerIosPush(context, { userId: owner.actor.userId, orgId }),
  ]);
  const run = await launch(owner, "Prepare the weekly summary");
  await beforeCompletion({ owner, threadId: run.threadId });
  await fixture.completeChatRunOk(run.runId, run.headers);
  await flushWaitUntilForTest();
  return apns.requests.map((request) => {
    return request.payload;
  });
}

describe("CHAT-02: push notification gating", () => {
  it(
    "chat-callbacks.bdd-079 sends only a cleared badge for a muted thread",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      captureGeneratedText({ failAll: true });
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
      await flushWaitUntilForTest();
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
      expect(
        events.filter((event) => {
          return event.eventType === "output.followups";
        }),
      ).toStrictEqual([]);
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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

async function runWithQueuedMessage(queued: string) {
  const owner = await publicChatActor(context);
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
  return { owner, run };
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
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const queued = "Then summarize the open questions";
      const { owner, run } = await runWithQueuedMessage(queued);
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

  it(
    "chat-callbacks.bdd-034 records recovery when completion with native history follows cancellation",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const queued = "Continue after the cancelled run";
      const { owner, run } = await runWithQueuedMessage(queued);
      await runs.requestCancelRun(owner.actor, run.runId, [200]);
      const completed = await webhooks.requestAgentComplete(
        {
          runId: run.runId,
          exitCode: 0,
          completion: {
            cliAgentType: "claude-code",
            cliAgentSessionId: `bdd-cli-${run.runId}`,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        run.headers,
        [200],
      );
      expect(completed.body).toStrictEqual({ success: true, status: "failed" });
      await flushWaitUntilForTest();
      const replacement = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(replacement.runId, replacement.sandboxToken);
      expect(replacement.prompt).toBe(queued);
      await expect(runs.readRun(owner.actor, run.runId)).resolves.toMatchObject(
        { status: "cancelled" },
      );
      await expect(
        promptRuns(owner, run.threadId, queued),
      ).resolves.toMatchObject([{ runId: replacement.runId }]);
    },
  );
});

async function completedThenRunning(owner: ChatOwner) {
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: "claude-opus-5-5",
        prompt: "How do I parse JSON?",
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
  await flushWaitUntilForTest();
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

/** Vertex text boundary: record each generated feature's user content. */
function captureGeneratedText(replies: {
  readonly title?: string;
  readonly followups?: readonly Readonly<Record<string, string>>[];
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
  mockGoogleText();
  server.use(
    http.post(VERTEX_TEXT_URL, async ({ request }) => {
      const parsed = vertexTextRequest(await request.json(), request.url);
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
      const isFollowup = system.includes("recommended follow-up messages");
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
      return vertexTextResponse(
        isTitle
          ? (replies.title ?? "Untitled")
          : isFollowup
            ? JSON.stringify(replies.followups ?? [])
            : (replies.other ?? JSON.stringify([])),
      );
    }),
  );
  return recorded;
}

describe("CHAT-02: auto-send across a model switch", () => {
  it(
    "chat-callbacks.bdd-070 resumes the CLI session when the queued model stays in the same family",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
      const resumed = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(resumed.runId, resumed.sandboxToken);
      expect(resumed.prompt).toBe("Compare it with the DOM approach");
      expect(resumed.nativeContinuation.sessionId).toBe(
        `bdd-cli-${second.runId}`,
      );
      expect(resumed.environment?.["ANTHROPIC_MODEL"]).toBe("claude-fable-5-1");
    },
  );

  it(
    "chat-callbacks.bdd-069 rejects a queued message whose model the workspace no longer offers",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
        expect.stringContaining("How do I parse JSON?"),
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
  const [apns] = await Promise.all([
    createApnsFixture(context),
    fixture.chatCallbacks.registerPushSubscription(owner.actor),
  ]);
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
  await flushWaitUntilForTest();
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
      await flushWaitUntilForTest();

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
      const runContext = probe.appendSystemPrompt ?? "";
      expect(probe.prompt).toBe(probeText);
      expect(probe.nativeContinuation.sessionId).toBeNull();
      expect(runContext).toContain("# Incomplete Rounds Context");
      expect(runContext.match(/RUN_STATUS: failed/gu)).toHaveLength(1);
      expect(runContext).toContain(failedText);
      expect(runContext).toContain(`[Web file] ${filename} (text/plain)`);
      expect(runContext).toContain(fileId);
    },
  );
});

describe("CHAT-02: native badge updates", () => {
  it(
    "chat-callbacks.bdd-075 updates the icon badge after reads, unread changes, muting and bulk reads without another alert",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const orgId = owner.actor.orgId;
      if (!orgId) {
        throw new Error("Expected the device owner's workspace");
      }
      const [apns] = await Promise.all([
        createApnsFixture(context),
        registerIosPush(context, { userId: owner.actor.userId, orgId }),
      ]);
      const run = await launch(owner, "Prepare the weekly summary");
      await fixture.completeChatRunOk(run.runId, run.headers);
      await flushWaitUntilForTest();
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
        await flushWaitUntilForTest();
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
        runs.readRun(owner.actor, replacement.runId),
      ).resolves.toMatchObject({ status: "running" });
    },
  );
});

async function denseRunInThread(owner: ChatOwner) {
  const anchor = await launch(owner, "Anchor the dense conversation");
  await fixture.completeChatRunOk(anchor.runId, anchor.headers);
  await flushWaitUntilForTest();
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const { threadId, dense, headers, outputs } =
        await denseRunInThread(owner);
      await fixture.completeChatRunOk(dense.runId, headers, {
        lastEventSequence: 204,
      });
      await flushWaitUntilForTest();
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
      expect(probe.nativeContinuation.sessionId).toBe(`bdd-cli-${dense.runId}`);
      const probeHeaders = { authorization: `Bearer ${probe.sandboxToken}` };
      await fixture.completeChatRunOk(probe.runId, probeHeaders);
      await flushWaitUntilForTest();
      await expect(
        runs.readRun(owner.actor, probe.runId),
      ).resolves.toMatchObject({ status: "completed" });
    },
  );

  it(
    "chat-callbacks.bdd-062 keeps dense failed output in the next Run's incomplete-round context",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
      expect(probe.prompt).toBe(probeText);
      const incomplete = probe.appendSystemPrompt ?? "";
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
    "chat-callbacks.bdd-067 auto-sends the queued attachment after a failure with incomplete-round context and fresh native intent",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const s3 = installS3Fixture(context);
      const first = await launch(owner, "Start the research notes");
      await fixture.completeChatRunOk(first.runId, first.headers);
      await flushWaitUntilForTest();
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
      await flushWaitUntilForTest();
      const resent = await runs.nextReceivedExecution(owner.runnerGroup);
      owner.rememberExecution(resent.runId, resent.sandboxToken);
      expect(resent.prompt).toContain(queuedText);
      expect(resent.prompt).toContain(
        `[Web file] ${queuedFile.filename} (text/plain)`,
      );
      expect(resent.prompt).toContain(queuedFile.id);
      const incomplete = resent.appendSystemPrompt ?? "";
      for (const fragment of [
        "# Incomplete Rounds Context",
        "RUN_STATUS: failed",
        "...[truncated]",
        `[Web file] ${contextFile.filename} (text/plain)`,
      ]) {
        expect(incomplete).toContain(fragment);
      }
      expect(resent.nativeContinuation.sessionId).toBeNull();
      expect(context.mocks.webpush.sendNotification).toHaveBeenCalledTimes(1);

      const laterText = "Then compare both notes";
      await send({ prompt: laterText });
      await webhooks.requestAgentComplete(failure, failingHeaders, [200]);
      await flushWaitUntilForTest();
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
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const style = listImageStyles()[0];
      if (!style) {
        throw new Error("Expected a built-in illustration style");
      }
      const generated = captureGeneratedText({
        title: "Structured Context",
        followups: [{ prompt: "Try a watercolor version", kind: "talk" }],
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
      await flushWaitUntilForTest();
      await accept(
        fixture.chat.requestSendEvent(
          owner.actor,
          {
            model: owner.model,
            threadId,
            clientEventId: randomUUID(),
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
      await flushWaitUntilForTest();
      const thread = await fixture.chat.requestReadThreadMetadata(
        owner.actor,
        threadId,
        [200],
      );
      expect(thread.body).toMatchObject({ title: "Structured Context" });
      const label = `${style.name} (illustration)`;
      expect(generated.title).toStrictEqual([
        expect.stringContaining("first structured request"),
      ]);
      expect(generated.title[0]).toContain(label);
      expect(generated.followups).toHaveLength(1);
      const [followup] = generated.followups;
      for (const rule of [
        "These are quick replies, not task briefs.",
        "Usefulness is a hard requirement",
        "Express exactly one intent in one simple clause or question.",
        "Match the user's language and conversational tone.",
        "Remove every word that is not necessary.",
        "Always return exactly 3 suggestions.",
      ]) {
        expect(followup?.system).toContain(rule);
      }
      for (const text of [
        "first structured request",
        "second structured request",
        "second structured answer",
        label,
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const orgId = owner.actor.orgId;
      if (!orgId) {
        throw new Error("Expected the device owner's workspace");
      }
      const actor = { userId: owner.actor.userId, orgId };
      const apns = await createApnsFixture(context);
      const binding = await registerIosPush(context, actor);
      await registerIosPush(context, actor, {
        environment: "sandbox",
        deviceToken: "cd".repeat(32),
      });
      apns.responses.push({ status: 410, reason: "Unregistered", pause: true });
      const first = await launch(owner, "Prepare the board update");
      const arrived = apns.nextRequest();
      await fixture.completeChatRunOk(first.runId, first.headers);
      await arrived;
      const newToken = "ef".repeat(32);
      await registerIosPush(context, actor, {
        installationId: binding.installationId,
        revision: 2,
        deviceToken: newToken,
      });
      apns.reply();
      await flushWaitUntilForTest();

      apns.responses.push({ status: 410, reason: "Unregistered" });
      const second = await launch(owner, "Retry the board update");
      await webhooks.requestAgentComplete(
        { runId: second.runId, exitCode: 1, error: "Board export failed" },
        second.headers,
        [200],
      );
      await flushWaitUntilForTest();
      const third = await launch(owner, "Share the board update");
      await fixture.completeChatRunOk(third.runId, third.headers);
      await flushWaitUntilForTest();

      expect(apns.requests).toHaveLength(2);
      const [completed, failed] = apns.requests;
      expect(completed?.origin).toBe("https://api.push.apple.com");
      expect(completed?.headers).toMatchObject({
        ":path": `/3/device/${binding.deviceToken}`,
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
        kid: "TESTKEY001",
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
      expect(failed?.headers[":path"]).toBe(`/3/device/${newToken}`);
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
  const run = await launch(owner, "Explain the deployment logs");
  await webhooks.requestAgentEvents(
    { runId: run.runId, events: [...events] },
    run.headers,
    [200],
  );
  await fixture.completeChatRunOk(run.runId, run.headers, {
    lastEventSequence,
  });
  await flushWaitUntilForTest();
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
    "chat-callbacks.bdd-044 (1/4) falls back to the result within the acknowledged sequence after a heartbeat",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
              result: "final fallback answer",
            },
          ],
        },
        run.headers,
        [200],
      );
      await fixture.completeChatRunOk(run.runId, run.headers, {
        lastEventSequence: 2,
      });
      await flushWaitUntilForTest();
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
      await flushWaitUntilForTest();
      const outputs = await runOutputs(owner, run.threadId, run.runId);
      expect(
        outputs.map((output) => {
          return output.content;
        }),
      ).toStrictEqual(["final fallback answer"]);
    },
  );

  it(
    "chat-callbacks.bdd-044 (2/4) extracts a Codex agent_message item",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
        runs.readRun(owner.actor, run.runId),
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
      await expect(runs.readRun(owner.actor, run.runId)).resolves.toMatchObject(
        { status: "cancelled" },
      );
      await fixture.chat.requestReadThread(owner.actor, run.threadId, [404]);
    },
  );

  it(
    "chat-callbacks.bdd-011 omits recommended follow-ups after rejected credentials without exposing the provider detail",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
      expect(
        events.filter((event) => {
          return event.eventType === "output.followups";
        }),
      ).toStrictEqual([]);
      expect(JSON.stringify(events)).not.toContain(privateDetail);
    },
  );

  it(
    "chat-callbacks.bdd-022 keeps the completed output after a push delivery failure",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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
    "chat-callbacks.bdd-041 (1/2) completes a Run that posted only a user event without output",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
      await flushWaitUntilForTest();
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

  it(
    "chat-callbacks.bdd-041 (2/2) keeps the newest result-only output across repeated deliveries",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context);
      const newest = {
        type: "result",
        sequenceNumber: 2,
        result: "DB result fallback answer",
      };
      const { outputs } = await completedOutputs(
        owner,
        [
          newest,
          newest,
          { type: "result", sequenceNumber: 1, result: "Older result" },
        ],
        2,
      );
      expect(outputs).toStrictEqual(["DB result fallback answer"]);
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
  await flushWaitUntilForTest();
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
  expect(archived).toBe(!unarchived);
  await expect(
    unarchivedEvents(owner.actor, run.threadId),
  ).resolves.toHaveLength(unarchived ? 1 : 0);
}

describe("CHAT-02: automatic unarchive on terminal callbacks", () => {
  it(
    "chat-callbacks.bdd-027 (1/4) unarchives a completed Run's thread once",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectArchivedTerminal("complete", "run.completed", true),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-027 (2/4) unarchives a failed Run's thread once",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectArchivedTerminal("fail", "run.failed", true),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-027 (3/4) keeps a cancelled Run's thread archived",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectArchivedTerminal("cancel", "run.cancelled", false),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-027 (4/4) unarchives a Run failed with cancellation text",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
  await flushWaitUntilForTest();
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
  await flushWaitUntilForTest();
  await expect(indicators()).resolves.toMatchObject({ state: "unread" });
  await expect(thread()).resolves.toStrictEqual({
    archived: true,
    muted: false,
  });
}

describe("CHAT-02: muted terminal callbacks", () => {
  it(
    "chat-callbacks.bdd-026 (1/2) keeps a completed muted Run silent and archived until unmuted",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      await expect(
        expectMutedArchivedTerminal("complete"),
      ).resolves.toBeUndefined();
    },
  );

  it(
    "chat-callbacks.bdd-026 (2/2) keeps a failed muted Run silent and archived until unmuted",
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const suggestions: readonly Readonly<Record<string, string>>[] = [
        {
          prompt: "Save invoice reconciliation as a workflow",
          kind: "workflow",
        },
        { prompt: "Save the vendor follow-up as a workflow", kind: "workflow" },
        {
          prompt: "Draft the reconciliation email",
          kind: "email",
          generationType: "website",
        },
        { prompt: "Draft a reminder email", kind: "email" },
        { prompt: "Flag the unmatched invoices", kind: "talk" },
      ];
      const generated = captureGeneratedText({ followups: suggestions });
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
      await flushWaitUntilForTest();
      const { events } = await fixture.chat.listThreadEvents(
        owner.actor,
        run.threadId,
      );
      const followups = events.filter((event) => {
        return event.eventType === "output.followups";
      });
      expect(generated.followups).toHaveLength(1);
      expect(generated.followups[0]?.system).toContain('"kind":"workflow"');
      expect(generated.followups[0]?.system).toContain('"kind":"email"');
      expect(
        followups.map((event) => {
          return JSON.parse(String(event.content)) as unknown;
        }),
      ).toStrictEqual([
        {
          version: 1,
          followups: [
            {
              prompt: "Save invoice reconciliation as a workflow",
              kind: "workflow",
            },
            { prompt: "Draft the reconciliation email", kind: "email" },
            { prompt: "Flag the unmatched invoices", kind: "talk" },
          ],
        },
      ]);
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
    await addRecoverySubscription(context, owner.actor, "codex-oauth-token");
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
  await flushWaitUntilForTest();
  expect(
    channelsPublishedTo(context.mocks, `chatThreadMessageCreated:${threadId}`),
  ).not.toHaveLength(0);
  const [{ events }, rows, detail] = await Promise.all([
    fixture.chat.listThreadEvents(owner.actor, threadId),
    fixture.chat.listThreadEventRows(owner.actor, threadId),
    runs.readRun(owner.actor, execution.runId),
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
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
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const generated = captureGeneratedText({
        title: "Debugging Node Apps",
        followups: [
          {
            prompt:
              "Walk me through attaching the Node inspector to a running process and setting conditional breakpoints",
            kind: "talk",
          },
          {
            prompt: "Build a Node debugging checklist site",
            kind: "generate",
            generationType: "website",
          },
        ],
        other: "Generated summary",
      });
      const owner = await publicChatActor(context);
      fixture.chatCallbacks.enableVapid();
      await fixture.chatCallbacks.registerPushSubscription(owner.actor);
      const prompt = "How do I debug my Node app?";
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
      await flushWaitUntilForTest();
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
        [
          "output.followups",
          JSON.stringify({
            version: 1,
            followups: [
              {
                prompt:
                  "Walk me through attaching the Node inspector to a running process and setting conditional breakpoints",
                kind: "talk",
              },
              {
                prompt: "Build a Node debugging checklist site",
                kind: "generate",
                generationType: "website",
              },
            ],
          }),
        ],
      ]);
      expect(generated.followups).toHaveLength(1);
      expect(generated.followups[0]?.user).toContain("final answer");
      expect(generated.followups[0]?.user).not.toContain("queued next turn");
      expect(generated.followups[0]?.system).toContain("website");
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
      expect(resent.prompt).toBe(
        "[Template #1: Playful Launch Presentation (presentation)]queued next turn",
      );
      expect(resent.appendSystemPrompt).toContain("presentation-html");
      expect(resent.appendSystemPrompt).toContain(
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

describe("CHAT-02: Slack completion read state", () => {
  it(
    "chat-callbacks.bdd-024 consumes the whole thread's unread state without push or unarchive for a Slack Run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      captureGeneratedText({
        followups: [{ prompt: "Share the summary", kind: "talk" }],
      });
      const owner = await publicChatActor(context);
      const { actor } = owner;
      const integrations = createBddIntegrationApi(context);
      integrations.configureSlackAppMocks();
      const slackUserId = uniqueSlackUserId();
      const slack = await integrations.installSlackWorkspace(actor, {
        installerSlackUserId: slackUserId,
      });
      onTestFinished(async () => {
        await integrations.requestSlackDisconnect(actor, "uninstall", [200]);
      });
      const slackRun = async (text: string, ts: string) => {
        await integrations.postSlackEvent(slack.teamId, {
          type: "app_mention",
          user: slackUserId,
          channel: "C123",
          channel_type: "channel",
          ts,
          thread_ts: "1753257600.000100",
          text: `<@${slack.botUserId}> ${text}`,
        });
        await flushWaitUntilForTest();
        const execution = await runs.nextReceivedExecution(owner.runnerGroup);
        owner.rememberExecution(execution.runId, execution.sandboxToken);
        const headers = { authorization: `Bearer ${execution.sandboxToken}` };
        await webhooks.requestAgentEvents(
          {
            runId: execution.runId,
            events: [assistantText(0, `Slack answer: ${text}`)],
          },
          headers,
          [200],
        );
        await fixture.completeChatRunOk(execution.runId, headers, {
          lastEventSequence: 0,
        });
        await flushWaitUntilForTest();
        return {
          runId: execution.runId,
          threadId: execution.platformEnvironment.OKOU_CHAT_THREAD_ID,
        };
      };
      const firstSlack = await slackRun(
        "summarize the plan",
        "1753257600.000100",
      );
      const threadId = firstSlack.threadId;
      if (!threadId) {
        throw new Error("Expected the Slack Run's chat thread");
      }
      fixture.chatCallbacks.enableVapid();
      await fixture.chatCallbacks.registerPushSubscription(actor);
      const web = await probeRun(owner, threadId, "Add the budget section");
      await fixture.completeChatRunOk(web.runId, {
        authorization: `Bearer ${web.sandboxToken}`,
      });
      await flushWaitUntilForTest();
      expect(context.mocks.webpush.sendNotification).toHaveBeenCalledTimes(1);
      await fixture.chat.requestSetThreadArchived(actor, threadId, true, [204]);

      const secondSlack = await slackRun("now share it", "1753257700.000200");
      expect(secondSlack.threadId).toBe(threadId);
      const [{ events }, indicators, read, metadata] = await Promise.all([
        fixture.chat.listThreadEvents(actor, threadId),
        fixture.chat.requestIndicators(actor, [200]),
        fixture.chat.requestReadThread(actor, threadId, [200]),
        fixture.chat.requestReadThreadMetadata(actor, threadId, [200]),
      ]);
      const forSecond = events.filter((event) => {
        return event.runId === secondSlack.runId;
      });
      const completedAt = forSecond.find((event) => {
        return event.eventType === "run.completed";
      })?.createdAt;
      const followupsAt = forSecond.find((event) => {
        return event.eventType === "output.followups";
      })?.createdAt;
      if (!completedAt || !followupsAt) {
        throw new Error(
          "Expected the Slack Run's completed marker and follow-ups",
        );
      }
      if (!("threads" in indicators.body) || !("archived" in metadata.body)) {
        throw new Error("Expected the member's indicators and thread metadata");
      }
      expect(indicators.body.threads[threadId]).toBeUndefined();
      expect(indicators.body.unreadAt[threadId]).toBeUndefined();
      expect(context.mocks.webpush.sendNotification).toHaveBeenCalledTimes(1);
      expect(metadata.body).toMatchObject({ archived: true, muted: false });
      if (!("lastReadAt" in read.body) || read.body.lastReadAt === null) {
        throw new Error("Expected the thread's read cursor");
      }
      const lastReadAt = Date.parse(read.body.lastReadAt);
      expect(lastReadAt).toBeGreaterThanOrEqual(Date.parse(completedAt));
      expect(lastReadAt).toBeGreaterThanOrEqual(Date.parse(followupsAt));
      await expect(unarchivedEvents(actor, threadId)).resolves.toHaveLength(0);
    },
  );
});
