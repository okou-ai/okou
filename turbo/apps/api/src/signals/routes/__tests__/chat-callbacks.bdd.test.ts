import { randomUUID } from "node:crypto";
import { logsByIdContract } from "@okouai/api-contracts/contracts/logs";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { beforeAll, describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_SINGLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { createApiTestKmsClient } from "../../../__tests__/secret-kms";
import { clearMockedEnv, mockEnv } from "../../../lib/env";
import { setSecretKmsClientForTests } from "../../../lib/secret-kms-client";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { logsRoutes } from "../logs";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { publicChatActor } from "./helpers/public-chat-actor";
import { createRouteMocks } from "./helpers/route-test";
import { createApnsFixture, registerIosPush } from "./helpers/ios-push";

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
  // Initialize the public entitlement, subscription and Runner registration
  // paths with a warmup actor that no scenario shares, then the send admission
  // and request validation the scenarios use. Nothing is dispatched.
  mockEnv("SECRETS_KMS_KEY_ID", "alias/okou-secrets-test");
  setSecretKmsClientForTests(createApiTestKmsClient());
  await (async () => {
    const warmup = fixture.bdd.user();
    const [, runnerGroup] = await Promise.all([
      fixture.api.grantProEntitlement(warmup),
      fixture.api.configureRunnerGroup(),
    ]);
    const { model } = await fixture.api.ensurePersonalSubscriptionModel(warmup);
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
    readonly model?: string;
    readonly clearPreference?: boolean;
  },
  failure: { readonly error: string; readonly failureReason: string },
) {
  const owner = await publicChatActor(context);
  const sent = await accept(
    fixture.chat.requestSendEvent(
      owner.actor,
      {
        model: options.model ?? owner.model,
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
