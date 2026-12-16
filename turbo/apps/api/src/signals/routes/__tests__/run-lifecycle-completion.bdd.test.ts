import { randomUUID } from "node:crypto";
import { GetObjectCommand, HeadObjectCommand } from "@aws-sdk/client-s3";
import { chatThreadEventsContract } from "@okouai/api-contracts/contracts/chat-threads";
import {
  cliAuthApproveContract,
  cliAuthDeviceContract,
  cliAuthTokenContract,
} from "@okouai/api-contracts/contracts/cli-auth";
import { CHAT_RUN_TRANSIENT_ERROR_MESSAGE } from "@okouai/api-contracts/contracts/errors";
import { runnerRealtimeTokenContract } from "@okouai/api-contracts/contracts/realtime";
import { runnersRunStartupContract } from "@okouai/api-contracts/contracts/runner-startup";
import type { runStorageOutputSchema } from "@okouai/api-contracts/contracts/runs";
import {
  webhookEventsContract,
  webhookHeartbeatContract,
  webhookStoragesCommitContract,
  webhookStoragesPrepareContract,
  webhookTelemetryContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";
import type { infer as zInfer } from "zod";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { now, nowDate } from "../../../lib/time";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { joinAll } from "../../utils";
import { chatThreadRoutes } from "../chat-threads";
import { cliAuthRoutes } from "../cli-auth";
import { runnersRoutes } from "../runners";
import { runnersStartupRoutes } from "../runners-startup";
import { webhooksAgentEventsRoutes } from "../webhooks-agent-events";
import { webhooksAgentHealthUsageTelemetryRoutes } from "../webhooks-agent-health-usage-telemetry";
import { webhooksAgentStorageRoutes } from "../webhooks-agent-storage";
import { storageTextFile } from "./helpers/api-bdd-storage-files";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { memoryArchive } from "./helpers/public-runner-memory";
import { createRunCompletionFixture } from "./helpers/run-completion-fixture";
const RECOVERY_HISTORY_COMMAND =
  "okou chat messages --output-dir /tmp/okou-chat-history";

const context = testContext();
const {
  SESSION_HEADERS,
  CLAUDE_MODEL,
  bdd,
  runnersHeartbeatApi,
  runsCancelApi,
  webhooksAgentCompleteApi,
  captureRunContextIngest,
  officialRunnerHeaders,
  sandboxHeaders,
  signIn,
  initRuntimeMocks,
  heartbeatPayload,
  provisionOrg,
  setupNativeRunMember,
} = createRunCompletionFixture(context);
const chatThreadEventsApi = setupApp({
  context,
  routes: chatThreadRoutes,
})(chatThreadEventsContract);
const cliAuthDeviceApi = setupApp({
  context,
  routes: cliAuthRoutes,
})(cliAuthDeviceContract);
const cliAuthApproveApi = setupApp({
  context,
  routes: cliAuthRoutes,
})(cliAuthApproveContract);
const cliAuthTokenApi = setupApp({
  context,
  routes: cliAuthRoutes,
})(cliAuthTokenContract);
const runnerRealtimeTokenApi = setupApp({
  context,
  routes: runnersRoutes,
})(runnerRealtimeTokenContract);
const runnersStartupApi = setupApp({
  context,
  routes: runnersStartupRoutes,
})(runnersRunStartupContract);
const webhooksAgentEventsApi = setupApp({
  context,
  routes: webhooksAgentEventsRoutes,
})(webhookEventsContract);
const webhooksAgentHeartbeatApi = setupApp({
  context,
  routes: webhooksAgentHealthUsageTelemetryRoutes,
})(webhookHeartbeatContract);
const webhooksAgentTelemetryApi = setupApp({
  context,
  routes: webhooksAgentHealthUsageTelemetryRoutes,
})(webhookTelemetryContract);
const webhooksAgentStoragePrepareApi = setupApp({
  context,
  routes: webhooksAgentStorageRoutes,
})(webhookStoragesPrepareContract);
const webhooksAgentStorageCommitApi = setupApp({
  context,
  routes: webhooksAgentStorageRoutes,
})(webhookStoragesCommitContract);

function memoryCompletion(
  runId: string,
  storageOutputs: zInfer<typeof runStorageOutputSchema>[],
) {
  return {
    runId,
    exitCode: 0,
    completion: {
      cliAgentType: "claude-code",
      cliAgentSessionId: `snapshot-session-${runId}`,
      cliAgentSessionHistoryDisposition: "native_only" as const,
      storageOutputs,
    },
  };
}

function installInMemoryStorageObjects(): Map<string, Buffer> {
  const objects = new Map<string, Buffer>();
  context.mocks.s3.send.mockImplementation((command: unknown) => {
    if (
      command instanceof GetObjectCommand ||
      command instanceof HeadObjectCommand
    ) {
      const key = command.input.Key;
      const bytes = key ? objects.get(key) : undefined;
      if (!bytes) {
        return Promise.reject(
          Object.assign(new Error("Missing storage object"), {
            name: "NotFound",
            $metadata: { httpStatusCode: 404 },
          }),
        );
      }
      return Promise.resolve({
        ContentLength: bytes.length,
        Body: {
          async *[Symbol.asyncIterator]() {
            yield bytes;
          },
        },
      });
    }
    return Promise.resolve({});
  });
  return objects;
}

describe("RUN-03: run lifecycle completion, cancellation, and runner authentication", () => {
  it(
    "run-lifecycle-completion.bdd-006 delivers chat run callbacks through cancellation side effects",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();

      const first = await setup.launchChatRun({
        prompt: "First cancellable turn",
        model: CLAUDE_MODEL,
      });
      await setup.cancelRun(first.runId);
      await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            exitCode: 137,
            error: "Cancelled by user",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      first.trackedEntry.done = true;

      const second = await setup.launchChatRun({
        prompt: "Second cancellable turn",
        threadId: first.threadId,
        model: CLAUDE_MODEL,
      });
      await setup.cancelRun(second.runId);
      await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(second.execution.sandboxToken),
          body: {
            runId: second.runId,
            exitCode: 137,
            error: "Cancelled by user",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      second.trackedEntry.done = true;

      const third = await setup.launchChatRun({
        prompt: "Third cancellable turn without sandbox completion",
        threadId: first.threadId,
        model: CLAUDE_MODEL,
      });
      await setup.cancelRun(third.runId);

      const [firstRun, secondRun, thirdRun, projectedEvents] =
        await Promise.all([
          setup.readRunOutcome(first.threadId, first.runId),
          setup.readRunOutcome(first.threadId, second.runId),
          setup.readRunOutcome(first.threadId, third.runId),
          (async () => {
            signIn(setup.actor);
            return await readProjectedChatEvents(context, {
              threadId: first.threadId,
              headers: SESSION_HEADERS,
            });
          })(),
        ]);

      expect(firstRun.status).toBe("cancelled");
      expect(secondRun.status).toBe("cancelled");
      expect(thirdRun.status).toBe("cancelled");

      const cancelledEvents = projectedEvents.filter((event) => {
        return event.eventType === "run.cancelled";
      });
      expect(cancelledEvents).toHaveLength(3);
      for (const runId of [first.runId, second.runId, third.runId]) {
        const match = cancelledEvents.find((event) => {
          return event.runId === runId;
        });
        expect(match?.runLifecycleEvent).toBe("cancelled");
      }
      const thirdEvent = cancelledEvents.find((event) => {
        return event.runId === third.runId;
      });
      expect(thirdEvent?.content).toBe("Run cancelled");
    },
  );

  it(
    "run-lifecycle-completion.bdd-007 (1/3) rejects heartbeats after clean exit completion",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();

      const completedRun = await setup.launchChatRun({
        prompt: "Run that completes cleanly",
        model: CLAUDE_MODEL,
      });
      await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(completedRun.execution.sandboxToken),
          body: {
            runId: completedRun.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: `session-${completedRun.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      completedRun.trackedEntry.done = true;

      const heartbeat = await accept(
        webhooksAgentHeartbeatApi.send({
          headers: sandboxHeaders(completedRun.execution.sandboxToken),
          body: { runId: completedRun.runId },
        }),
        [404],
      );
      expect(heartbeat.status).toBe(404);
    },
  );

  it(
    "run-lifecycle-completion.bdd-007 (2/3) rejects heartbeats after non-zero exit failure",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();

      const failedRun = await setup.launchChatRun({
        prompt: "Run that exits non-zero",
        model: CLAUDE_MODEL,
      });
      await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(failedRun.execution.sandboxToken),
          body: {
            runId: failedRun.runId,
            exitCode: 1,
            error: "Command exited with status 1",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      failedRun.trackedEntry.done = true;

      const heartbeat = await accept(
        webhooksAgentHeartbeatApi.send({
          headers: sandboxHeaders(failedRun.execution.sandboxToken),
          body: { runId: failedRun.runId },
        }),
        [404],
      );
      expect(heartbeat.status).toBe(404);
    },
  );

  it(
    "run-lifecycle-completion.bdd-007 (3/3) rejects heartbeats after member cancellation",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();

      const cancelledRun = await setup.launchChatRun({
        prompt: "Run cancelled by member",
        model: CLAUDE_MODEL,
      });
      await setup.cancelRun(cancelledRun.runId);

      const heartbeat = await accept(
        webhooksAgentHeartbeatApi.send({
          headers: sandboxHeaders(cancelledRun.execution.sandboxToken),
          body: { runId: cancelledRun.runId },
        }),
        [404],
      );
      expect(heartbeat.status).toBe(404);
    },
  );

  it(
    "run-lifecycle-completion.bdd-032 settles native recovery outputs after a failed Runner fallback without binding them",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const first = await setup.launchChatRun({
        prompt: "Initial turn that fails before reporting outputs",
        model: CLAUDE_MODEL,
      });

      const initialFailure = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            exitCode: 1,
            error: "Runner fallback failure",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(initialFailure.body).toStrictEqual({
        success: true,
        status: "failed",
      });
      first.trackedEntry.done = true;

      const recoveredSessionId = `recovered-${first.runId}`;
      const recoveryBody = {
        runId: first.runId,
        exitCode: 1,
        completion: {
          cliAgentType: "claude-code" as const,
          cliAgentSessionId: recoveredSessionId,
          cliAgentSessionHistoryDisposition: "native_only" as const,
        },
      };

      const recovery = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: recoveryBody,
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(recovery.body).toStrictEqual({ success: true, status: "failed" });

      const afterRecovery = await setup.readRunOutcome(
        first.threadId,
        first.runId,
      );
      expect(afterRecovery.status).toBe("failed");

      const replay = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: recoveryBody,
        }),
        [200],
      );
      expect(replay.body).toStrictEqual({ success: true, status: "failed" });

      const conflict = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            ...recoveryBody,
            completion: {
              ...recoveryBody.completion,
              cliAgentSessionId: `conflicting-${first.runId}`,
            },
          },
        }),
        [200],
      );
      expect(conflict.body).toStrictEqual({ success: true, status: "failed" });

      const continued = await setup.launchChatRun({
        prompt: "Continue after failed fallback",
        threadId: first.threadId,
        model: CLAUDE_MODEL,
      });
      expect(continued.execution.nativeContinuation.sessionId).toBeNull();
      expect(continued.execution.nativeContinuation.generationRunId).toBeNull();
      expect(continued.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_HISTORY_COMMAND,
      );
    },
  );

  it(
    "run-lifecycle-completion.bdd-033 binds native recovery outputs after a cancelled Runner fallback and settles later outputs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const first = await setup.launchChatRun({
        prompt: "Initial turn cancelled before recovery outputs",
        model: CLAUDE_MODEL,
      });
      await setup.cancelRun(first.runId);

      const recoveredSessionId = `recovered-cancel-${first.runId}`;
      const recoveryBody = {
        runId: first.runId,
        exitCode: 137,
        completion: {
          cliAgentType: "claude-code" as const,
          cliAgentSessionId: recoveredSessionId,
          cliAgentSessionHistoryDisposition: "native_only" as const,
        },
      };

      const recovery = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: recoveryBody,
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(recovery.body).toStrictEqual({ success: true, status: "failed" });
      first.trackedEntry.done = true;

      const afterRecovery = await setup.readRunOutcome(
        first.threadId,
        first.runId,
      );
      expect(afterRecovery.status).toBe("cancelled");

      const replay = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: recoveryBody,
        }),
        [200],
      );
      expect(replay.body).toStrictEqual({ success: true, status: "failed" });

      const conflict = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            ...recoveryBody,
            completion: {
              ...recoveryBody.completion,
              cliAgentSessionId: `conflicting-cancel-${first.runId}`,
            },
          },
        }),
        [200],
      );
      expect(conflict.body).toStrictEqual({ success: true, status: "failed" });

      const continued = await setup.launchChatRun({
        prompt: "Continue after cancelled recovery",
        threadId: first.threadId,
        model: CLAUDE_MODEL,
      });
      expect(continued.execution.nativeContinuation.sessionId).toBe(
        recoveredSessionId,
      );
      expect(continued.execution.nativeContinuation.generationRunId).toBe(
        first.runId,
      );
    },
  );

  it(
    "run-lifecycle-completion.bdd-038 preserves initialized native binding through timeout and late recovery outputs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const ingest = captureRunContextIngest();
      const first = await setup.launchChatRun({
        prompt: "Initialized run that later times out",
        model: CLAUDE_MODEL,
      });

      const cliSessionId = `init-session-${first.runId}`;
      await accept(
        webhooksAgentEventsApi.send({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            events: [
              {
                type: "system",
                subtype: "init",
                session_id: cliSessionId,
                sequenceNumber: 0,
              },
            ],
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();

      const timedOut = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            exitCode: 124,
            error: "runner job timed out",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(timedOut.body).toStrictEqual({ success: true, status: "failed" });
      first.trackedEntry.done = true;

      const failedRun = await setup.readRunOutcome(first.threadId, first.runId);
      expect(failedRun.status).toBe("failed");
      expect(failedRun.failureReason).toBe("unknown");

      const lateRecovery = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            exitCode: 124,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: cliSessionId,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      await expect(ingest.completions(first.runId)).resolves.toMatchObject([
        {
          status: "failed",
          orgId: setup.actor.orgId,
          chatThreadId: first.threadId,
          failureReason: "unknown",
          framework: "claude-code",
          triggerSource: "web",
          runnerHostname: setup.registeredRunner.hostname,
          runnerId: setup.registeredRunner.runnerId,
          runnerHeartbeatGeneration: setup.registeredRunner.heartbeatGeneration,
          sandboxStartupPath: null,
          startedAt: expect.any(String),
        },
      ]);
      expect(lateRecovery.body).toStrictEqual({
        success: true,
        status: "failed",
      });

      const continued = await setup.launchChatRun({
        prompt: "Continue initialized timed-out conversation",
        threadId: first.threadId,
        model: CLAUDE_MODEL,
      });
      expect(continued.execution.nativeContinuation.sessionId).toBe(
        cliSessionId,
      );
      expect(continued.execution.nativeContinuation.generationRunId).toBe(
        first.runId,
      );
    },
  );

  it(
    "run-lifecycle-completion.bdd-039 preserves uninitialized native binding through timeout and late recovery outputs",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const first = await setup.launchChatRun({
        prompt: "Uninitialized run that later times out",
        model: CLAUDE_MODEL,
      });

      const timedOut = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            exitCode: 124,
            error: "runner job timed out",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(timedOut.body).toStrictEqual({ success: true, status: "failed" });
      first.trackedEntry.done = true;

      const failedRun = await setup.readRunOutcome(first.threadId, first.runId);
      expect(failedRun.status).toBe("failed");
      expect(failedRun.failureReason).toBe("unknown");

      const lateSessionId = `late-uninit-${first.runId}`;
      const lateRecovery = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            exitCode: 124,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: lateSessionId,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      expect(lateRecovery.body).toStrictEqual({
        success: true,
        status: "failed",
      });

      const conflictingSession = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(first.execution.sandboxToken),
          body: {
            runId: first.runId,
            exitCode: 124,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: `conflicting-uninit-${first.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
        }),
        [200],
      );
      expect(conflictingSession.body).toStrictEqual({
        success: true,
        status: "failed",
      });

      const continued = await setup.launchChatRun({
        prompt: "Continue uninitialized timed-out conversation",
        threadId: first.threadId,
        model: CLAUDE_MODEL,
      });
      expect(continued.execution.nativeContinuation.sessionId).toBeNull();
      expect(continued.execution.nativeContinuation.generationRunId).toBeNull();
      expect(continued.execution.nativeContinuation.recoveryPrompt).toContain(
        RECOVERY_HISTORY_COMMAND,
      );
    },
  );

  it(
    "run-lifecycle-completion.bdd-001 cancels a running Run despite an Axiom rejection and treats repeat cancellation as settled",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const ingest = captureRunContextIngest({ rejectCompletion: true });
      const launched = await setup.launchChatRun({
        prompt: "Long task to cancel",
        model: CLAUDE_MODEL,
      });
      const cliSessionId = `init-session-${launched.runId}`;
      await accept(
        webhooksAgentEventsApi.send({
          headers: sandboxHeaders(launched.execution.sandboxToken),
          body: {
            runId: launched.runId,
            events: [
              {
                type: "system",
                subtype: "init",
                session_id: cliSessionId,
                sequenceNumber: 0,
              },
            ],
          },
        }),
        [200],
      );

      expect(
        (await setup.readRunOutcome(launched.threadId, launched.runId)).status,
      ).toBe("running");

      context.mocks.ably.publish.mockClear();
      context.mocks.ably.channelGet.mockClear();

      const firstCancel = await setup.cancelRun(launched.runId);
      expect(firstCancel.status).toBe("cancelled");
      expect(
        (await setup.readRunOutcome(launched.threadId, launched.runId)).status,
      ).toBe("cancelled");

      expect(context.mocks.ably.channelGet).toHaveBeenCalledWith(
        `runner-group:${setup.group}`,
      );
      expect(context.mocks.ably.publish).toHaveBeenCalledWith("cancel", {
        runId: launched.runId,
        mode: "cooperative",
      });

      signIn(setup.actor);
      const repeatCancel = await accept(
        runsCancelApi.cancel({
          headers: SESSION_HEADERS,
          params: { id: launched.runId },
        }),
        [200],
      );
      expect(repeatCancel.status).toBe(200);
      expect(repeatCancel.body.status).toBe("cancelled");
      await expect(ingest.completions(launched.runId)).resolves.toMatchObject([
        {
          status: "cancelled",
          orgId: setup.actor.orgId,
          chatThreadId: launched.threadId,
          failureReason: null,
          sessionId: cliSessionId,
          framework: "claude-code",
          triggerSource: "web",
          selectedModel: CLAUDE_MODEL,
          runnerHostname: setup.registeredRunner.hostname,
          runnerId: setup.registeredRunner.runnerId,
          runnerHeartbeatGeneration: setup.registeredRunner.heartbeatGeneration,
          sandboxStartupPath: null,
          startedAt: expect.any(String),
        },
      ]);
      expect(ingest.context(launched.runId)).toStrictEqual([]);
    },
  );

  it(
    "run-lifecycle-completion.bdd-008 (1/2) preserves one completion snapshot across storage output replays and late failure",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const objects = installInMemoryStorageObjects();
      const ingest = captureRunContextIngest();

      const launched = await setup.launchChatRun({
        prompt: "Write memory and report telemetry",
        model: CLAUDE_MODEL,
      });
      const memory = launched.execution.startupInputs.memory;
      if (!memory) {
        throw new Error("Expected dispatched chat Run to carry a Memory mount");
      }

      const headers = sandboxHeaders(launched.execution.sandboxToken);
      const timestamp = nowDate().toISOString();

      const files = [
        storageTextFile("notes/bdd-memory.md", "Snapshot persisted in test\n"),
      ];
      const [prepared] = await joinAll([
        accept(
          webhooksAgentStoragePrepareApi.prepare({
            headers,
            body: {
              runId: launched.runId,
              storageId: memory.storageId,
              files,
            },
          }),
          [200],
        ),
        accept(
          runnersStartupApi.setStartup({
            headers,
            params: { runId: launched.runId },
            body: { sandboxStartupPath: "home" },
          }),
          [204],
        ),
      ]);
      if (!prepared.body.uploads) {
        throw new Error("Expected presigned upload targets for new version");
      }
      objects.set(
        prepared.body.uploads.archive.key,
        memoryArchive("notes/bdd-memory.md", "Snapshot persisted in test\n"),
      );
      objects.set(
        prepared.body.uploads.manifest.key,
        Buffer.from(
          JSON.stringify({
            version: 1,
            files,
            createdAt: timestamp,
          }),
        ),
      );

      const committed = await accept(
        webhooksAgentStorageCommitApi.commit({
          headers,
          body: {
            runId: launched.runId,
            storageId: memory.storageId,
            parentVersionId: memory.versionId,
            versionId: prepared.body.versionId,
            files,
          },
        }),
        [200],
      );
      expect(committed.body.versionId).toBe(prepared.body.versionId);
      expect(committed.body.versionId).not.toBe(memory.versionId);

      const output = {
        name: "memory",
        version: committed.body.versionId,
        missingRootPolicy: memory.missingRootPolicy,
      };
      const completionBody = memoryCompletion(launched.runId, [output]);
      const completed = await accept(
        webhooksAgentCompleteApi.complete({
          headers,
          body: completionBody,
        }),
        [200],
      );
      await flushWaitUntilForTest();
      launched.trackedEntry.done = true;
      expect(completed.body).toStrictEqual({
        success: true,
        status: "completed",
      });

      const runAfterComplete = await setup.readRunOutcome(
        launched.threadId,
        launched.runId,
      );
      expect(runAfterComplete.status).toBe("completed");
      expect(launched.execution.cliAgentType).toBe("claude-code");

      const replays = [
        output,
        { ...output, version: memory.versionId },
        { ...output, missingRootPolicy: "fail" as const },
      ];
      await joinAll(
        replays.map(async (replay) => {
          const replayed = await accept(
            webhooksAgentCompleteApi.complete({
              headers,
              body: memoryCompletion(launched.runId, [replay]),
            }),
            [200],
          );
          expect(replayed.body).toStrictEqual(completed.body);
        }),
      );
      await expect(
        setup.readRunOutcome(launched.threadId, launched.runId),
      ).resolves.toStrictEqual(runAfterComplete);

      const lateFailure = await accept(
        webhooksAgentCompleteApi.complete({
          headers,
          body: {
            runId: launched.runId,
            exitCode: 1,
            error: "Late failure after completion",
            failureReason: "provider_server_error",
          },
        }),
        [200],
      );
      expect(lateFailure.body).toStrictEqual({
        success: true,
        status: "completed",
      });
      await expect(ingest.completions(launched.runId)).resolves.toMatchObject([
        {
          status: "completed",
          orgId: setup.actor.orgId,
          chatThreadId: launched.threadId,
          failureReason: null,
          framework: "claude-code",
          triggerSource: "web",
          modelProvider: "claude-code-oauth-token",
          modelRuntimeProvider: "claude-code-oauth-token",
          modelRuntimeModel: CLAUDE_MODEL,
          selectedModel: CLAUDE_MODEL,
          runnerHostname: setup.registeredRunner.hostname,
          runnerId: setup.registeredRunner.runnerId,
          runnerHeartbeatGeneration: setup.registeredRunner.heartbeatGeneration,
          sandboxStartupPath: "home",
          sessionId: completionBody.completion.cliAgentSessionId,
          startedAt: expect.any(String),
        },
      ]);
      expect(ingest.context(launched.runId)).toStrictEqual([]);
      const runAfterLateFailure = await setup.readRunOutcome(
        launched.threadId,
        launched.runId,
      );
      expect(runAfterLateFailure.status).toBe("completed");
      expect(runAfterLateFailure.failureReason).toBeUndefined();
    },
  );

  it(
    "run-lifecycle-completion.bdd-008 (2/2) reports debug dispatch, accepts telemetry and rejects invalid storage outputs on a live run",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      if (!setup.actor.orgId) {
        throw new Error("Expected a workspace actor");
      }
      await updateFeatureSwitchesForUser(
        context,
        {
          userId: setup.actor.userId,
          orgId: setup.actor.orgId,
          orgRole: setup.actor.orgRole,
        },
        { [FeatureSwitchKey.OkouDebug]: true },
      );
      const ingest = captureRunContextIngest();
      const promptPreviewExpected = `Write memory and report telemetry ${"a".repeat(205)}🧪`;
      const launched = await setup.launchChatRun({
        prompt: `${promptPreviewExpected}-truncated-tail`,
        model: CLAUDE_MODEL,
      });
      expect(ingest.context(launched.runId)).toContainEqual(
        expect.objectContaining({
          recordType: "run-dispatch",
          orgId: setup.actor.orgId,
          chatThreadId: launched.threadId,
          triggerSource: "web",
          framework: "claude-code",
          modelProvider: "claude-code-oauth-token",
          selectedModel: CLAUDE_MODEL,
          promptPreview: promptPreviewExpected,
          debugRun: true,
        }),
      );

      const headers = sandboxHeaders(launched.execution.sandboxToken);
      const timestamp = nowDate().toISOString();
      const configuredTelemetry = await accept(
        webhooksAgentTelemetryApi.send({
          headers,
          body: {
            runId: launched.runId,
            networkLogs: [{ timestamp, type: "http" }],
            sandboxOperations: [
              {
                ts: timestamp,
                action_type: "storage_commit",
                duration_ms: 12,
                success: true,
              },
              {
                ts: timestamp,
                action_type: "agent_execute",
                duration_ms: 42,
                success: false,
                error: "exit status 1",
              },
            ],
          },
        }),
        [200],
      );
      expect(configuredTelemetry.status).toBe(200);

      mockOptionalEnv("AXIOM_TOKEN_TELEMETRY", undefined);
      const unconfiguredTelemetry = await accept(
        webhooksAgentTelemetryApi.send({
          headers,
          body: {
            runId: launched.runId,
            networkLogs: [{ timestamp, type: "http" }],
            sandboxOperations: [
              {
                ts: timestamp,
                action_type: "storage_commit",
                duration_ms: 8,
                success: true,
              },
            ],
          },
        }),
        [200],
      );
      expect(unconfiguredTelemetry.status).toBe(200);
      mockOptionalEnv("AXIOM_TOKEN_TELEMETRY", ingest.token);

      const memory = launched.execution.startupInputs.memory;
      if (!memory) {
        throw new Error("Expected dispatched chat Run to carry a Memory mount");
      }
      const output = {
        name: "memory",
        version: memory.versionId,
        missingRootPolicy: memory.missingRootPolicy,
      };
      for (const storageOutputs of [
        [{ ...output, name: "unmounted" }],
        [output, output],
      ]) {
        const rejected = await accept(
          webhooksAgentCompleteApi.complete({
            headers,
            body: memoryCompletion(launched.runId, storageOutputs),
          }),
          [400],
        );
        expect(rejected.body.error.code).toBe("BAD_REQUEST");
      }
      expect(
        (await setup.readRunOutcome(launched.threadId, launched.runId)).status,
      ).toBe("running");
      await expect(ingest.completions(launched.runId)).resolves.toStrictEqual(
        [],
      );
    },
  );

  it(
    "run-lifecycle-completion.bdd-009 preserves an explicit unknown terminal reason with no provider error text",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const member = await setupNativeRunMember();
      const run = await member.launchChatRun({
        prompt: "Check the release schedule",
        model: CLAUDE_MODEL,
      });
      const receipt = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(run.execution.sandboxToken),
          body: { runId: run.runId, exitCode: 1, failureReason: "unknown" },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      run.trackedEntry.done = true;
      expect(receipt.body).toStrictEqual({ success: true, status: "failed" });

      signIn(member.actor);
      const [settled, projected, raw] = await Promise.all([
        member.readRunOutcome(run.threadId, run.runId),
        readProjectedChatEvents(context, {
          threadId: run.threadId,
          headers: SESSION_HEADERS,
        }),
        accept(
          chatThreadEventsApi.rows({
            headers: SESSION_HEADERS,
            params: { threadId: run.threadId },
            query: { sinceSeqId: 0, limit: 50 },
          }),
          [200],
        ),
      ]);
      expect(settled).toMatchObject({
        status: "failed",
        failureReason: "unknown",
      });
      expect(run.execution.cliAgentType).toBe("claude-code");
      for (const events of [projected, raw.body.rows]) {
        expect(
          events.filter((event) => {
            return (
              event.eventType === "run.failed" && event.runId === run.runId
            );
          }),
        ).toStrictEqual([
          expect.objectContaining({ failureReason: "unknown" }),
        ]);
      }
    },
  );

  it(
    "run-lifecycle-completion.bdd-030 normalizes a future reason and ignores contradictory legacy cancellation diagnostics",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const launched = await setup.launchChatRun({
        prompt: "Trigger unrecognized future failure reason",
        model: CLAUDE_MODEL,
      });

      const completed = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(launched.execution.sandboxToken),
          body: {
            runId: launched.runId,
            exitCode: 1,
            failureReason: "future_reason",
            error:
              "Run was cancelled after hitting usage limit at https://private.internal.example/secret-trace",
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      launched.trackedEntry.done = true;

      expect(completed.body).toStrictEqual({ success: true, status: "failed" });

      signIn(setup.actor);
      const [run, projectedEvents, rawRows] = await Promise.all([
        setup.readRunOutcome(launched.threadId, launched.runId),
        readProjectedChatEvents(context, {
          threadId: launched.threadId,
          headers: SESSION_HEADERS,
        }),
        accept(
          chatThreadEventsApi.rows({
            headers: SESSION_HEADERS,
            params: { threadId: launched.threadId },
            query: { sinceSeqId: 0, limit: 50 },
          }),
          [200],
        ),
      ]);

      expect(run.status).toBe("failed");
      expect(run.failureReason).toBe("unknown");

      const projectedFailures = projectedEvents.flatMap((event) => {
        return event.eventType === "run.failed" &&
          event.runId === launched.runId
          ? [event]
          : [];
      });
      expect(projectedFailures).toHaveLength(1);
      expect(projectedFailures[0]?.failureReason).toBe("unknown");
      expect(projectedFailures[0]?.content).toBe(
        CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
      );

      const rawFailures = rawRows.body.rows.filter((row) => {
        return row.eventType === "run.failed" && row.runId === launched.runId;
      });
      expect(rawFailures).toHaveLength(1);
      expect(rawFailures[0]?.failureReason).toBe("unknown");
    },
  );

  it(
    "run-lifecycle-completion.bdd-040 acknowledges a clean exit whose missing outputs fails the run",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const launched = await setup.launchChatRun({
        prompt: "Clean exit without native outputs",
        model: CLAUDE_MODEL,
      });

      const completed = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(launched.execution.sandboxToken),
          body: {
            runId: launched.runId,
            exitCode: 0,
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      launched.trackedEntry.done = true;

      expect(completed.body).toStrictEqual({ success: true, status: "failed" });
      const runAfter = await setup.readRunOutcome(
        launched.threadId,
        launched.runId,
      );
      expect(runAfter.status).toBe("failed");
      expect(runAfter.failureReason).toBe("unknown");
    },
  );

  it(
    "run-lifecycle-completion.bdd-042 keeps a cancelled run settled when its finalized completion arrives late",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupNativeRunMember();
      const launched = await setup.launchChatRun({
        prompt: "Cancel before finalized clean completion arrives",
        model: CLAUDE_MODEL,
      });

      await setup.cancelRun(launched.runId);

      const lateCleanCompletion = await accept(
        webhooksAgentCompleteApi.complete({
          headers: sandboxHeaders(launched.execution.sandboxToken),
          body: {
            runId: launched.runId,
            exitCode: 0,
            completion: {
              cliAgentType: "claude-code",
              cliAgentSessionId: `late-clean-${launched.runId}`,
              cliAgentSessionHistoryDisposition: "native_only",
            },
          },
        }),
        [200],
      );
      await flushWaitUntilForTest();
      launched.trackedEntry.done = true;

      expect(lateCleanCompletion.body).toStrictEqual({
        success: true,
        status: "failed",
      });
      expect(
        (await setup.readRunOutcome(launched.threadId, launched.runId)).status,
      ).toBe("cancelled");
    },
  );

  it("run-lifecycle-completion.bdd-004 rejects CLI PATs on runner heartbeat and realtime token while scoping official runner groups", async () => {
    const actor = bdd.user();
    const group = `vm0/bdd-${randomUUID().slice(0, 8)}`;

    initRuntimeMocks();
    signIn(actor);

    const [device] = await Promise.all([
      accept(cliAuthDeviceApi.create({ body: {} }), [200]),
      provisionOrg(actor),
    ]);
    signIn(actor);
    await accept(
      cliAuthApproveApi.approve({
        headers: SESSION_HEADERS,
        body: { device_code: device.body.device_code },
      }),
      [200],
    );
    const exchanged = await accept(
      cliAuthTokenApi.exchange({
        body: { device_code: device.body.device_code },
      }),
      [200],
    );
    const patHeaders = {
      authorization: `Bearer ${exchanged.body.access_token}`,
    };

    const runnerId = randomUUID();
    const [patHeartbeat, patRealtime] = await Promise.all([
      accept(
        runnersHeartbeatApi.heartbeat({
          headers: patHeaders,
          body: heartbeatPayload({
            runnerId,
            runnerHostname: `runner-${runnerId}.okou.app`,
            group,
          }),
        }),
        [401],
      ),
      accept(
        runnerRealtimeTokenApi.create({
          headers: patHeaders,
          body: { group },
        }),
        [401],
      ),
    ]);
    expect(patHeartbeat.body.error.code).toBe("UNAUTHORIZED");
    expect(patRealtime.body.error.code).toBe("UNAUTHORIZED");

    const issuedTokenRequest = {
      keyName: "bdd-key.name",
      ttl: 3_600_000,
      timestamp: now(),
      capability: JSON.stringify({ [`runner-group:${group}`]: ["subscribe"] }),
      nonce: `nonce-${randomUUID()}`,
      mac: "bdd-mac-signature",
    };
    context.mocks.ably.createTokenRequest.mockResolvedValueOnce(
      issuedTokenRequest,
    );

    const [allowed, forbidden] = await Promise.all([
      accept(
        runnerRealtimeTokenApi.create({
          headers: officialRunnerHeaders(),
          body: { group },
        }),
        [200],
      ),
      accept(
        runnerRealtimeTokenApi.create({
          headers: officialRunnerHeaders(),
          body: { group: "wrong-org/default" },
        }),
        [403],
      ),
    ]);

    expect(allowed.body).toStrictEqual(issuedTokenRequest);
    expect(forbidden.body.error.message).toBe(
      "Official runners can only subscribe to vm0/* groups",
    );
  });

  it("run-lifecycle-completion.bdd-005 rejects runner calls with malformed or wrong runner credentials", async () => {
    const realSecret = env("OFFICIAL_RUNNER_SECRET");
    const wrongFirstChar = realSecret.startsWith("0") ? "1" : "0";
    const wrongSameLengthSecret = `${wrongFirstChar}${realSecret.slice(1)}`;
    const body = heartbeatPayload({
      runnerId: randomUUID(),
      runnerHostname: `runner-${randomUUID()}.okou.app`,
      group: `vm0/bdd-${randomUUID().slice(0, 8)}`,
    });

    const invalidAuthorizations = [
      `Basic ${Buffer.from("runner:password").toString("base64")}`,
      "Bearer not-a-runner-credential",
      "Bearer vm0_live_invalid.pat.token",
      "Bearer vm0_official_short",
      `Bearer vm0_official_${wrongSameLengthSecret}`,
    ];

    const responses = await Promise.all(
      invalidAuthorizations.map((authorization) => {
        return accept(
          runnersHeartbeatApi.heartbeat({
            headers: { authorization },
            body,
          }),
          [401],
        );
      }),
    );

    for (const response of responses) {
      expect(response.status).toBe(401);
      expect(response.body.error).toStrictEqual({
        code: "UNAUTHORIZED",
        message: "Not authenticated",
      });
    }
  });
});
