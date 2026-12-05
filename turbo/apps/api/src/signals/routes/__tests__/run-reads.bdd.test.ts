import { randomUUID } from "node:crypto";
import { describe, expect, it } from "vitest";
import { testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { now, nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import {
  createBddApi,
  expectApiError,
  type ApiTestUser,
} from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunReadsApi } from "./helpers/api-bdd-run-reads";
import { createRunsApi } from "./helpers/api-bdd-runs";
import {
  createWebhookCallbackApi,
  deliverOrganizationCreated,
} from "./helpers/api-bdd-webhooks";
import { createWorkflowsBddApi } from "./helpers/api-bdd-workflows";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
import { holdDownloadSigning } from "./helpers/hold-download-signing";
import { publicChatActor } from "./helpers/public-chat-actor";
import { publicRunOwner } from "./helpers/public-run-owner";
import {
  generatedStripeSubscriptionId,
  postSubscriptionInvoicePaid,
  refreshConcurrencyEntitlement,
} from "./helpers/stripe-billing-webhook";
import { apiTestStripeCustomerId } from "../../../__tests__/mocks";

describe("run-reads.bdd", () => {
  const context = testContext();
  const bdd = createBddApi(context);
  const runs = createRunsApi(context);
  const reads = createRunReadsApi(context);
  const chat = createChatFilesBddApi(context);
  const webhooks = createWebhookCallbackApi(context);
  const workflows = createWorkflowsBddApi(context);
  const fixture = createChatEventsFixture(context);

  async function onboardWorkspaceMember(orgId: string) {
    const member = bdd.user({ orgId, orgRole: "org:member" });
    const memberOwner = publicRunOwner(context, member);
    await bdd.completeOnboarding(member);
    const { model } = await runs.ensurePersonalSubscriptionModel(member);
    return { member, memberOwner, model };
  }

  async function findRunIdByPrompt(
    actor: ApiTestUser,
    prompt: string,
  ): Promise<string> {
    const queue = await runs.readRunQueue(actor);
    for (const task of queue.body.runningTasks) {
      if (task.runId) {
        const run = await runs.readRun(actor, task.runId);
        if (run.prompt === prompt) {
          return run.id;
        }
      }
    }
    throw new Error(`Expected running run with prompt "${prompt}"`);
  }

  it(
    "run-reads.bdd-003 groups active concurrency by workspace member",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context, {
        tier: "pro",
        runner: { maxConcurrent: 4 },
      });
      const {
        member,
        memberOwner,
        model: memberModel,
      } = await onboardWorkspaceMember(owner.actor.orgId ?? "");

      await bdd.readMe(owner.actor);
      await bdd.readMe(member);

      await owner.requestSendEvent(
        owner.actor,
        {
          prompt: "owner concurrency run",
          model: owner.model,
          clientEventId: randomUUID(),
        },
        [201],
      );
      await memberOwner.run(() => {
        return chat.requestSendEvent(
          member,
          {
            prompt: "member concurrency run",
            model: memberModel,
            clientEventId: randomUUID(),
          },
          [201],
        );
      });
      await flushWaitUntilForTest();

      const ownerRunId = await findRunIdByPrompt(
        owner.actor,
        "owner concurrency run",
      );
      const memberRunId = await findRunIdByPrompt(
        member,
        "member concurrency run",
      );
      owner.rememberExecution(
        ownerRunId,
        runs.dispatchedRun(ownerRunId).executionContext.sandboxToken,
      );
      memberOwner.rememberExecution(
        memberRunId,
        runs.dispatchedRun(memberRunId).executionContext.sandboxToken,
      );

      const queue = await runs.readRunQueue(owner.actor);
      expect(queue.body.concurrency).toMatchObject({
        tier: "pro",
        limit: 3,
        active: 2,
        available: 1,
      });
      expect(queue.body.concurrency.memberUsage).toHaveLength(2);
      expect(queue.body.concurrency.memberUsage).toStrictEqual(
        expect.arrayContaining([
          {
            userId: owner.actor.userId,
            displayName: "BDD User",
            active: 1,
          },
          {
            userId: member.userId,
            displayName: "BDD User",
            active: 1,
          },
        ]),
      );
    },
  );

  it("run-reads.bdd-002 keeps limited-free plan concurrency visible when the runtime cap is disabled", async () => {
    const member = bdd.user();
    await bdd.bootstrapLimitedFreeOnboarding(member);
    mockEnv("CONCURRENT_RUN_LIMIT_CAP", 0);

    const queue = await runs.readRunQueue(member);
    expect(queue.body.concurrency).toStrictEqual({
      tier: "limited-free-1",
      limit: 2,
      active: 0,
      available: 2,
      memberUsage: [],
    });
  });

  it(
    "run-reads.bdd-004 reads the signed event automation trigger source from logs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = bdd.user();
      const orgId = actor.orgId;
      if (!orgId) {
        throw new Error("Expected a team workspace owner");
      }
      const owner = publicRunOwner(context, actor);
      fixture.chatCallbacks.acceptChatObjectStorage();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-run-reads-auto-key");
      fixture.chatCallbacks.disableVapid();
      const periodEnd = nowDate();
      periodEnd.setTime(now() + 30 * 24 * 60 * 60 * 1000);
      await Promise.all([
        runs.configureRunnerGroup(),
        deliverOrganizationCreated(context, actor),
        postSubscriptionInvoicePaid(context.signal, {
          orgId,
          userId: actor.userId,
          tier: "team",
          customerId: apiTestStripeCustomerId(orgId),
          subscriptionId: generatedStripeSubscriptionId(),
          currentPeriodEnd: periodEnd,
        }),
      ]);

      const started = await owner.run(() => {
        return workflows.startEventAutomationRun(actor);
      });
      owner.rememberExecution(
        started.runId,
        runs.dispatchedRun(started.runId).executionContext.sandboxToken,
      );

      await runs.requestCancelRun(actor, started.runId, [200]);

      const detail = await reads.requestReadLogById(
        actor,
        started.runId,
        [200],
      );
      expect(detail.body).toMatchObject({
        id: started.runId,
        triggerSource: "automation-event",
      });
    },
  );

  it(
    "run-reads.bdd-005 (2/2) enforces cap=2 queue visibility, holds cancelled slots until runner completion, then launches queued work",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 2);
      const owner = await publicChatActor(context, {
        tier: "pro",
        runner: { maxConcurrent: 4 },
      });
      const {
        member,
        memberOwner,
        model: memberModel,
      } = await onboardWorkspaceMember(owner.actor.orgId ?? "");

      // Populate userCache only for owner so owner's task carries their email
      // while the uncached member's task reports userEmail: "unknown".
      await bdd.readMe(owner.actor);

      await owner.requestSendEvent(
        owner.actor,
        {
          prompt: "target run a",
          model: owner.model,
          clientEventId: randomUUID(),
        },
        [201],
      );
      await memberOwner.run(() => {
        return chat.requestSendEvent(
          member,
          {
            prompt: "member active run",
            model: memberModel,
            clientEventId: randomUUID(),
          },
          [201],
        );
      });
      await flushWaitUntilForTest();

      const runAId = await findRunIdByPrompt(owner.actor, "target run a");
      const memberRunId = await findRunIdByPrompt(member, "member active run");
      const runAToken =
        runs.dispatchedRun(runAId).executionContext.sandboxToken;
      const memberToken =
        runs.dispatchedRun(memberRunId).executionContext.sandboxToken;
      owner.rememberExecution(runAId, runAToken);
      memberOwner.rememberExecution(memberRunId, memberToken);

      const fullQueue = await runs.readRunQueue(owner.actor);
      expect(fullQueue.body.concurrency).toMatchObject({
        tier: "pro",
        limit: 2,
        active: 2,
        available: 0,
      });
      expect(fullQueue.body.runningTasks).toHaveLength(2);
      expect(fullQueue.body.runningTasks).toStrictEqual(
        expect.arrayContaining([
          expect.objectContaining({
            runId: runAId,
            userEmail: owner.actor.email,
            isOwner: true,
          }),
          expect.objectContaining({
            runId: null,
            userEmail: "unknown",
            isOwner: false,
          }),
        ]),
      );

      const waiting = await owner.sendWaitingChatInput(owner.actor, {
        prompt: "queued third prompt",
        model: owner.model,
      });
      await flushWaitUntilForTest();

      await runs.requestCancelRun(owner.actor, runAId, [200]);
      await runs.requestCancelRun(member, memberRunId, [200]);
      await flushWaitUntilForTest();

      const afterCancelQueue = await runs.readRunQueue(owner.actor);
      expect(afterCancelQueue.body.concurrency.active).toBe(2);
      const stillWaiting = await chat.listThreadEvents(
        owner.actor,
        waiting.threadId,
      );
      expect(
        stillWaiting.events.some((event) => {
          return event.runId !== undefined;
        }),
      ).toBeFalsy();

      await Promise.all([
        webhooks.requestAgentComplete(
          { runId: runAId, exitCode: 1, error: "Run cancelled" },
          { authorization: `Bearer ${runAToken}` },
          [200],
        ),
        webhooks.requestAgentComplete(
          { runId: memberRunId, exitCode: 1, error: "Run cancelled" },
          { authorization: `Bearer ${memberToken}` },
          [200],
        ),
      ]);
      await flushWaitUntilForTest();

      const launched = await waiting.launchedRun();
      const launchedToken = runs.dispatchedRun(launched.runId).executionContext
        .sandboxToken;
      owner.rememberExecution(launched.runId, launchedToken);

      const launchedQueue = await runs.readRunQueue(owner.actor);
      expect(launchedQueue.body.concurrency.active).toBe(1);

      await runs.requestCancelRun(owner.actor, launched.runId, [200]);
      await webhooks.requestAgentComplete(
        { runId: launched.runId, exitCode: 1, error: "Run cancelled" },
        { authorization: `Bearer ${launchedToken}` },
        [200],
      );
      await flushWaitUntilForTest();

      const finalQueue = await runs.readRunQueue(owner.actor);
      expect(finalQueue.body.concurrency.active).toBe(0);
    },
  );

  it(
    "run-reads.bdd-007 rejects cancellation after a run completes",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = bdd.user();
      const orgId = actor.orgId;
      if (!orgId) {
        throw new Error("Expected a Pro workspace owner");
      }
      const owner = publicRunOwner(context, actor);
      fixture.chatCallbacks.acceptChatObjectStorage();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-run-reads-pro-key");
      fixture.chatCallbacks.disableVapid();
      const periodEnd = nowDate();
      periodEnd.setTime(now() + 30 * 24 * 60 * 60 * 1000);
      const [runnerGroup] = await Promise.all([
        runs.configureRunnerGroup(),
        postSubscriptionInvoicePaid(context.signal, {
          orgId,
          userId: actor.userId,
          tier: "pro",
          customerId: apiTestStripeCustomerId(orgId),
          subscriptionId: generatedStripeSubscriptionId(),
          currentPeriodEnd: periodEnd,
        }),
      ]);

      await owner.run(() => {
        return chat.requestSendEvent(
          actor,
          {
            prompt: "complete before cancel",
            model: null,
            clientEventId: randomUUID(),
          },
          [201],
        );
      });
      const execution = await runs.nextReceivedExecution(runnerGroup);
      owner.rememberExecution(execution.runId, execution.sandboxToken);
      const cliAgentType =
        execution.cliAgentType === "claude-code" ||
        execution.cliAgentType === "codex" ||
        execution.cliAgentType === "pi"
          ? execution.cliAgentType
          : undefined;
      await fixture.completeChatRunOk(
        execution.runId,
        { authorization: `Bearer ${execution.sandboxToken}` },
        {
          cliAgentType,
          cliAgentSessionId: execution.piSessionId ?? execution.runId,
        },
      );
      await flushWaitUntilForTest();

      const cancelled = await runs.requestCancelRun(
        actor,
        execution.runId,
        [400],
      );
      expect(cancelled.status).toBe(400);
      expectApiError(cancelled.body);
      expect(cancelled.body.error.code).toBe("RUN_NOT_CANCELLABLE");
    },
  );

  it(
    "run-reads.bdd-012 enforces chat pick concurrency until the cap is disabled",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const owner = await publicChatActor(context, {
        tier: "pro",
        runner: { maxConcurrent: 6 },
      });

      await Promise.all([
        owner.requestSendEvent(
          owner.actor,
          {
            prompt: "pro slot 1",
            model: owner.model,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        owner.requestSendEvent(
          owner.actor,
          {
            prompt: "pro slot 2",
            model: owner.model,
            clientEventId: randomUUID(),
          },
          [201],
        ),
        owner.requestSendEvent(
          owner.actor,
          {
            prompt: "pro slot 3",
            model: owner.model,
            clientEventId: randomUUID(),
          },
          [201],
        ),
      ]);
      await flushWaitUntilForTest();

      const launchedQueue = await runs.readRunQueue(owner.actor);
      expect(launchedQueue.body.runningTasks).toHaveLength(3);
      for (const { runId } of launchedQueue.body.runningTasks) {
        if (!runId) {
          throw new Error("Expected the owner's running Run ID");
        }
        owner.rememberExecution(
          runId,
          runs.dispatchedRun(runId).executionContext.sandboxToken,
        );
      }

      const fourth = await owner.sendWaitingChatInput(owner.actor, {
        prompt: "pro slot 4 queued",
        model: owner.model,
      });
      await flushWaitUntilForTest();

      const beforeDisable = await chat.listThreadEvents(
        owner.actor,
        fourth.threadId,
      );
      expect(
        beforeDisable.events.some((event) => {
          return event.runId !== undefined;
        }),
      ).toBeFalsy();

      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 0);
      await refreshConcurrencyEntitlement(
        owner.actor,
        owner.customerId,
        context.signal,
      );

      const fourthRun = await fourth.launchedRun();
      owner.rememberExecution(
        fourthRun.runId,
        runs.dispatchedRun(fourthRun.runId).executionContext.sandboxToken,
      );
      const readFourth = await runs.readRun(owner.actor, fourthRun.runId);
      expect(["pending", "running"]).toContain(readFourth.status);
    },
  );

  it(
    "run-reads.bdd-028 (1/2) returns pending run-log detail while download signing is held",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = bdd.user();
      const owner = publicRunOwner(context, actor);
      fixture.chatCallbacks.acceptChatObjectStorage();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-run-reads-pending-key");
      fixture.chatCallbacks.disableVapid();
      context.mocks.ably.publish.mockResolvedValue(undefined);

      await Promise.all([
        runs.configureRunnerGroup(),
        deliverOrganizationCreated(context, actor),
        bdd.updatePersonalInstructions(
          actor,
          `Keep replies brief ${randomUUID()}`,
        ),
      ]);

      const hold = holdDownloadSigning(context);
      const clientEventId = randomUUID();
      const sent = await owner.run(() => {
        return chat.requestSendEvent(
          actor,
          {
            prompt: "pending download signing run",
            model: null,
            clientEventId,
          },
          [201],
        );
      });
      if (sent.status !== 201) {
        throw new Error("Expected the pending run send to be accepted");
      }
      await hold.waitForPending();

      const { events } = await chat.listThreadEvents(actor, sent.body.threadId);
      const pendingRunId = events.find((event) => {
        return event.revokesEventId === clientEventId;
      })?.runId;
      if (!pendingRunId) {
        throw new Error("Expected the send to launch a pending run");
      }

      const pendingDetail = await reads.requestReadLogById(
        actor,
        pendingRunId,
        [200],
      );

      hold.release();
      await flushWaitUntilForTest();

      const pendingToken =
        runs.dispatchedRun(pendingRunId).executionContext.sandboxToken;
      owner.rememberExecution(pendingRunId, pendingToken);
      await runs.requestCancelRun(actor, pendingRunId, [200]);
      await webhooks.requestAgentComplete(
        { runId: pendingRunId, exitCode: 1, error: "Run cancelled" },
        { authorization: `Bearer ${pendingToken}` },
        [200],
      );
      await flushWaitUntilForTest();

      expect(pendingDetail.body).toMatchObject({
        id: pendingRunId,
        status: "pending",
        sessionId: null,
        completedAt: null,
      });
    },
  );

  it(
    "run-reads.bdd-028 (2/2) returns failed run-log detail with unknown failure reason",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const actor = bdd.user();
      const owner = publicRunOwner(context, actor);
      fixture.chatCallbacks.acceptChatObjectStorage();
      runs.acceptStorageDownloads();
      runs.acceptTelemetryIngest();
      mockOptionalEnv("OPENROUTER_API_KEY", "bdd-run-reads-failed-key");
      fixture.chatCallbacks.disableVapid();
      context.mocks.ably.publish.mockResolvedValue(undefined);

      const [runnerGroup] = await Promise.all([
        runs.configureRunnerGroup(),
        deliverOrganizationCreated(context, actor),
      ]);

      await owner.run(() => {
        return chat.requestSendEvent(
          actor,
          {
            prompt: "failing run for log detail",
            model: null,
            clientEventId: randomUUID(),
          },
          [201],
        );
      });
      const execution = await runs.nextReceivedExecution(runnerGroup);
      owner.rememberExecution(execution.runId, execution.sandboxToken);

      await webhooks.requestAgentComplete(
        { runId: execution.runId, exitCode: 1, error: "bdd failure" },
        { authorization: `Bearer ${execution.sandboxToken}` },
        [200],
      );
      await flushWaitUntilForTest();

      const failedDetail = await reads.requestReadLogById(
        actor,
        execution.runId,
        [200],
      );
      expect(failedDetail.body).toMatchObject({
        id: execution.runId,
        status: "failed",
        failureReason: "unknown",
      });
    },
  );
});
