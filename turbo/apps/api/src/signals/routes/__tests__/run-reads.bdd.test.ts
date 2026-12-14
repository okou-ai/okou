import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createAuthDeviceSupportApi } from "./helpers/api-bdd-auth-device-support";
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
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { createChatEventsFixture } from "./helpers/chat-events-fixture";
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
  const chat = createChatFilesBddApi(context);
  const webhooks = createWebhookCallbackApi(context);
  const fixture = createChatEventsFixture(context);

  async function onboardWorkspaceMember(orgId: string) {
    const member = bdd.user({ orgId, orgRole: "org:member" });
    const memberOwner = publicRunOwner(context, member);
    await bdd.completeOnboarding(member);
    const { model } = await runs.ensurePersonalSubscriptionModel(member);
    return { member, memberOwner, model };
  }

  async function findLaunchedRunId(
    actor: ApiTestUser,
    threadId: string,
    clientEventId: string,
  ): Promise<string> {
    const { events } = await chat.listThreadEvents(actor, threadId);
    const runId = events.find((event) => {
      return event.revokesEventId === clientEventId;
    })?.runId;
    if (!runId) {
      throw new Error(`Expected launched run for event "${clientEventId}"`);
    }
    return runId;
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

      const ownerEventId = randomUUID();
      const memberEventId = randomUUID();
      const ownerSent = await owner.requestSendEvent(
        owner.actor,
        {
          prompt: "owner concurrency run",
          model: owner.model,
          clientEventId: ownerEventId,
        },
        [201],
      );
      const memberSent = await memberOwner.run(() => {
        return chat.requestSendEvent(
          member,
          {
            prompt: "member concurrency run",
            model: memberModel,
            clientEventId: memberEventId,
          },
          [201],
        );
      });
      if (ownerSent.status !== 201 || memberSent.status !== 201) {
        throw new Error("Expected both concurrency chat sends to succeed");
      }
      await flushWaitUntilForTest();

      const ownerRunId = await findLaunchedRunId(
        owner.actor,
        ownerSent.body.threadId,
        ownerEventId,
      );
      const memberRunId = await findLaunchedRunId(
        member,
        memberSent.body.threadId,
        memberEventId,
      );
      owner.rememberExecution(
        ownerRunId,
        runs.dispatchedRun(ownerRunId).executionContext.sandboxToken,
      );
      memberOwner.rememberExecution(
        memberRunId,
        runs.dispatchedRun(memberRunId).executionContext.sandboxToken,
      );

      const support = createAuthDeviceSupportApi(context);
      const disabled = await runs.readRunQueue(owner.actor, true);
      expect(disabled.body.myComputers).toBeUndefined();
      await support.updateFeatureSwitches(owner.actor, {
        [FeatureSwitchKey.Computers]: true,
      });
      const personal = await runs.readRunQueue(owner.actor, true);
      expect(personal.body.myComputers).toMatchObject([
        { runId: ownerRunId, threadId: ownerSent.body.threadId },
      ]);
      expect(personal.body.concurrency.active).toBe(2);
      const queue = await runs.readRunQueue(owner.actor);
      expect(queue.body.myComputers).toBeUndefined();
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

      const ownerEventId = randomUUID();
      const memberEventId = randomUUID();
      const ownerSent = await owner.requestSendEvent(
        owner.actor,
        {
          prompt: "target run a",
          model: owner.model,
          clientEventId: ownerEventId,
        },
        [201],
      );
      const memberSent = await memberOwner.run(() => {
        return chat.requestSendEvent(
          member,
          {
            prompt: "member active run",
            model: memberModel,
            clientEventId: memberEventId,
          },
          [201],
        );
      });
      if (ownerSent.status !== 201 || memberSent.status !== 201) {
        throw new Error("Expected both cap=2 chat sends to succeed");
      }
      await flushWaitUntilForTest();

      const runAId = await findLaunchedRunId(
        owner.actor,
        ownerSent.body.threadId,
        ownerEventId,
      );
      const memberRunId = await findLaunchedRunId(
        member,
        memberSent.body.threadId,
        memberEventId,
      );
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
    "run-reads.bdd-007 reports a completed run as missing to cancellation",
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
        [404],
      );
      expectApiError(cancelled.body);
      expect(cancelled.body.error.code).toBe("NOT_FOUND");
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
      const readFourth = await runs.readThreadRunOutcome(
        owner.actor,
        fourth.threadId,
        fourthRun.runId,
      );
      expect(["pending", "running"]).toContain(readFourth.status);
    },
  );
});
