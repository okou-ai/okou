import { chatEventsContract } from "@okouai/api-contracts/contracts/chat-event-send";
import { personalModelProvidersMainContract } from "@okouai/api-contracts/contracts/personal-model-providers";
import { runsCancelContract } from "@okouai/api-contracts/contracts/run-routes";
import { runnerDispatchEnvelopeSchema } from "@okouai/api-contracts/contracts/runner-dispatch";
import {
  runnersHeartbeatContract,
  type ExecutionContext,
} from "@okouai/api-contracts/contracts/runners";
import {
  webhookClerkContract,
  webhookCompleteContract,
} from "@okouai/api-contracts/contracts/webhooks";
import { userPreferencesContract } from "@okouai/api-contracts/contracts/user-preferences";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { HttpResponse, http } from "msw";
import { randomUUID } from "node:crypto";
import { gunzipSync } from "node:zlib";
import { onTestFinished } from "vitest";
import { array, looseObject, string, type infer as zInfer } from "zod";
import {
  apiTestS3PresignedUrl,
  useAxiomTelemetryHttp,
} from "../../../../__tests__/mocks";

import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { env, mockOptionalEnv, optionalEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
import { server } from "../../../../mocks/server";
import { settleIncludingAbort } from "../../../utils";
import { chatEventsRoutes } from "../../chat-events";
import { meModelProvidersUpsertRoutes } from "../../me-model-providers-upsert";
import { runnersRoutes } from "../../runners";
import { runsCancelRoutes } from "../../runs-cancel";
import { userPreferencesRoutes } from "../../user-preferences";
import { webhooksAgentCompleteRoutes } from "../../webhooks-agent-complete";
import { webhooksClerkRoutes } from "../../webhooks-clerk";
import { createBddApi, type ApiTestUser } from "./api-bdd";
import { mockClaudeCodeTokenEndpoint } from "./api-bdd-auth-device";
import { createChatCallbacksApi } from "./api-bdd-chat-callbacks";
import { createRunsApi } from "./api-bdd-runs";
import { mockClerkUsers } from "./clerk-users";
import { updateFeatureSwitchesForUser } from "./feature-switches";
import { createRouteMocks } from "./route-test";

export function createRunCompletionFixture(context: TestContext) {
  type DispatchEnvelope = zInfer<typeof runnerDispatchEnvelopeSchema>;

  type RunnerHeartbeatBody = zInfer<
    (typeof runnersHeartbeatContract.heartbeat)["body"]
  >;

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

  const chatEventsApi = setupApp({
    context,
    routes: chatEventsRoutes,
  })(chatEventsContract);

  const runnersHeartbeatApi = setupApp({
    context,
    routes: runnersRoutes,
  })(runnersHeartbeatContract);

  const runsCancelApi = setupApp({
    context,
    routes: runsCancelRoutes,
  })(runsCancelContract);

  const webhooksAgentCompleteApi = setupApp({
    context,
    routes: webhooksAgentCompleteRoutes,
  })(webhookCompleteContract);

  const userPreferencesApi = setupApp({
    context,
    routes: userPreferencesRoutes,
  })(userPreferencesContract);

  async function setDebugSwitch(actor: ApiTestUser, enabled: boolean) {
    if (!actor.orgId) {
      throw new Error("Expected a workspace actor");
    }
    await updateFeatureSwitchesForUser(
      context,
      { userId: actor.userId, orgId: actor.orgId, orgRole: actor.orgRole },
      { [FeatureSwitchKey.OkouDebug]: enabled },
    );
  }

  async function enableDebugRun(actor: ApiTestUser) {
    await setDebugSwitch(actor, true);
    await accept(
      userPreferencesApi.update({
        headers: SESSION_HEADERS,
        body: { debugRunDuration: "5min" },
      }),
      [200],
    );
  }

  const runContextRecords = array(
    looseObject({ runId: string(), recordType: string().optional() }),
  );

  function captureRunContextIngest({
    rejectCompletion = false,
  }: { readonly rejectCompletion?: boolean } = {}) {
    const previousToken = optionalEnv("AXIOM_TOKEN_TELEMETRY");
    const token = "xaat-bdd-telemetry";
    onTestFinished(() => {
      mockOptionalEnv("AXIOM_TOKEN_TELEMETRY", previousToken);
    });
    mockOptionalEnv("AXIOM_TOKEN_TELEMETRY", token);
    const datasetName = `vm0-run-context-${env("AXIOM_DATASET_SUFFIX")}`;
    useAxiomTelemetryHttp(datasetName);
    const records: zInfer<typeof runContextRecords> = [];
    server.use(
      http.post(
        "https://api.axiom.co/v1/datasets/:dataset/ingest",
        async ({ params, request }) => {
          const bytes = Buffer.from(await request.arrayBuffer());
          const body =
            request.headers.get("content-encoding") === "gzip"
              ? gunzipSync(bytes).toString("utf8")
              : bytes.toString("utf8");
          const events: unknown = request.headers
            .get("content-type")
            ?.includes("ndjson")
            ? body.split("\n").map((line): unknown => {
                return JSON.parse(line);
              })
            : JSON.parse(body);
          if (params.dataset === datasetName) {
            const batch = runContextRecords.parse(events);
            records.push(...batch);
            if (
              rejectCompletion &&
              batch.some((record) => {
                return record.recordType === "run-completion";
              })
            ) {
              return HttpResponse.json(
                { message: "Axiom rejected the completion snapshot" },
                { status: 400 },
              );
            }
          }
          return HttpResponse.json({
            ingested: Array.isArray(events) ? events.length : 1,
            failed: 0,
            processedBytes: bytes.byteLength,
          });
        },
      ),
    );
    return {
      token,
      context(runId: string) {
        return records.filter((record) => {
          return record.runId === runId && record.recordType === "run-dispatch";
        });
      },
      completions(runId: string) {
        return records.filter((record) => {
          return (
            record.runId === runId && record.recordType === "run-completion"
          );
        });
      },
    };
  }

  function officialRunnerHeaders() {
    return {
      authorization: `Bearer vm0_official_${env("OFFICIAL_RUNNER_SECRET")}`,
    };
  }

  function sandboxHeaders(token: string) {
    return { authorization: `Bearer ${token}` };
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
        lastName: "Completion",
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
    readonly runnerHostname: string;
    readonly group: string;
    readonly snapshotGeneration?: number;
    readonly maxConcurrent?: number;
  }): RunnerHeartbeatBody {
    return {
      runnerId: args.runnerId,
      runnerHostname: args.runnerHostname,
      group: args.group,
      snapshotGeneration: args.snapshotGeneration ?? 1,
      snapshotSequence: 1,
      totalVcpu: 16,
      totalMemoryMb: 32_768,
      maxConcurrent: args.maxConcurrent ?? 4,
      allocatedVcpu: 0,
      allocatedMemoryMb: 0,
      runningCount: 0,
      admittableProfiles: [DEFAULT_PROFILE],
      heldSandboxStates: [],
      heldHomeStates: [],
      activeReuseProducers: [],
      mode: "running",
      ingressServiceActive: true,
    };
  }

  function createRunTracker() {
    const tracked: TrackedRun[] = [];

    onTestFinished(async () => {
      initRuntimeMocks();
      context.mocks.s3.getSignedUrl.mockImplementation(
        (_client: unknown, command: unknown) => {
          return Promise.resolve(apiTestS3PresignedUrl(command));
        },
      );
      context.mocks.ably.publish.mockResolvedValue(undefined);
      const errors: unknown[] = [];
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
                  headers: sandboxHeaders(entry.sandboxToken),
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
      if (errors.length === 1) {
        throw errors[0];
      }
      if (errors.length > 1) {
        throw new AggregateError(errors, "Run completion test cleanup failed");
      }
    });

    return {
      track(
        actor: ApiTestUser,
        runId: string,
        sandboxToken: string,
      ): TrackedRun {
        const entry: TrackedRun = { actor, runId, sandboxToken, done: false };
        tracked.push(entry);
        return entry;
      },
    };
  }

  function createDirectRunnerHarness(group: string) {
    const acceptedByRunId = new Map<string, ExecutionContext>();
    const acceptedOrder: string[] = [];

    async function register(): Promise<{
      readonly runnerId: string;
      readonly hostname: string;
      readonly heartbeatGeneration: number;
    }> {
      const runnerId = randomUUID();
      const heartbeatGeneration = 1;
      const hostname = `runner-${runnerId}.okou.app`;
      const expectedAuth = officialRunnerHeaders().authorization;

      server.use(
        http.post(
          `https://${hostname}/runners/${runnerId}/control/runs/:runId/dispatch`,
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
            const envelope: DispatchEnvelope =
              runnerDispatchEnvelopeSchema.parse(JSON.parse(bytes));
            if (
              envelope.runnerId !== runnerId ||
              envelope.heartbeatGeneration !== heartbeatGeneration ||
              envelope.executionContext.runId !== params.runId
            ) {
              throw new Error("Unexpected direct Runner dispatch identity");
            }
            acceptedByRunId.set(
              envelope.executionContext.runId,
              envelope.executionContext,
            );
            acceptedOrder.push(envelope.executionContext.runId);
            return HttpResponse.json({
              runnerId,
              heartbeatGeneration,
              runId: envelope.executionContext.runId,
              disposition: "accepted",
            });
          },
        ),
      );

      await accept(
        runnersHeartbeatApi.heartbeat({
          headers: officialRunnerHeaders(),
          body: heartbeatPayload({
            runnerId,
            runnerHostname: hostname,
            group,
            snapshotGeneration: heartbeatGeneration,
          }),
        }),
        [200],
      );

      return { runnerId, hostname, heartbeatGeneration };
    }

    function nextAccepted(afterIndex: number): ExecutionContext {
      const runId = acceptedOrder[afterIndex];
      if (!runId) {
        throw new Error("Expected a direct Runner dispatch to be accepted");
      }
      const execution = acceptedByRunId.get(runId);
      if (!execution) {
        throw new Error(`Missing captured execution context for run ${runId}`);
      }
      return execution;
    }

    return {
      register,
      acceptedCount: () => {
        return acceptedOrder.length;
      },
      nextAccepted,
    };
  }

  async function provisionOrg(actor: ApiTestUser): Promise<void> {
    if (!actor.orgId) {
      throw new Error("Expected a workspace actor");
    }
    mockOptionalEnv("CLERK_WEBHOOK_SIGNING_SECRET", "whsec_bdd_clerk");
    context.mocks.clerk.organizations.getOrganization.mockResolvedValue({
      id: actor.orgId,
      createdBy: actor.userId,
      maxAllowedMemberships: 3,
    });
    context.mocks.clerk.verifyWebhook.mockResolvedValueOnce({
      type: "organization.created",
      data: { id: actor.orgId, created_by: actor.userId, created_at: now() },
    });
    await accept(
      webhooksClerkApi.post({ body: "{}", extraHeaders: {} }),
      [200],
    );
  }

  async function addPersonalClaudeProvider(actor: ApiTestUser): Promise<void> {
    signIn(actor);
    await accept(
      personalModelProvidersApi.upsert({
        headers: SESSION_HEADERS,
        body: {
          type: "claude-code-oauth-token",
          secret: `claude-token-${randomUUID()}`,
        },
      }),
      [201],
    );
  }

  async function setupNativeRunMember() {
    const tracker = createRunTracker();
    const actor = bdd.user();
    const group = `vm0/bdd-${randomUUID().slice(0, 8)}`;

    initRuntimeMocks();
    mockOptionalEnv("RUNNER_DEFAULT_GROUP", group);
    mockClaudeCodeTokenEndpoint();
    signIn(actor);

    const runner = createDirectRunnerHarness(group);

    const [registeredRunner] = await Promise.all([
      runner.register(),
      provisionOrg(actor),
      addPersonalClaudeProvider(actor),
    ]);

    async function launchChatRun(args: {
      readonly prompt: string;
      readonly threadId?: string;
      readonly model?: string | null;
    }) {
      const beforeCount = runner.acceptedCount();
      const clientEventId = randomUUID();
      signIn(actor);
      const sent = await accept(
        chatEventsApi.send({
          headers: SESSION_HEADERS,
          body: {
            prompt: args.prompt,
            hasTextContent: true,
            clientEventId,
            ...(args.threadId === undefined ? {} : { threadId: args.threadId }),
            ...(args.model === undefined ? {} : { model: args.model }),
            userMessage: {
              version: 1,
              parts: [{ type: "text", text: args.prompt }],
            },
          },
        }),
        [201],
      );
      const execution = runner.nextAccepted(beforeCount);
      const trackedEntry = tracker.track(
        actor,
        execution.runId,
        execution.sandboxToken,
      );
      return {
        threadId: sent.body.threadId,
        runId: execution.runId,
        execution,
        trackedEntry,
      };
    }

    async function readRunOutcome(threadId: string, runId: string) {
      return await runs.readThreadRunOutcome(actor, threadId, runId);
    }

    async function cancelRun(runId: string) {
      signIn(actor);
      const response = await accept(
        runsCancelApi.cancel({
          headers: SESSION_HEADERS,
          params: { id: runId },
        }),
        [200],
      );
      return response.body;
    }

    return {
      actor,
      group,
      registeredRunner,
      launchChatRun,
      readRunOutcome,
      cancelRun,
    };
  }

  return {
    SESSION_HEADERS,
    CLAUDE_MODEL,
    bdd,
    runnersHeartbeatApi,
    runsCancelApi,
    webhooksAgentCompleteApi,
    captureRunContextIngest,
    userPreferencesApi,
    setDebugSwitch,
    enableDebugRun,
    officialRunnerHeaders,
    sandboxHeaders,
    signIn,
    initRuntimeMocks,
    heartbeatPayload,
    provisionOrg,
    setupNativeRunMember,
  };
}
