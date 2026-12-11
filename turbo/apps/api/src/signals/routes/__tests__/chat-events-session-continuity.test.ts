import { randomUUID } from "node:crypto";

import { describe, expect, it, onTestFinished } from "vitest";

import { testContext } from "../../../__tests__/test-context";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockEnv } from "../../../lib/env";
import { nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import type { ApiTestUser } from "./helpers/api-bdd";
import { createFirewallApi, secretTemplate } from "./helpers/api-bdd-firewall";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { chatEventDisplayText } from "./helpers/chat-event";
import {
  createChatEventsFixture,
  executionEnvironment,
  modelProviderSecretPlaceholder,
  userMessages,
  type RunnerExecutionInput,
} from "./helpers/chat-events-fixture";

const RECOVERY_PROMPT_SNIPPET =
  "okou chat messages --output-dir /tmp/okou-chat-history";

describe("CHAT-02: run-level model overrides", () => {
  const context = testContext();
  const runsApi = createRunsApi(context);
  const firewall = createFirewallApi(context);
  const webhooks = createWebhookCallbackApi(context);
  const fixture = createChatEventsFixture(context);

  function trackForCleanup(
    runId: string,
    sandboxHeaders: { readonly authorization: string },
    cliAgentType: "claude-code" | "codex" | "pi" = "claude-code",
    cliAgentSessionId?: string,
  ) {
    let settled = false;
    onTestFinished(async () => {
      if (!settled) {
        await fixture.completeChatRunOk(runId, sandboxHeaders, {
          cliAgentType,
          ...(cliAgentSessionId === undefined ? {} : { cliAgentSessionId }),
        });
        await flushWaitUntilForTest();
      }
    });
    return () => {
      settled = true;
    };
  }

  async function resolveCodexFirewallAuth(
    actor: ApiTestUser,
    execution: RunnerExecutionInput,
  ) {
    firewall.seedClerkDirectory(actor);
    const resolved = await firewall.requestFirewallAuth(
      { authorization: `Bearer ${execution.firewallToken}` },
      {
        authHeaders: {
          Authorization: `Bearer ${secretTemplate("CHATGPT_ACCESS_TOKEN")}`,
          "ChatGPT-Account-ID": secretTemplate("CHATGPT_ACCOUNT_ID"),
        },
        secretConnectorMap: execution.secretConnectorMap ?? undefined,
        secretConnectorMetadataMap:
          execution.secretConnectorMetadataMap ?? undefined,
      },
      [200],
    );
    if (resolved.status !== 200) {
      throw new Error("Expected Codex firewall auth resolution");
    }
    return resolved.body.headers;
  }

  it(
    "chat-events-session-continuity-013 resumes the thread's latest session when a waiting input is picked",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      mockEnv("CONCURRENT_RUN_LIMIT_CAP", 2);
      const { actor } = await fixture.entitledNativeChatActor();

      const first = await fixture.sendChatRun(actor, {
        prompt: "Initial completed turn",
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);
      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders);
      await flushWaitUntilForTest();

      const blockerA = await fixture.sendChatRun(actor, {
        prompt: "Blocker run A",
      });
      const blockerB = await fixture.sendChatRun(actor, {
        prompt: "Blocker run B",
      });
      const blockerBExec = await fixture.runExecution(blockerB.runId);
      trackForCleanup(blockerB.runId, blockerBExec.sandboxHeaders);

      const waiting = await fixture.sendWaitingChatInput(actor, {
        threadId: first.threadId,
        prompt: "Queued follow-up prompt",
      });

      await fixture.cancelAndCompleteChatRun(actor, blockerA.runId);

      const picked = await waiting.launchedRun();
      const pickedExec = await fixture.runExecution(picked.runId);
      trackForCleanup(picked.runId, pickedExec.sandboxHeaders);

      const pickedRun = await fixture.api.readThreadRunOutcome(
        actor,
        first.threadId,
        picked.runId,
      );
      expect(pickedRun.status).toBe("running");
      expect(pickedExec.execution.nativeContinuation.sessionId).toBe(
        `bdd-cli-${first.runId}`,
      );
    },
  );

  it(
    "chat-events-session-continuity-002 resumes Claude Code with the current model selection",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      await fixture.api.updateUserModelPreference(actor, "claude-opus-5-5");

      const first = await fixture.sendChatRun(actor, {
        prompt: "First opus prompt",
        model: "claude-opus-5-5",
      });
      const firstExec = await fixture.runExecution(first.runId);
      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders);
      await flushWaitUntilForTest();

      await fixture.chat.updateThreadModelSelection(
        actor,
        first.threadId,
        null,
      );
      await fixture.chat.updateThreadModelSelection(
        actor,
        first.threadId,
        "claude-sonnet-5-5",
      );

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Follow up on sonnet",
      });
      const secondExec = await fixture.runExecution(second.runId);
      trackForCleanup(second.runId, secondExec.sandboxHeaders);

      expect(secondExec.execution.nativeContinuation.sessionId).toBe(
        `bdd-cli-${first.runId}`,
      );
      expect(secondExec.execution.nativeContinuation.generationRunId).toBe(
        first.runId,
      );
      expect(secondExec.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_PROMPT_SNIPPET,
      );
      expect(executionEnvironment(secondExec.execution).ANTHROPIC_MODEL).toBe(
        "claude-sonnet-5-5",
      );
    },
  );

  it(
    "chat-events-session-continuity-001 reuses Codex sessions across account switches with the newly captured account",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledChatActor();
      const accountA = await fixture.connectSubscriptionPiModel(actor, {
        accountId: "chat-codex-account-a",
        refreshToken: "rt_codex_account_a_high_entropy",
      });
      const accountB = await fixture.connectSubscriptionPiModel(actor, {
        accountId: "chat-codex-account-b",
        refreshToken: "rt_codex_account_b_high_entropy",
      });
      await fixture.authDeviceSupport.activatePersonalModelProviderAccount(
        actor,
        accountA.accountSourceId,
      );
      await fixture.api.updateUserModelPreference(actor, "gpt-6-astra");

      const first = await fixture.sendChatRun(actor, {
        prompt: "First Codex turn",
        model: "gpt-6-astra",
      });
      const firstExec = await fixture.runExecution(first.runId);
      const firstDone = trackForCleanup(
        first.runId,
        firstExec.sandboxHeaders,
        "codex",
      );

      await fixture.authDeviceSupport.activatePersonalModelProviderAccount(
        actor,
        accountB.accountSourceId,
      );

      const firstAuthHeaders = await resolveCodexFirewallAuth(
        actor,
        firstExec.execution,
      );
      expect(
        firstExec.execution.secretConnectorMetadataMap?.CHATGPT_ACCESS_TOKEN,
      ).toMatchObject({
        sourceId: accountA.accountSourceId,
      });
      expect(firstAuthHeaders["ChatGPT-Account-ID"]).toBe(
        "chat-codex-account-a",
      );

      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders, {
        cliAgentType: "codex",
      });
      firstDone();
      await flushWaitUntilForTest();

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Second Codex turn",
      });
      const secondExec = await fixture.runExecution(second.runId);
      const secondDone = trackForCleanup(
        second.runId,
        secondExec.sandboxHeaders,
        "codex",
      );

      expect(secondExec.execution.nativeContinuation.sessionId).toBe(
        `bdd-cli-${first.runId}`,
      );
      expect(
        secondExec.execution.secretConnectorMetadataMap?.CHATGPT_ACCESS_TOKEN,
      ).toMatchObject({
        sourceId: accountB.accountSourceId,
      });
      const secondAuthHeaders = await resolveCodexFirewallAuth(
        actor,
        secondExec.execution,
      );
      expect(secondAuthHeaders["ChatGPT-Account-ID"]).toBe(
        "chat-codex-account-b",
      );
      expect(secondAuthHeaders.Authorization).not.toBe(
        firstAuthHeaders.Authorization,
      );

      await fixture.completeChatRunOk(second.runId, secondExec.sandboxHeaders, {
        cliAgentType: "codex",
      });
      secondDone();
      await flushWaitUntilForTest();

      const third = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Third Codex turn",
      });
      const thirdExec = await fixture.runExecution(third.runId);
      trackForCleanup(third.runId, thirdExec.sandboxHeaders, "codex");

      expect(thirdExec.execution.nativeContinuation.sessionId).toBe(
        `bdd-cli-${second.runId}`,
      );
      expect(
        thirdExec.execution.secretConnectorMetadataMap?.CHATGPT_ACCESS_TOKEN,
      ).toMatchObject({
        sourceId: accountB.accountSourceId,
      });
    },
  );

  it(
    "chat-events-session-continuity-003 recovers Chat context across subscription and Auto Framework switches",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledChatActor();
      await fixture.configureSubscriptionPiModel(actor, {}, "gpt-6-luna");

      const first = await fixture.sendChatRun(actor, {
        prompt: "Start on the Codex subscription",
        model: "gpt-6-luna",
      });
      const firstExec = await fixture.runExecution(first.runId);
      expect(firstExec.execution.cliAgentType).toBe("codex");
      expect(executionEnvironment(firstExec.execution).OPENAI_MODEL).toBe(
        "gpt-6-luna",
      );
      expect(firstExec.execution.nativeContinuation).toStrictEqual({
        sessionId: null,
        generationRunId: null,
        recoveryPrompt: null,
      });

      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders, {
        cliAgentType: "codex",
      });
      await flushWaitUntilForTest();

      await fixture.chat.updateThreadModelSelection(
        actor,
        first.threadId,
        null,
      );
      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Continue on Auto",
      });
      const secondExec = await fixture.runExecution(second.runId);
      expect(secondExec.execution.cliAgentType).toBe("pi");
      expect(secondExec.execution.piModelConfig).toMatchObject({
        provider: "openrouter",
      });
      expect(secondExec.execution.piSessionId).toBe(first.threadId);
      expect(secondExec.execution.nativeContinuation.sessionId).toBeNull();
      expect(
        secondExec.execution.nativeContinuation.generationRunId,
      ).toBeNull();
      expect(secondExec.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_PROMPT_SNIPPET,
      );

      await fixture.completeChatRunOk(second.runId, secondExec.sandboxHeaders, {
        cliAgentType: "pi",
        cliAgentSessionId: first.threadId,
      });
      await flushWaitUntilForTest();

      const third = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Back to the Codex subscription",
        model: "gpt-6-luna",
      });
      const thirdExec = await fixture.runExecution(third.runId);
      trackForCleanup(third.runId, thirdExec.sandboxHeaders, "codex");

      expect(thirdExec.execution.cliAgentType).toBe("codex");
      expect(thirdExec.execution.nativeContinuation.sessionId).toBeNull();
      expect(thirdExec.execution.nativeContinuation.generationRunId).toBeNull();
      expect(thirdExec.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_PROMPT_SNIPPET,
      );
    },
  );

  it(
    "chat-events-session-continuity-009 captures claude-code initialization during cancellation recovery before releasing the slot",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      const first = await fixture.sendChatRun(actor, {
        prompt: "Start cancellable run",
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);
      const initSessionId = `init-session-${randomUUID().slice(0, 8)}`;

      await fixture.api.requestCancelRun(actor, first.runId, [200]);
      await webhooks.requestAgentEvents(
        {
          runId: first.runId,
          events: [
            {
              type: "system",
              subtype: "init",
              session_id: initSessionId,
              sequenceNumber: 1,
            },
          ],
        },
        firstExec.sandboxHeaders,
        [200],
      );
      await fixture.failChatRun(
        first.runId,
        firstExec.sandboxHeaders,
        "Run cancelled",
      );
      await fixture.waitForRunStatus(actor, first.runId, "cancelled");

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Resume after cancelled init",
      });
      const secondExec = await fixture.runExecution(second.runId);
      trackForCleanup(second.runId, secondExec.sandboxHeaders);

      expect(secondExec.execution.nativeContinuation.sessionId).toBe(
        initSessionId,
      );
      expect(secondExec.execution.nativeContinuation.generationRunId).toBe(
        first.runId,
      );
    },
  );

  it(
    "chat-events-session-continuity-022 accepts changed native session identities and resumes the completion's session",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      const first = await fixture.sendChatRun(actor, {
        prompt: "Runner reports more than one native session",
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);
      const suffix = randomUUID().slice(0, 8);

      for (const [sequenceNumber, sessionId] of [
        `init-a-${suffix}`,
        `init-b-${suffix}`,
      ].entries()) {
        await webhooks.requestAgentEvents(
          {
            runId: first.runId,
            events: [
              {
                type: "system",
                subtype: "init",
                session_id: sessionId,
                sequenceNumber,
              },
            ],
          },
          firstExec.sandboxHeaders,
          [200],
        );
      }
      const completedSessionId = `completed-${suffix}`;
      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders, {
        cliAgentSessionId: completedSessionId,
      });
      await flushWaitUntilForTest();
      expect(
        (
          await fixture.api.readThreadRunOutcome(
            actor,
            first.threadId,
            first.runId,
          )
        ).status,
      ).toBe("completed");

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Resume after the identity change",
      });
      const secondExec = await fixture.runExecution(second.runId);
      trackForCleanup(second.runId, secondExec.sandboxHeaders);

      expect(secondExec.execution.nativeContinuation.sessionId).toBe(
        completedSessionId,
      );
      expect(secondExec.execution.nativeContinuation.generationRunId).toBe(
        first.runId,
      );
    },
  );

  it(
    "chat-events-session-continuity-014 uses the previous Run's resource and recovers native context across claude-fable-5-1 -> gpt-6-astra -> claude-fable-5-1",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor, runnerGroup } = await fixture.entitledNativeChatActor();
      await fixture.connectSubscriptionPiModel(actor, {
        accountId: "codex-cross-framework-account",
      });
      await fixture.api.updateUserModelPreference(actor, "claude-fable-5-1");

      const firstPrompt = "First prompt on claude-fable-5-1";
      const secondPrompt = "Second prompt on gpt-6-astra";
      const first = await fixture.sendChatRun(actor, {
        prompt: firstPrompt,
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);
      const firstDispatch = runsApi.dispatchedRun(first.runId);
      expect(firstExec.execution.cliAgentType).toBe("claude-code");
      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders, {
        cliAgentType: "claude-code",
      });
      await flushWaitUntilForTest();

      await runsApi.requestHeartbeatRunner(true, [200], {
        runnerId: firstDispatch.runnerId,
        runnerHostname: `runner-${firstDispatch.runnerId}.okou.app`,
        group: runnerGroup,
        snapshotGeneration: firstDispatch.heartbeatGeneration,
        snapshotSequence: 2,
        maxConcurrent: 0,
        mode: "draining",
        ingressServiceActive: true,
      });

      const secondRunner = await runsApi.registerDirectRunner(runnerGroup, {
        maxConcurrent: 1,
      });

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: secondPrompt,
        model: "gpt-6-astra",
      });
      const secondExec = await fixture.runExecution(second.runId);
      const secondDispatch = runsApi.dispatchedRun(second.runId);
      expect(secondDispatch.runnerId).toBe(secondRunner.runnerId);
      expect(secondExec.execution.cliAgentType).toBe("codex");
      expect(executionEnvironment(secondExec.execution).OPENAI_MODEL).toBe(
        "gpt-6-astra",
      );
      expect(secondExec.execution.nativeContinuation.sessionId).toBeNull();
      expect(secondExec.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_PROMPT_SNIPPET,
      );
      await fixture.completeChatRunOk(second.runId, secondExec.sandboxHeaders, {
        cliAgentType: "codex",
      });
      await flushWaitUntilForTest();

      const reuseKey = `thread:${first.threadId}`;
      const completedAt = nowDate().toISOString();
      await Promise.all([
        runsApi.requestHeartbeatRunner(true, [200], {
          runnerId: firstDispatch.runnerId,
          runnerHostname: `runner-${firstDispatch.runnerId}.okou.app`,
          group: runnerGroup,
          snapshotGeneration: firstDispatch.heartbeatGeneration,
          snapshotSequence: 3,
          maxConcurrent: 2,
          mode: "running",
          ingressServiceActive: true,
          heldSandboxStates: [
            {
              reuseKey,
              lastCompletedAt: completedAt,
              reusableSandbox: {
                profile: "vm0/default",
                sourceRunId: first.runId,
              },
            },
          ],
        }),
        runsApi.requestHeartbeatRunner(true, [200], {
          runnerId: secondRunner.runnerId,
          runnerHostname: `runner-${secondRunner.runnerId}.okou.app`,
          group: runnerGroup,
          snapshotGeneration: secondRunner.heartbeatGeneration,
          snapshotSequence: 2,
          maxConcurrent: 1,
          mode: "running",
          ingressServiceActive: true,
          heldSandboxStates: [
            {
              reuseKey,
              lastCompletedAt: completedAt,
              reusableSandbox: {
                profile: "vm0/default",
                sourceRunId: second.runId,
              },
            },
          ],
        }),
      ]);

      const third = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Third prompt back on claude-fable-5-1",
        model: "claude-fable-5-1",
      });
      const thirdExec = await fixture.runExecution(third.runId);
      const thirdDispatch = runsApi.dispatchedRun(third.runId);
      trackForCleanup(third.runId, thirdExec.sandboxHeaders, "claude-code");

      expect(thirdDispatch.runnerId).toBe(secondRunner.runnerId);
      expect(thirdExec.execution.reuseKey).toBe(reuseKey);
      expect(thirdExec.execution.cliAgentType).toBe("claude-code");
      expect(thirdExec.execution.nativeContinuation.sessionId).toBeNull();
      expect(thirdExec.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_PROMPT_SNIPPET,
      );

      const listed = await fixture.chat.listThreadEvents(actor, first.threadId);
      const promptTexts = userMessages(listed.events).map((event) => {
        return chatEventDisplayText(event);
      });
      expect(promptTexts).toContain(firstPrompt);
      expect(promptTexts).toContain(secondPrompt);
    },
  );

  it(
    "chat-events-session-continuity-016 requires Chat recovery after a Framework switch",
    { timeout: TEST_WITH_FOUR_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      await fixture.connectSubscriptionPiModel(actor, {
        accountId: "codex-framework-switch",
      });

      const first = await fixture.sendChatRun(actor, {
        prompt: "Run on Claude first",
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);
      await webhooks.requestAgentEvents(
        {
          runId: first.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: {
                content: [{ type: "text", text: "Step one narration." }],
              },
            },
            {
              type: "assistant",
              sequenceNumber: 2,
              message: {
                content: [{ type: "text", text: "Step two narration." }],
              },
            },
            {
              type: "result",
              sequenceNumber: 3,
              result: "Final Claude answer.",
            },
          ],
        },
        firstExec.sandboxHeaders,
        [200],
      );
      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders, {
        lastEventSequence: 3,
      });
      await flushWaitUntilForTest();

      await fixture.chat.updateThreadModelSelection(
        actor,
        first.threadId,
        "gpt-6-astra",
      );

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Switch to Codex now",
      });
      const secondExec = await fixture.runExecution(second.runId);
      trackForCleanup(second.runId, secondExec.sandboxHeaders, "codex");

      expect(secondExec.execution.nativeContinuation.sessionId).toBeNull();
      expect(
        secondExec.execution.nativeContinuation.generationRunId,
      ).toBeNull();
      expect(secondExec.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_PROMPT_SNIPPET,
      );
      expect(secondExec.execution.platformEnvironment.OKOU_CHAT_THREAD_ID).toBe(
        first.threadId,
      );
    },
  );

  it(
    "chat-events-session-continuity-017 recovers durable Chat after an executed attempt was failed before initialization",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      const firstPrompt = "Analyze the Q4 outage report";
      const first = await fixture.sendChatRun(actor, {
        prompt: firstPrompt,
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);
      expect(firstExec.execution.nativeContinuation).toStrictEqual({
        sessionId: null,
        generationRunId: null,
        recoveryPrompt: null,
      });

      await fixture.failChatRun(
        first.runId,
        firstExec.sandboxHeaders,
        "Sandbox crashed before init",
      );
      await fixture.waitForRunStatus(actor, first.runId, "failed");

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "retry with the same model",
        model: "claude-fable-5-1",
      });
      const secondExec = await fixture.runExecution(second.runId);
      trackForCleanup(second.runId, secondExec.sandboxHeaders);

      expect(secondExec.execution.prompt).toContain(
        "# Incomplete Rounds Context",
      );
      expect(secondExec.execution.prompt).toContain(`User: ${firstPrompt}`);
      expect(secondExec.execution.appendSystemPrompt).toBe(
        firstExec.execution.appendSystemPrompt,
      );
      expect(secondExec.execution.cliAgentType).toBe(
        firstExec.execution.cliAgentType,
      );
      expect(secondExec.execution.nativeContinuation.sessionId).toBeNull();
      expect(
        secondExec.execution.nativeContinuation.generationRunId,
      ).toBeNull();
      expect(secondExec.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_PROMPT_SNIPPET,
      );
    },
  );

  it(
    "chat-events-session-continuity-019 keeps durable Chat and native identity independent of a history archive",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      const first = await fixture.sendChatRun(actor, {
        prompt: "First archival test prompt",
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);

      for (const invalidSessionId of ["../foreign-session", "a".repeat(256)]) {
        await webhooks.requestAgentCompleteUnchecked(
          {
            runId: first.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: invalidSessionId,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
          firstExec.sandboxHeaders,
          [400],
        );
        const stillRunning = await fixture.api.readThreadRunOutcome(
          actor,
          first.threadId,
          first.runId,
        );
        expect(stillRunning.status).toBe("running");
      }

      await webhooks.requestAgentEvents(
        {
          runId: first.runId,
          events: [
            {
              type: "assistant",
              sequenceNumber: 1,
              message: { content: [{ type: "text", text: "Answer ready." }] },
            },
            { type: "result", sequenceNumber: 2, result: "Answer ready." },
          ],
        },
        firstExec.sandboxHeaders,
        [200],
      );
      const validSessionId = `discarded-cli-${first.runId}`;
      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders, {
        cliAgentSessionId: validSessionId,
        lastEventSequence: 2,
      });
      await fixture.waitForRunStatus(actor, first.runId, "completed");

      const followUpPrompt = "Follow-up prompt text";
      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: followUpPrompt,
      });
      const secondExec = await fixture.runExecution(second.runId);

      expect(secondExec.execution.prompt).toBe(followUpPrompt);
      expect(secondExec.execution.nativeContinuation.sessionId).toBe(
        validSessionId,
      );
      expect(secondExec.execution.nativeContinuation.generationRunId).toBe(
        first.runId,
      );

      await fixture.completeChatRunOk(second.runId, secondExec.sandboxHeaders);
      await fixture.waitForRunStatus(actor, second.runId, "completed");
    },
  );

  it(
    "chat-events-session-continuity-020 resumes a sticky model through personal credential replacement and reconnect",
    { timeout: TEST_WITH_EXTENDED_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      const claudePlaceholder = modelProviderSecretPlaceholder(
        "claude-code-oauth-token",
        "CLAUDE_CODE_OAUTH_TOKEN",
      );

      const first = await fixture.sendChatRun(actor, {
        prompt: "Turn 1 on sticky fable",
        model: "claude-fable-5-1",
      });
      const firstExec = await fixture.runExecution(first.runId);
      await fixture.completeChatRunOk(first.runId, firstExec.sandboxHeaders);
      await flushWaitUntilForTest();
      await fixture.expectThreadCreatedModelEvent(
        actor,
        first.threadId,
        "claude-fable-5-1",
      );

      await fixture.api.createPersonalModelProvider(actor, {
        type: "claude-code-oauth-token",
        secret: "bdd-replaced-personal-claude-token",
      });

      const second = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Turn 2 after token replace",
      });
      const secondExec = await fixture.runExecution(second.runId);
      expect(
        executionEnvironment(secondExec.execution).CLAUDE_CODE_OAUTH_TOKEN,
      ).toBe(claudePlaceholder);
      expect(executionEnvironment(secondExec.execution).ANTHROPIC_MODEL).toBe(
        "claude-fable-5-1",
      );
      expect(secondExec.execution.nativeContinuation.sessionId).toBe(
        `bdd-cli-${first.runId}`,
      );
      await fixture.completeChatRunOk(second.runId, secondExec.sandboxHeaders);
      await flushWaitUntilForTest();

      await fixture.authDeviceSupport.deletePersonalModelProvider(
        actor,
        "claude-code-oauth-token",
        [204],
      );
      await fixture.api.ensurePersonalSubscriptionModel(actor, {
        model: "claude-fable-5-1",
      });

      const third = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Turn 3 after reconnect",
      });
      const thirdExec = await fixture.runExecution(third.runId);
      expect(
        executionEnvironment(thirdExec.execution).CLAUDE_CODE_OAUTH_TOKEN,
      ).toBe(claudePlaceholder);
      expect(thirdExec.execution.cliAgentType).toBe("claude-code");
      expect(thirdExec.execution.nativeContinuation.sessionId).toBe(
        `bdd-cli-${second.runId}`,
      );
      await fixture.completeChatRunOk(third.runId, thirdExec.sandboxHeaders);
      await flushWaitUntilForTest();

      const fourth = await fixture.sendChatRun(actor, {
        threadId: first.threadId,
        prompt: "Turn 4 continuing after reconnect",
      });
      const fourthExec = await fixture.runExecution(fourth.runId);
      expect(fourthExec.execution.nativeContinuation.sessionId).toBe(
        `bdd-cli-${third.runId}`,
      );
      await fixture.completeChatRunOk(fourth.runId, fourthExec.sandboxHeaders);
      await flushWaitUntilForTest();

      for (const runId of [
        first.runId,
        second.runId,
        third.runId,
        fourth.runId,
      ]) {
        const detail = await fixture.api.readThreadRunOutcome(
          actor,
          first.threadId,
          runId,
        );
        expect(detail.status).toBe("completed");
      }
      await fixture.expectNoThreadModelUpdateEvent(
        actor,
        first.threadId,
        "claude-fable-5-1",
      );
    },
  );

  it(
    "chat-events-session-continuity-021 rejects an explicit disconnected personal model instead of capturing Auto",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const { actor } = await fixture.entitledNativeChatActor();
      const sent = await fixture.chat.requestSendEvent(
        actor,
        {
          prompt: "Try disconnected Luna",
          model: "gpt-6-luna",
        },
        [201],
      );
      if (sent.status !== 201) {
        throw new Error("Expected 201 accepted send");
      }
      await flushWaitUntilForTest();

      const events = await fixture.chat.listThreadEvents(
        actor,
        sent.body.threadId,
      );
      expect(
        events.events.some((event) => {
          return event.eventType === "input.rejected";
        }),
      ).toBeTruthy();
      expect(
        events.events.some((event) => {
          return event.runId !== undefined;
        }),
      ).toBeFalsy();

      const meta = await fixture.chat.readThreadMetadata(
        actor,
        sent.body.threadId,
      );
      expect(meta.selectedModel).toBe("gpt-6-luna");
    },
  );
});
