import { randomUUID } from "node:crypto";
import { logsByIdContract } from "@okouai/api-contracts/contracts/logs";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { chatThreadModelSelectionContract } from "@okouai/api-contracts/contracts/chat-threads";
import { beforeAll, describe, expect, it } from "vitest";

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
import { createApnsFixture, registerIosPush } from "./helpers/ios-push";
import { addRecoverySubscription } from "./helpers/subscription-recovery";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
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
  readonly failAll?: boolean;
}) {
  const recorded = { title: [] as string[], other: [] as string[] };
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
      (isTitle ? recorded.title : recorded.other).push(user);
      if (replies.failAll) {
        return HttpResponse.json(
          { error: { code: 429, status: "RESOURCE_EXHAUSTED" } },
          { status: 429 },
        );
      }
      return vertexTextResponse(
        isTitle ? (replies.title ?? "Untitled") : JSON.stringify([]),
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
