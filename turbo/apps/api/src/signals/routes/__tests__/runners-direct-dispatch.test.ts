import { randomUUID } from "node:crypto";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, parse } from "node:path";
import { gunzipSync } from "node:zlib";
import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import {
  cliAuthApproveContract,
  cliAuthDeviceContract,
  cliAuthTokenContract,
} from "@okouai/api-contracts/contracts/cli-auth";
import { instructionsContract } from "@okouai/api-contracts/contracts/instructions";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { runnerDispatchEnvelopeSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import {
  runsCancelContract,
  runsQueueContract,
} from "@okouai/api-contracts/contracts/run-routes";
import {
  runnersCancellationContract,
  runnersHeartbeatContract,
} from "@okouai/api-contracts/contracts/runners";
import {
  webhookClerkContract,
  webhookCompleteContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished, vi } from "vitest";
import type { infer as zInfer } from "zod";

import { apiTestS3PresignedUrl } from "../../../__tests__/mocks";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { env, mockOptionalEnv } from "../../../lib/env";
import { clearMockNow, mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushApiTasksForTest } from "../../../__tests__/api-task-host";
import { createDeferredPromise, settleIncludingAbort } from "../../utils";
import { chatEventsRoutes } from "../chat-events";
import { cliAuthRoutes } from "../cli-auth";
import { instructionsRoutes } from "../instructions";
import { meModelProvidersUpsertRoutes } from "../me-model-providers-upsert";
import { runnerCancellationRoutes } from "../runner-cancellation";
import { runnersRoutes } from "../runners";
import { runsRoutes } from "../runs";
import { runsCancelRoutes } from "../runs-cancel";
import { webhooksAgentCompleteRoutes } from "../webhooks-agent-complete";
import { webhooksClerkRoutes } from "../webhooks-clerk";
import { createBddApi, type ApiTestUser } from "./helpers/api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./helpers/api-bdd-auth-device";
import { createChatCallbacksApi } from "./helpers/api-bdd-chat-callbacks";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { readProjectedChatEvents } from "./helpers/chat-event-test-reader";
import { mockClerkUsers } from "./helpers/clerk-users";
import { mockR2BundleSigning } from "./helpers/execution-content-bundle";
import { holdDownloadSigning } from "./helpers/hold-download-signing";
import { createRouteMocks } from "./helpers/route-test";

type DispatchEnvelope = zInfer<typeof runnerDispatchEnvelopeSchema>;
type RunnerHeartbeatBody = zInfer<
  (typeof runnersHeartbeatContract.heartbeat)["body"]
>;

interface CapturedDispatch {
  readonly attemptId: string | null;
  readonly runnerId: string;
  readonly heartbeatGeneration: number;
  readonly envelope: DispatchEnvelope;
  readonly bytes: string;
  readonly rawBytes: Buffer;
  readonly encoding: string | null;
}

interface RegisteredRunner {
  readonly runnerId: string;
  readonly heartbeatGeneration: number;
  readonly hostname: string;
  readonly dispatches: CapturedDispatch[];
}

interface TrackedRun {
  readonly actor: ApiTestUser;
  readonly runId: string;
  readonly sandboxToken: string;
  done: boolean;
}

const SESSION_HEADERS = Object.freeze({
  authorization: "Bearer clerk-session",
});

const CLAUDE_MODEL = "claude-fable-5-1";
const DEFAULT_PROFILE = "vm0/default";

const context = testContext();
const bdd = createBddApi(context);
const runs = createRunsApi(context);
const chatCallbacks = createChatCallbacksApi(context);
const routeMocks = createRouteMocks(context);

const webhooksClerkApi = setupApp({
  context,
  routes: webhooksClerkRoutes,
})(webhookClerkContract);
const personalModelProvidersApi = setupApp({
  context,
  routes: meModelProvidersUpsertRoutes,
})(personalModelProvidersMainContract);
const instructionsApi = setupApp({
  context,
  routes: instructionsRoutes,
})(instructionsContract);
const chatEventsApi = setupApp({
  context,
  routes: chatEventsRoutes,
})(chatEventsContract);
const runnersHeartbeatApi = setupApp({
  context,
  routes: runnersRoutes,
})(runnersHeartbeatContract);
const runnerCancellationApi = setupApp({
  context,
  routes: runnerCancellationRoutes,
})(runnersCancellationContract);
const runsQueueApi = setupApp({
  context,
  routes: runsRoutes,
})(runsQueueContract);
const runsCancelApi = setupApp({
  context,
  routes: runsCancelRoutes,
})(runsCancelContract);
const webhooksAgentCompleteApi = setupApp({
  context,
  routes: webhooksAgentCompleteRoutes,
})(webhookCompleteContract);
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

function officialRunnerHeaders() {
  return {
    authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
  };
}

function signIn(actor: ApiTestUser): void {
  routeMocks.clerk.session(actor.userId, actor.orgId, actor.orgRole);
  const emailId = `email_${actor.userId}`;
  mockClerkUsers(context, [
    {
      id: actor.userId,
      emailAddresses: [{ id: emailId, emailAddress: actor.email }],
      primaryEmailAddressId: emailId,
      firstName: "BDD",
      lastName: "Dispatch",
    },
  ]);
  const memberships = actor.orgId
    ? [
        {
          id: `membership-${actor.userId}-${actor.orgId}`,
          createdAt: Date.parse("2020-01-01T00:00:00.000Z"),
          role: actor.orgRole ?? "org:admin",
          organization: { id: actor.orgId },
          publicUserData: { userId: actor.userId },
        },
      ]
    : [];
  context.mocks.clerk.users.getOrganizationMembershipList.mockResolvedValue({
    data: memberships,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: memberships,
    },
  );
}

function initRuntimeMocks(): void {
  chatCallbacks.acceptChatObjectStorage();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  mockOptionalEnv("OPENROUTER_API_KEY", undefined);
  chatCallbacks.disableVapid();
}

function heartbeatPayload(args: {
  readonly runnerId: string;
  readonly runnerHostname?: string;
  readonly group: string;
  readonly snapshotGeneration?: number;
  readonly snapshotSequence?: number;
  readonly totalVcpu?: number;
  readonly totalMemoryMb?: number;
  readonly maxConcurrent?: number;
  readonly allocatedVcpu?: number;
  readonly allocatedMemoryMb?: number;
  readonly runningCount?: number;
  readonly admittableProfiles?: readonly string[];
  readonly mode?: RunnerHeartbeatBody["mode"];
  readonly ingressServiceActive?: boolean;
}): RunnerHeartbeatBody {
  return {
    runnerId: args.runnerId,
    ...(args.runnerHostname === undefined
      ? {}
      : { runnerHostname: args.runnerHostname }),
    group: args.group,
    snapshotGeneration: args.snapshotGeneration ?? 1,
    snapshotSequence: args.snapshotSequence ?? 1,
    totalVcpu: args.totalVcpu ?? 8,
    totalMemoryMb: args.totalMemoryMb ?? 16_384,
    maxConcurrent: args.maxConcurrent ?? 2,
    allocatedVcpu: args.allocatedVcpu ?? 0,
    allocatedMemoryMb: args.allocatedMemoryMb ?? 0,
    runningCount: args.runningCount ?? 0,
    admittableProfiles: [...(args.admittableProfiles ?? [DEFAULT_PROFILE])],
    heldSandboxStates: [],
    heldHomeStates: [],
    activeReuseProducers: [],
    mode: args.mode ?? "running",
    ingressServiceActive: args.ingressServiceActive ?? true,
  };
}

function createRunTracker() {
  const tracked: TrackedRun[] = [];

  onTestFinished(async () => {
    clearMockNow();
    initRuntimeMocks();
    context.mocks.s3.getSignedUrl.mockImplementation(
      (_client: unknown, command: unknown) => {
        return Promise.resolve(apiTestS3PresignedUrl(command));
      },
    );
    context.mocks.ably.publish.mockResolvedValue(undefined);
    const errors: unknown[] = [];
    const initialFlush = await settleIncludingAbort(flushApiTasksForTest);
    if (!initialFlush.ok) {
      errors.push(initialFlush.error);
    }
    const pendingCompletions: Promise<unknown>[] = [];
    for (const entry of tracked) {
      if (entry.done) {
        continue;
      }
      const cleaned = await settleIncludingAbort(async () => {
        signIn(entry.actor);
        const cancel = await accept(
          runsCancelApi.cancel({
            headers: SESSION_HEADERS,
            params: { id: entry.runId },
          }),
          [200, 400, 404],
        );
        if (cancel.status === 200) {
          pendingCompletions.push(
            accept(
              webhooksAgentCompleteApi.complete({
                headers: { authorization: `Bearer ${entry.sandboxToken}` },
                body: {
                  runId: entry.runId,
                  exitCode: 137,
                  error: "Run cancelled by test cleanup",
                },
              }),
              [200],
            ),
          );
        }
        entry.done = true;
      });
      if (!cleaned.ok) {
        errors.push(cleaned.error);
      }
    }
    if (pendingCompletions.length > 0) {
      const completed = await settleIncludingAbort(() => {
        return Promise.all(pendingCompletions);
      });
      if (!completed.ok) {
        errors.push(completed.error);
      }
    }
    const finalFlush = await settleIncludingAbort(flushApiTasksForTest);
    if (!finalFlush.ok) {
      errors.push(finalFlush.error);
    }
    if (errors.length === 1) {
      throw errors[0];
    }
    if (errors.length > 1) {
      throw new AggregateError(errors, "Direct dispatch test cleanup failed");
    }
  });

  return {
    track(actor: ApiTestUser, runId: string, sandboxToken: string): TrackedRun {
      const entry: TrackedRun = { actor, runId, sandboxToken, done: false };
      tracked.push(entry);
      return entry;
    },
  };
}

function createRunnerRegistry(defaultGroup: string) {
  const acceptedByRunId = new Map<string, CapturedDispatch>();
  const acceptedOrder: string[] = [];
  const allDispatches: CapturedDispatch[] = [];

  function mountDispatchHandler(args: {
    readonly runnerId: string;
    readonly heartbeatGeneration: number;
    readonly hostname: string;
    readonly dispatches: CapturedDispatch[];
    readonly reply?: (
      dispatch: CapturedDispatch,
    ) => Response | Promise<Response>;
  }): void {
    const expectedAuth = officialRunnerHeaders().authorization;
    server.use(
      http.post(
        `https://${args.hostname}/runners/${args.runnerId}/control/runs/:runId/dispatch`,
        async ({ request, params }) => {
          if (request.headers.get("authorization") !== expectedAuth) {
            return new HttpResponse(null, { status: 401 });
          }
          const encoding = request.headers.get("content-encoding");
          const rawBytes = Buffer.from(await request.arrayBuffer());
          const bytes =
            encoding === "gzip"
              ? gunzipSync(rawBytes).toString("utf8")
              : rawBytes.toString("utf8");
          const envelope = runnerDispatchEnvelopeSchema.parse(
            JSON.parse(bytes),
          );
          if (
            envelope.runnerId !== args.runnerId ||
            envelope.heartbeatGeneration !== args.heartbeatGeneration ||
            envelope.executionContext.runId !== params.runId
          ) {
            throw new Error("Unexpected direct Runner dispatch identity");
          }
          const captured: CapturedDispatch = {
            attemptId: request.headers.get("x-okou-dispatch-attempt-id"),
            runnerId: args.runnerId,
            heartbeatGeneration: args.heartbeatGeneration,
            envelope,
            bytes,
            rawBytes,
            encoding,
          };
          args.dispatches.push(captured);
          allDispatches.push(captured);
          if (args.reply) {
            const response = await args.reply(captured);
            if (response.status === 200) {
              const cloned: unknown = await response.clone().json();
              if (
                typeof cloned === "object" &&
                cloned !== null &&
                "disposition" in cloned &&
                cloned.disposition === "accepted"
              ) {
                acceptedByRunId.set(envelope.executionContext.runId, captured);
                acceptedOrder.push(envelope.executionContext.runId);
              }
            }
            return response;
          }
          acceptedByRunId.set(envelope.executionContext.runId, captured);
          acceptedOrder.push(envelope.executionContext.runId);
          return HttpResponse.json({
            runnerId: args.runnerId,
            heartbeatGeneration: args.heartbeatGeneration,
            runId: envelope.executionContext.runId,
            disposition: "accepted",
          });
        },
      ),
    );
  }

  async function registerRunner(
    options: {
      readonly runnerId?: string;
      readonly heartbeatGeneration?: number;
      readonly snapshotSequence?: number;
      readonly hostname?: string;
      readonly group?: string;
      readonly totalVcpu?: number;
      readonly totalMemoryMb?: number;
      readonly maxConcurrent?: number;
      readonly allocatedVcpu?: number;
      readonly allocatedMemoryMb?: number;
      readonly runningCount?: number;
      readonly admittableProfiles?: readonly string[];
      readonly mode?: RunnerHeartbeatBody["mode"];
      readonly ingressServiceActive?: boolean;
      readonly mountHandler?: boolean;
      readonly reply?: (
        dispatch: CapturedDispatch,
      ) => Response | Promise<Response>;
    } = {},
  ): Promise<RegisteredRunner> {
    const runnerId = options.runnerId ?? randomUUID();
    const heartbeatGeneration = options.heartbeatGeneration ?? 1;
    const hostname = options.hostname ?? `runner-${runnerId}.okou.app`;
    const dispatches: CapturedDispatch[] = [];

    if (options.mountHandler !== false) {
      mountDispatchHandler({
        runnerId,
        heartbeatGeneration,
        hostname,
        dispatches,
        reply: options.reply,
      });
    }

    await accept(
      runnersHeartbeatApi.heartbeat({
        headers: officialRunnerHeaders(),
        body: heartbeatPayload({
          runnerId,
          runnerHostname: hostname,
          group: options.group ?? defaultGroup,
          snapshotGeneration: heartbeatGeneration,
          snapshotSequence: options.snapshotSequence ?? 1,
          totalVcpu: options.totalVcpu,
          totalMemoryMb: options.totalMemoryMb,
          maxConcurrent: options.maxConcurrent,
          allocatedVcpu: options.allocatedVcpu,
          allocatedMemoryMb: options.allocatedMemoryMb,
          runningCount: options.runningCount,
          admittableProfiles: options.admittableProfiles,
          mode: options.mode,
          ingressServiceActive: options.ingressServiceActive,
        }),
      }),
      [200],
    );

    return { runnerId, heartbeatGeneration, hostname, dispatches };
  }

  function latestAccepted(afterCount: number): CapturedDispatch {
    const runId = acceptedOrder[afterCount];
    if (!runId) {
      throw new Error("Expected a direct Runner dispatch to be accepted");
    }
    const dispatch = acceptedByRunId.get(runId);
    if (!dispatch) {
      throw new Error(`Missing accepted dispatch for run ${runId}`);
    }
    return dispatch;
  }

  return {
    registerRunner,
    acceptedCount: () => {
      return acceptedOrder.length;
    },
    latestAccepted,
    allDispatches,
  };
}

async function setupDispatchWorkspace() {
  const tracker = createRunTracker();
  const actor = bdd.user();
  if (!actor.orgId) {
    throw new Error("Expected a workspace actor");
  }
  const orgId = actor.orgId;
  const group = `vm0/bdd-${randomUUID().slice(0, 8)}`;

  initRuntimeMocks();
  mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
  mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", "whsec_bdd_clerk");
  mockClaudeCodeTokenEndpoint();
  signIn(actor);

  const registry = createRunnerRegistry(group);

  await Promise.all([
    (async () => {
      context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
        id: orgId,
        createdBy: actor.userId,
        maxAllowedMemberships: 3,
      });
      context.mocks.clerk.verifyWebhook.mockResolvedValueOnce({
        type: "organization.created",
        data: { id: orgId, created_by: actor.userId, created_at: now() },
      });
      await accept(
        webhooksClerkApi.post({ body: "{}", extraHeaders: {} }),
        [200],
      );
      await flushApiTasksForTest();
    })(),
    accept(
      personalModelProvidersApi.upsert({
        headers: SESSION_HEADERS,
        body: {
          type: "claude-code-oauth-token",
          secret: `claude-token-${randomUUID()}`,
        },
      }),
      [201],
    ),
  ]);

  async function sendPrompt(args: {
    readonly prompt: string;
    readonly threadId?: string;
    readonly clientThreadId?: string;
    readonly clientEventId?: string;
  }) {
    signIn(actor);
    const clientEventId = args.clientEventId ?? randomUUID();
    const response = await accept(
      chatEventsApi.send({
        headers: SESSION_HEADERS,
        body: {
          prompt: args.prompt,
          clientThreadId: args.clientThreadId,
          hasTextContent: true,
          clientEventId,
          model: CLAUDE_MODEL,
          ...(args.threadId === undefined ? {} : { threadId: args.threadId }),
          userMessage: {
            version: 1,
            parts: [{ type: "text", text: args.prompt }],
          },
        },
      }),
      [201],
    );
    return { threadId: response.body.threadId, eventId: clientEventId };
  }

  async function readRunOutcome(threadId: string, runId: string) {
    return await runs.readThreadRunOutcome(actor, threadId, runId);
  }

  async function readQueue() {
    signIn(actor);
    const response = await accept(
      runsQueueApi.getQueue({ headers: SESSION_HEADERS }),
      [200],
    );
    return response.body;
  }

  async function readThreadPromptRunIds(threadId: string): Promise<string[]> {
    signIn(actor);
    const events = await readProjectedChatEvents(context, {
      threadId,
      headers: SESSION_HEADERS,
    });
    return events.flatMap((event) => {
      return event.eventType === "input.prompt" && event.runId !== undefined
        ? [event.runId]
        : [];
    });
  }

  return {
    actor,
    group,
    registry,
    tracker,
    sendPrompt,
    readRunOutcome,
    readQueue,
    readThreadPromptRunIds,
  };
}

function rejectedResponse(dispatch: CapturedDispatch): Response {
  return HttpResponse.json({
    runnerId: dispatch.runnerId,
    heartbeatGeneration: dispatch.heartbeatGeneration,
    runId: dispatch.envelope.executionContext.runId,
    disposition: "rejected",
  });
}

function acceptedResponse(dispatch: CapturedDispatch): Response {
  return HttpResponse.json({
    runnerId: dispatch.runnerId,
    heartbeatGeneration: dispatch.heartbeatGeneration,
    runId: dispatch.envelope.executionContext.runId,
    disposition: "accepted",
  });
}

describe("Direct Runner dispatch", () => {
  it.each([
    { delayMs: 1900, target: "previous" },
    { delayMs: 2100, target: "higher-capacity" },
  ] as const)(
    "sends the queued follow-up to the $target Runner after $delayMs ms of preparation",
    async ({ delayMs, target }) => {
      const setup = await setupDispatchWorkspace();
      const previous = await setup.registry.registerRunner({
        maxConcurrent: 1,
      });
      const { threadId } = await setup.sendPrompt({ prompt: "Start a run" });
      await flushApiTasksForTest();
      const first = setup.registry.latestAccepted(0).envelope.executionContext;
      const tracked = setup.tracker.track(
        setup.actor,
        first.runId,
        first.sandboxToken,
      );
      // Give the follow-up a new bundle that needs a download signature.
      await bdd.updatePersonalInstructions(
        setup.actor,
        `Follow-up instructions ${randomUUID()}`,
      );
      await setup.sendPrompt({ threadId, prompt: "Queue the next run" });
      await flushApiTasksForTest();
      const higherCapacity = await setup.registry.registerRunner({
        maxConcurrent: 8,
        totalVcpu: 32,
        totalMemoryMb: 65_536,
      });

      const completedAt = now();
      mockNow(completedAt);
      const signing = holdDownloadSigning(context);
      await accept(
        webhooksAgentCompleteApi.complete({
          headers: { authorization: `Bearer ${first.sandboxToken}` },
          body: { runId: first.runId, exitCode: 1, error: "Run failed" },
        }),
        [200],
      );
      tracked.done = true;
      await signing.waitForPending();
      // Completion also sends the indicator. Wait for the queued prompt's own Run.
      const queuedRunId = await vi.waitUntil(async () => {
        const [, runId] = await setup.readThreadPromptRunIds(threadId);
        return runId;
      });
      expect((await setup.readRunOutcome(threadId, queuedRunId)).status).toBe(
        "pending",
      );
      mockNow(completedAt + delayMs);
      signing.release();
      await flushApiTasksForTest();

      const followUp =
        setup.registry.latestAccepted(1).envelope.executionContext;
      setup.tracker.track(setup.actor, followUp.runId, followUp.sandboxToken);
      expect(followUp.runId).toBe(queuedRunId);
      const recipients = setup.registry.allDispatches.map((post) => {
        return post.runnerId;
      });
      const expected = target === "previous" ? previous : higherCapacity;
      expect(recipients).toStrictEqual([previous.runnerId, expected.runnerId]);
      expect((await setup.readRunOutcome(threadId, queuedRunId)).status).toBe(
        "running",
      );
    },
  );

  it.each(["HOME", "HOMEPATH"])(
    "runners-direct-dispatch-007 persists signing failure with a profile under %s and releases admission before another Run",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async (source) => {
      // The default profile can select SDK signing without an explicit AWS_PROFILE.
      const home = await mkdtemp(join(tmpdir(), "bundle-signing-"));
      onTestFinished(() => {
        return rm(home, { recursive: true, force: true });
      });
      await mkdir(join(home, ".aws"));
      await writeFile(
        join(home, ".aws", "config"),
        "[default]\nresponse_checksum_validation = when_required\n",
      );
      mockR2BundleSigning(home);
      if (source === "HOMEPATH") {
        const { root } = parse(home);
        mockOptionalEnv("HOME", undefined);
        mockOptionalEnv("USERPROFILE", undefined);
        mockOptionalEnv("HOMEDRIVE", root);
        mockOptionalEnv("HOMEPATH", home.slice(root.length));
      }
      const setup = await setupDispatchWorkspace();
      await setup.registry.registerRunner({ heartbeatGeneration: 2 });

      signIn(setup.actor);
      await accept(
        instructionsApi.update({
          headers: SESSION_HEADERS,
          body: {
            content: `Personal instructions ${randomUUID()} requiring signed object-storage bundle URLs.`,
          },
        }),
        [200],
      );

      const signingError = new Error("Object signing is unavailable");
      context.mocks.s3.getSignedUrl.mockRejectedValue(signingError);

      const firstSent = await setup.sendPrompt({
        prompt: "First prompt while URL signing fails",
      });
      // The send has already observed the signing failure before replying.
      expect(context.mocks.s3.getSignedUrl.mock.settledResults).toContainEqual({
        type: "rejected",
        value: signingError,
      });
      expect(setup.registry.allDispatches).toStrictEqual([]);

      const [firstRunId] = await setup.readThreadPromptRunIds(
        firstSent.threadId,
      );
      expect(firstRunId).toBeDefined();
      if (!firstRunId) {
        throw new Error("Expected admitted Run ID in thread events");
      }

      const [failedRun, queueAfterFailure] = await Promise.all([
        setup.readRunOutcome(firstSent.threadId, firstRunId),
        setup.readQueue(),
      ]);
      expect(failedRun.status).toBe("failed");
      expect(failedRun.failureReason).toBe("unknown");
      expect(queueAfterFailure.concurrency.active).toBe(0);

      context.mocks.s3.getSignedUrl.mockImplementation(
        (_client: unknown, command: unknown) => {
          return Promise.resolve(apiTestS3PresignedUrl(command));
        },
      );

      const beforeRecovery = setup.registry.acceptedCount();
      await setup.sendPrompt({
        threadId: firstSent.threadId,
        prompt: "Follow-up prompt after URL signing recovers",
      });
      await flushApiTasksForTest();

      const recovered = setup.registry.latestAccepted(beforeRecovery);
      const recoveredRunId = recovered.envelope.executionContext.runId;
      setup.tracker.track(
        setup.actor,
        recoveredRunId,
        recovered.envelope.executionContext.sandboxToken,
      );

      const recoveredRun = await setup.readRunOutcome(
        firstSent.threadId,
        recoveredRunId,
      );
      expect(recoveredRun.status).toBe("running");
    },
  );

  it(
    "runners-direct-dispatch-021 launches the following queued input after a definite refusal releases its Thread",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const firstDispatchArrived = createDeferredPromise<string>(
        context.signal,
      );
      const secondQueued = createDeferredPromise<void>(context.signal);
      let released = false;
      const release = () => {
        if (!released) {
          released = true;
          secondQueued.resolve();
        }
      };
      onTestFinished(release);

      const setup = await setupDispatchWorkspace();
      let attempts = 0;
      await setup.registry.registerRunner({
        heartbeatGeneration: 5,
        reply: async (dispatch) => {
          attempts += 1;
          if (attempts === 1) {
            firstDispatchArrived.resolve(
              dispatch.envelope.executionContext.runId,
            );
            await secondQueued.promise;
            return rejectedResponse(dispatch);
          }
          return acceptedResponse(dispatch);
        },
      });

      const threadId = randomUUID();
      const sending = setup.sendPrompt({
        clientThreadId: threadId,
        prompt: "First prompt that will be definitely refused",
      });
      const firstRunId = await firstDispatchArrived.promise;

      await setup.sendPrompt({
        threadId,
        prompt: "Queued follow-up prompt in same thread",
      });
      release();
      const firstSent = await sending;
      expect(firstSent.threadId).toBe(threadId);
      await flushApiTasksForTest();

      const followUpDispatch = setup.registry.latestAccepted(0);
      const followUpRunId = followUpDispatch.envelope.executionContext.runId;
      setup.tracker.track(
        setup.actor,
        followUpRunId,
        followUpDispatch.envelope.executionContext.sandboxToken,
      );

      const [firstRun, followUpRun, queue, threadRunIds] = await Promise.all([
        setup.readRunOutcome(firstSent.threadId, firstRunId),
        setup.readRunOutcome(firstSent.threadId, followUpRunId),
        setup.readQueue(),
        setup.readThreadPromptRunIds(firstSent.threadId),
      ]);

      expect(firstRun.status).toBe("failed");
      expect(followUpRunId).not.toBe(firstRunId);
      expect(threadRunIds).toStrictEqual([firstRunId, followUpRunId]);
      expect(followUpRun.status).toBe("running");
      expect(queue.concurrency.active).toBe(1);
    },
  );

  it(
    "runners-direct-dispatch-001 delivers complete input after binding its process",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      let duringDispatchState:
        { readonly state: string; readonly mode?: string | null } | undefined;

      const runner = await setup.registry.registerRunner({
        heartbeatGeneration: 3,
        reply: async (dispatch) => {
          const check = await accept(
            runnerCancellationApi.get({
              headers: {
                authorization: `Bearer ${dispatch.envelope.executionContext.sandboxToken}`,
              },
              params: { runId: dispatch.envelope.executionContext.runId },
              query: {
                runnerGroup: setup.group,
                runnerId: dispatch.runnerId,
                heartbeatGeneration: dispatch.heartbeatGeneration,
              },
            }),
            [200],
          );
          duringDispatchState = check.body;
          return acceptedResponse(dispatch);
        },
      });

      const promptText = "Deliver complete execution input after binding";
      const sent = await setup.sendPrompt({ prompt: promptText });
      await flushApiTasksForTest();

      const dispatch = setup.registry.latestAccepted(0);
      const execution = dispatch.envelope.executionContext;
      setup.tracker.track(setup.actor, execution.runId, execution.sandboxToken);

      expect(duringDispatchState).toMatchObject({
        state: "present",
        mode: null,
      });
      expect(dispatch.runnerId).toBe(runner.runnerId);
      expect(dispatch.heartbeatGeneration).toBe(runner.heartbeatGeneration);
      expect(execution.prompt).toContain(promptText);
      expect(execution.sandboxToken).toMatch(/^vm0_sandbox_/u);
      expect(execution.platformEnvironment.OKOU_TOKEN).toMatch(
        /^vm0_sandbox_/u,
      );
      expect(execution.startupInputs.contentBundles.format).toBe("tar-gzip-v1");

      const runAfter = await setup.readRunOutcome(
        sent.threadId,
        execution.runId,
      );
      expect(runAfter.status).toBe("running");
    },
  );

  it(
    "runners-direct-dispatch-005 sends a complete 256-4096 KiB dispatch with content encoding gzip",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const runner = await setup.registry.registerRunner({
        heartbeatGeneration: 2,
      });

      const largePrompt = "Café review.".repeat(22_000);
      const sent = await setup.sendPrompt({ prompt: largePrompt });
      await flushApiTasksForTest();

      expect(runner.dispatches).toHaveLength(1);
      const [dispatch] = runner.dispatches;
      if (!dispatch) {
        throw new Error("Expected gzip direct dispatch");
      }
      const execution = dispatch.envelope.executionContext;
      setup.tracker.track(setup.actor, execution.runId, execution.sandboxToken);

      const decodedBytes = Buffer.byteLength(dispatch.bytes, "utf8");
      expect(dispatch.encoding).toBe("gzip");
      expect(decodedBytes).toBeGreaterThanOrEqual(256 * 1024);
      expect(decodedBytes).toBeLessThan(4096 * 1024);
      expect(execution.prompt).toContain(largePrompt);

      const run = await setup.readRunOutcome(sent.threadId, execution.runId);
      expect(run.status).toBe("running");
    },
  );

  it(
    "runners-direct-dispatch-006 fails a Run with no serving process and releases its concurrency slot",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();

      const sent = await setup.sendPrompt({
        prompt: "Dispatch with no serving Runner process",
      });
      await flushApiTasksForTest();

      const [runId] = await setup.readThreadPromptRunIds(sent.threadId);
      expect(runId).toBeDefined();
      if (!runId) {
        throw new Error("Expected admitted Run ID in thread events");
      }

      const [run, queue] = await Promise.all([
        setup.readRunOutcome(sent.threadId, runId),
        setup.readQueue(),
      ]);

      expect(run.status).toBe("failed");
      expect(run.failureReason).toBe("unknown");
      expect(setup.registry.allDispatches).toStrictEqual([]);
      expect(queue.concurrency.active).toBe(0);
    },
  );

  it(
    "runners-direct-dispatch-008 rejects PAT heartbeats and routes exclusively to official runners",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const official = await setup.registry.registerRunner({
        heartbeatGeneration: 6,
        maxConcurrent: 1,
      });

      const device = await accept(cliAuthDeviceApi.create({ body: {} }), [200]);
      signIn(setup.actor);
      await accept(
        cliAuthApproveApi.approve({
          headers: SESSION_HEADERS,
          body: { device_code: device.body.device_code },
        }),
        [200],
      );
      const patToken = await accept(
        cliAuthTokenApi.exchange({
          body: { device_code: device.body.device_code },
        }),
        [200],
      );

      const patRunnerId = randomUUID();
      const rejectedHeartbeat = await accept(
        runnersHeartbeatApi.heartbeat({
          headers: { authorization: `Bearer ${patToken.body.access_token}` },
          body: heartbeatPayload({
            runnerId: patRunnerId,
            runnerHostname: `runner-${patRunnerId}.okou.app`,
            group: setup.group,
            snapshotGeneration: 9,
            maxConcurrent: 100,
            totalVcpu: 64,
            totalMemoryMb: 131_072,
            ingressServiceActive: true,
          }),
        }),
        [401],
      );
      expect(rejectedHeartbeat.body.error.code).toBe("UNAUTHORIZED");

      const sent = await setup.sendPrompt({
        prompt: "Route exclusively to official fleet",
      });
      await flushApiTasksForTest();

      const dispatch = setup.registry.latestAccepted(0);
      const execution = dispatch.envelope.executionContext;
      setup.tracker.track(setup.actor, execution.runId, execution.sandboxToken);

      const run = await setup.readRunOutcome(sent.threadId, execution.runId);
      expect(run.status).toBe("running");
      expect(dispatch.runnerId).toBe(official.runnerId);
      expect(dispatch.heartbeatGeneration).toBe(official.heartbeatGeneration);
    },
  );

  it(
    "runners-direct-dispatch-015 switches candidates only after a definite refusal",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const visitedRunners: string[] = [];

      const handleCandidate = (dispatch: CapturedDispatch): Response => {
        visitedRunners.push(dispatch.runnerId);
        return visitedRunners.length === 1
          ? rejectedResponse(dispatch)
          : acceptedResponse(dispatch);
      };

      const [runnerA, runnerB] = await Promise.all([
        setup.registry.registerRunner({
          heartbeatGeneration: 2,
          reply: handleCandidate,
        }),
        setup.registry.registerRunner({
          heartbeatGeneration: 3,
          reply: handleCandidate,
        }),
      ]);

      const sent = await setup.sendPrompt({
        prompt: "Fail over to second candidate after definite refusal",
      });
      await flushApiTasksForTest();

      const dispatch = setup.registry.latestAccepted(0);
      const execution = dispatch.envelope.executionContext;
      setup.tracker.track(setup.actor, execution.runId, execution.sandboxToken);

      expect(visitedRunners).toHaveLength(2);
      expect(new Set(visitedRunners).size).toBe(2);
      const secondVisited = visitedRunners[1];
      const expectedGeneration =
        secondVisited === runnerA.runnerId
          ? runnerA.heartbeatGeneration
          : runnerB.heartbeatGeneration;

      const run = await setup.readRunOutcome(sent.threadId, execution.runId);
      expect(run.status).toBe("running");
      expect(dispatch.runnerId).toBe(secondVisited);
      expect(dispatch.heartbeatGeneration).toBe(expectedGeneration);
    },
  );

  it("keeps the fallback owner when a lost reply is followed by busy at expiry", async () => {
    const setup = await setupDispatchWorkspace();
    let attempts = 0;
    const [first, owner] = await Promise.all([
      setup.registry.registerRunner({
        maxConcurrent: 3,
        reply: rejectedResponse,
      }),
      setup.registry.registerRunner({
        maxConcurrent: 2,
        heartbeatGeneration: 3,
        reply: (post) => {
          if (++attempts === 1) {
            return new HttpResponse(null, { status: 502 });
          }
          // Ingress can return busy before checking custody of the lost POST.
          mockNow(post.envelope.notAfter);
          return HttpResponse.json(
            {
              runnerId: post.runnerId,
              heartbeatGeneration: post.heartbeatGeneration,
              runId: post.envelope.executionContext.runId,
              disposition: "busy",
            },
            { status: 429 },
          );
        },
      }),
      setup.registry.registerRunner({ maxConcurrent: 1 }),
    ]);

    const { threadId } = await setup.sendPrompt({
      prompt: "Lose a fallback reply",
    });
    await flushApiTasksForTest();

    const [dispatch, retry] = owner.dispatches;
    if (!dispatch) {
      throw new Error("Expected a fallback dispatch");
    }
    const { runId, sandboxToken } = dispatch.envelope.executionContext;
    setup.tracker.track(setup.actor, runId, sandboxToken);
    const recipients = setup.registry.allDispatches.map((post) => {
      return post.runnerId;
    });
    expect(recipients).toStrictEqual([
      first.runnerId,
      owner.runnerId,
      owner.runnerId,
    ]);
    expect(first.dispatches[0]?.envelope.notAfter).toBe(
      dispatch.envelope.notAfter,
    );
    expect(retry?.rawBytes.compare(dispatch.rawBytes)).toBe(0);
    const attemptIds = setup.registry.allDispatches.map((post) => {
      return post.attemptId;
    });
    for (const id of attemptIds) {
      expect(id).toMatch(/^[0-9a-f-]{36}$/);
    }
    expect(new Set(attemptIds).size).toBe(3);
    expect((await setup.readRunOutcome(threadId, runId)).status).toBe(
      "running",
    );
    const check = await accept(
      runnerCancellationApi.get({
        headers: { authorization: `Bearer ${sandboxToken}` },
        params: { runId },
        query: {
          runnerGroup: setup.group,
          runnerId: owner.runnerId,
          heartbeatGeneration: owner.heartbeatGeneration,
        },
      }),
      [200],
    );
    expect(check.body.state).toBe("present");
  });

  it(
    "runners-direct-dispatch-018 dispatches to advertised reclaimable capacity",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const runner = await setup.registry.registerRunner({
        heartbeatGeneration: 4,
        maxConcurrent: 2,
        runningCount: 2,
        totalVcpu: 8,
        allocatedVcpu: 8,
        totalMemoryMb: 16_384,
        allocatedMemoryMb: 16_384,
      });

      const sent = await setup.sendPrompt({
        prompt: "Dispatch into reclaimable runner capacity",
      });
      await flushApiTasksForTest();

      const dispatch = setup.registry.latestAccepted(0);
      const execution = dispatch.envelope.executionContext;
      setup.tracker.track(setup.actor, execution.runId, execution.sandboxToken);

      const run = await setup.readRunOutcome(sent.threadId, execution.runId);
      expect(run.status).toBe("running");
      expect(dispatch.runnerId).toBe(runner.runnerId);
      expect(dispatch.heartbeatGeneration).toBe(runner.heartbeatGeneration);
    },
  );

  it(
    "runners-direct-dispatch-020 selects a fresh serving process after stale, unavailable and untrusted-host observations",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const currentTime = now();

      // Register a stale runner (>180s old, <300s deletion threshold).
      mockNow(currentTime - 185_000);
      await setup.registry.registerRunner({
        heartbeatGeneration: 1,
        mountHandler: false,
      });
      clearMockNow();

      const [currentRunner] = await Promise.all([
        setup.registry.registerRunner({
          heartbeatGeneration: 2,
          snapshotSequence: 2,
          mode: "running",
          ingressServiceActive: true,
        }),
        setup.registry.registerRunner({
          hostname: "runner-untrusted.internal",
          mountHandler: false,
        }),
        setup.registry.registerRunner({
          ingressServiceActive: false,
          mountHandler: false,
        }),
        setup.registry.registerRunner({
          mode: "draining",
          mountHandler: false,
        }),
        setup.registry.registerRunner({
          admittableProfiles: [],
          mountHandler: false,
        }),
        setup.registry.registerRunner({
          group: `vm0/other-${randomUUID().slice(0, 8)}`,
          mountHandler: false,
        }),
      ]);

      // Replayed older sequence and older generation in starting mode must not overwrite current state.
      await Promise.all([
        accept(
          runnersHeartbeatApi.heartbeat({
            headers: officialRunnerHeaders(),
            body: heartbeatPayload({
              runnerId: currentRunner.runnerId,
              runnerHostname: currentRunner.hostname,
              group: setup.group,
              snapshotGeneration: 2,
              snapshotSequence: 1,
              mode: "starting",
            }),
          }),
          [200],
        ),
        accept(
          runnersHeartbeatApi.heartbeat({
            headers: officialRunnerHeaders(),
            body: heartbeatPayload({
              runnerId: currentRunner.runnerId,
              runnerHostname: currentRunner.hostname,
              group: setup.group,
              snapshotGeneration: 1,
              snapshotSequence: 9,
              mode: "starting",
            }),
          }),
          [200],
        ),
      ]);

      const sent = await setup.sendPrompt({
        prompt: "Select the fresh serving Runner process",
      });
      await flushApiTasksForTest();

      const dispatch = setup.registry.latestAccepted(0);
      const execution = dispatch.envelope.executionContext;
      setup.tracker.track(setup.actor, execution.runId, execution.sandboxToken);

      const run = await setup.readRunOutcome(sent.threadId, execution.runId);
      expect(run.status).toBe("running");
      expect(dispatch.runnerId).toBe(currentRunner.runnerId);
      expect(dispatch.heartbeatGeneration).toBe(2);
    },
  );

  it(
    "runners-direct-dispatch-023 definite refusal releases a preselected Run even though startedAt is set",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      await setup.registry.registerRunner({
        heartbeatGeneration: 7,
        reply: (dispatch) => {
          return rejectedResponse(dispatch);
        },
      });

      const sent = await setup.sendPrompt({
        prompt: "Refuse every direct dispatch attempt",
      });
      await flushApiTasksForTest();

      const [runId] = await setup.readThreadPromptRunIds(sent.threadId);
      expect(runId).toBeDefined();
      if (!runId) {
        throw new Error("Expected admitted Run ID in thread events");
      }

      const [run, queue] = await Promise.all([
        setup.readRunOutcome(sent.threadId, runId),
        setup.readQueue(),
      ]);
      expect(run.status).toBe("failed");
      expect(run.failureReason).toBe("unknown");
      expect(queue.concurrency.active).toBe(0);
    },
  );

  it(
    "runners-direct-dispatch-024 sends gzipped first and follow-up dispatches with accurate isFirstRun and folded ownership",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const cancellationStates: {
        readonly runId: string;
        readonly state: string;
        readonly mode?: string | null;
      }[] = [];

      const runner = await setup.registry.registerRunner({
        heartbeatGeneration: 4,
        reply: async (dispatch) => {
          const check = await accept(
            runnerCancellationApi.get({
              headers: {
                authorization: `Bearer ${dispatch.envelope.executionContext.sandboxToken}`,
              },
              params: { runId: dispatch.envelope.executionContext.runId },
              query: {
                runnerGroup: setup.group,
                runnerId: dispatch.runnerId,
                heartbeatGeneration: dispatch.heartbeatGeneration,
              },
            }),
            [200],
          );
          cancellationStates.push({
            ...check.body,
            runId: dispatch.envelope.executionContext.runId,
          });
          return acceptedResponse(dispatch);
        },
      });

      const firstPrompt = "First gzipped prompt payload. ".repeat(7000);
      const firstSent = await setup.sendPrompt({ prompt: firstPrompt });
      await flushApiTasksForTest();

      expect(runner.dispatches).toHaveLength(1);
      const firstDispatch = runner.dispatches[0];
      if (!firstDispatch) {
        throw new Error("Expected first gzip direct dispatch");
      }
      const firstExecution = firstDispatch.envelope.executionContext;
      const firstTracked = setup.tracker.track(
        setup.actor,
        firstExecution.runId,
        firstExecution.sandboxToken,
      );
      expect(firstDispatch.encoding).toBe("gzip");
      expect(firstExecution.isFirstRun).toBeTruthy();
      expect(firstExecution.prompt).toContain(firstPrompt);
      expect(cancellationStates[0]).toMatchObject({
        runId: firstExecution.runId,
        state: "present",
        mode: null,
      });

      await accept(
        webhooksAgentCompleteApi.complete({
          headers: { authorization: `Bearer ${firstExecution.sandboxToken}` },
          body: { runId: firstExecution.runId, exitCode: 0 },
        }),
        [200],
      );
      firstTracked.done = true;
      await flushApiTasksForTest();

      const followUpPrompt = "Follow-up gzipped prompt payload. ".repeat(7000);
      await setup.sendPrompt({
        threadId: firstSent.threadId,
        prompt: followUpPrompt,
      });
      await flushApiTasksForTest();

      expect(runner.dispatches).toHaveLength(2);
      const secondDispatch = runner.dispatches[1];
      if (!secondDispatch) {
        throw new Error("Expected follow-up gzip direct dispatch");
      }
      const secondExecution = secondDispatch.envelope.executionContext;
      setup.tracker.track(
        setup.actor,
        secondExecution.runId,
        secondExecution.sandboxToken,
      );
      expect(secondDispatch.encoding).toBe("gzip");
      expect(secondExecution.isFirstRun).toBeFalsy();
      expect(secondExecution.prompt).toContain(followUpPrompt);
      expect(cancellationStates[1]).toMatchObject({
        runId: secondExecution.runId,
        state: "present",
        mode: null,
      });

      const secondRun = await setup.readRunOutcome(
        firstSent.threadId,
        secondExecution.runId,
      );
      expect(secondRun.status).toBe("running");
    },
  );

  it(
    "runners-direct-dispatch-025 delivers gzipped follow-up with isFirstRun false after a failed predecessor",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const runner = await setup.registry.registerRunner({
        heartbeatGeneration: 5,
      });

      const firstSent = await setup.sendPrompt({
        prompt: "Initial prompt that will fail",
      });
      await flushApiTasksForTest();

      const firstDispatch = setup.registry.latestAccepted(0);
      const firstExecution = firstDispatch.envelope.executionContext;
      const firstTracked = setup.tracker.track(
        setup.actor,
        firstExecution.runId,
        firstExecution.sandboxToken,
      );
      expect(firstExecution.isFirstRun).toBeTruthy();

      await accept(
        webhooksAgentCompleteApi.complete({
          headers: { authorization: `Bearer ${firstExecution.sandboxToken}` },
          body: {
            runId: firstExecution.runId,
            exitCode: 1,
            error: "Predecessor failed",
          },
        }),
        [200],
      );
      firstTracked.done = true;
      await flushApiTasksForTest();

      const retryPrompt = "Retry large gzipped prompt after failure. ".repeat(
        6000,
      );
      await setup.sendPrompt({
        threadId: firstSent.threadId,
        prompt: retryPrompt,
      });
      await flushApiTasksForTest();

      expect(runner.dispatches).toHaveLength(2);
      const retryDispatch = runner.dispatches[1];
      if (!retryDispatch) {
        throw new Error("Expected gzip retry dispatch");
      }
      const retryExecution = retryDispatch.envelope.executionContext;
      setup.tracker.track(
        setup.actor,
        retryExecution.runId,
        retryExecution.sandboxToken,
      );
      expect(retryDispatch.encoding).toBe("gzip");
      expect(retryExecution.isFirstRun).toBeFalsy();
      expect(retryExecution.prompt).toContain(retryPrompt);

      const retryRun = await setup.readRunOutcome(
        firstSent.threadId,
        retryExecution.runId,
      );
      expect(retryRun.status).toBe("running");
    },
  );

  it(
    "runners-direct-dispatch-026 stops failover and releases slot when a folded-owner Run is cancelled before refusal",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const visitedRunners: string[] = [];
      let cancelFirstAttempt = true;

      const handleCandidate = async (
        dispatch: CapturedDispatch,
      ): Promise<Response> => {
        visitedRunners.push(dispatch.runnerId);
        if (cancelFirstAttempt) {
          cancelFirstAttempt = false;
          signIn(setup.actor);
          await accept(
            runsCancelApi.cancel({
              headers: SESSION_HEADERS,
              params: { id: dispatch.envelope.executionContext.runId },
            }),
            [200],
          );
          return rejectedResponse(dispatch);
        }
        return acceptedResponse(dispatch);
      };

      await Promise.all([
        setup.registry.registerRunner({
          heartbeatGeneration: 2,
          reply: handleCandidate,
        }),
        setup.registry.registerRunner({
          heartbeatGeneration: 3,
          reply: handleCandidate,
        }),
      ]);

      const firstSent = await setup.sendPrompt({
        prompt: "Cancel before primary refusal",
      });
      await flushApiTasksForTest();

      expect(visitedRunners).toHaveLength(1);
      const [cancelledRunId] = await setup.readThreadPromptRunIds(
        firstSent.threadId,
      );
      if (!cancelledRunId) {
        throw new Error("Expected cancelled Run ID");
      }
      const [cancelledRun, queueAfterCancel] = await Promise.all([
        setup.readRunOutcome(firstSent.threadId, cancelledRunId),
        setup.readQueue(),
      ]);
      expect(cancelledRun.status).toBe("cancelled");
      expect(queueAfterCancel.concurrency.active).toBe(0);

      await setup.sendPrompt({
        threadId: firstSent.threadId,
        prompt: "Follow-up after cancelled folded Run",
      });
      await flushApiTasksForTest();

      const followUpDispatch = setup.registry.latestAccepted(0);
      const followUpExecution = followUpDispatch.envelope.executionContext;
      setup.tracker.track(
        setup.actor,
        followUpExecution.runId,
        followUpExecution.sandboxToken,
      );
      expect(followUpExecution.runId).not.toBe(cancelledRunId);
      expect(followUpExecution.isFirstRun).toBeFalsy();

      const followUpRun = await setup.readRunOutcome(
        firstSent.threadId,
        followUpExecution.runId,
      );
      expect(followUpRun.status).toBe("running");
    },
  );

  it(
    "runners-direct-dispatch-027 gzips 24 KiB dispatches while leaving small payloads uncompressed",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const setup = await setupDispatchWorkspace();
      const runner = await setup.registry.registerRunner({
        heartbeatGeneration: 6,
      });

      const smallSent = await setup.sendPrompt({
        prompt: "Small uncompressed prompt",
      });
      await flushApiTasksForTest();

      expect(runner.dispatches).toHaveLength(1);
      const smallDispatch = runner.dispatches[0];
      if (!smallDispatch) {
        throw new Error("Expected small direct dispatch");
      }
      const smallExecution = smallDispatch.envelope.executionContext;
      const smallTracked = setup.tracker.track(
        setup.actor,
        smallExecution.runId,
        smallExecution.sandboxToken,
      );
      expect(Buffer.byteLength(smallDispatch.bytes, "utf8")).toBeLessThan(
        16 * 1024,
      );
      expect(smallDispatch.encoding).toBeNull();

      await accept(
        webhooksAgentCompleteApi.complete({
          headers: { authorization: `Bearer ${smallExecution.sandboxToken}` },
          body: { runId: smallExecution.runId, exitCode: 0 },
        }),
        [200],
      );
      smallTracked.done = true;
      await flushApiTasksForTest();

      const midSizePrompt = "Mid-size gzipped prompt payload. ".repeat(750);
      await setup.sendPrompt({
        threadId: smallSent.threadId,
        prompt: midSizePrompt,
      });
      await flushApiTasksForTest();

      expect(runner.dispatches).toHaveLength(2);
      const midDispatch = runner.dispatches[1];
      if (!midDispatch) {
        throw new Error("Expected 24 KiB gzipped direct dispatch");
      }
      const midExecution = midDispatch.envelope.executionContext;
      setup.tracker.track(
        setup.actor,
        midExecution.runId,
        midExecution.sandboxToken,
      );
      const midUncompressedBytes = Buffer.byteLength(midDispatch.bytes, "utf8");
      expect(midUncompressedBytes).toBeGreaterThanOrEqual(16 * 1024);
      expect(midUncompressedBytes).toBeLessThan(40 * 1024);
      expect(midDispatch.encoding).toBe("gzip");
      expect(midDispatch.rawBytes.byteLength).toBeLessThan(
        midUncompressedBytes,
      );
      expect(midExecution.prompt).toContain(midSizePrompt);

      const midRun = await setup.readRunOutcome(
        smallSent.threadId,
        midExecution.runId,
      );
      expect(midRun.status).toBe("running");
    },
  );
});
