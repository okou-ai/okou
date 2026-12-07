import { randomUUID } from "node:crypto";
import { androidPushRegistrationsContract } from "@okouai/api-contracts/contracts/android-push-registrations";
import { voiceIoPolishSegmentsContract } from "@okouai/api-contracts/contracts/voice-io-polish";
import { http, HttpResponse } from "msw";
import { describe, expect, it, onTestFinished } from "vitest";
import { stubTestVercelRuntimeToken } from "../../../__tests__/env-stub";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { flushWaitUntilForTest } from "../../context/wait-until";
import { createDeferredPromise } from "../../utils";
import { androidPushRegistrationsRoutes } from "../android-push-registrations";
import { voiceIoPolishRoutes } from "../voice-io-polish";
import { createBddApi } from "./helpers/api-bdd";
import { createChatFilesBddApi } from "./helpers/api-bdd-chat-files";
import { createRunsApi } from "./helpers/api-bdd-runs";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { ClerkTransportTestError } from "./helpers/clerk-transport-error";
import {
  GOOGLE_IMPERSONATION_URL,
  GOOGLE_STS_URL,
  GOOGLE_VOICE_PROVIDER,
  VERTEX_VOICE_URL,
  vertexVoiceResponse,
} from "./helpers/google-voice";
import { publicRunOwner } from "./helpers/public-run-owner";

const context = testContext();
const bdd = createBddApi(context);
const chat = createChatFilesBddApi(context);
const runs = createRunsApi(context);
const callbacks = createWebhookCallbackApi(context);
const pushRoutes = setupApp({
  context,
  routes: androidPushRegistrationsRoutes,
})(androidPushRegistrationsContract);
const voicePolish = setupApp({ context, routes: voiceIoPolishRoutes })(
  voiceIoPolishSegmentsContract,
);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });

interface FcmMessageRequest {
  readonly authorization: string | null;
  readonly body: {
    readonly message: {
      readonly token: string;
      readonly data: { readonly okou: string };
      readonly android: { readonly priority: string; readonly ttl: string };
    };
  };
}

interface FcmMockResponse {
  readonly status: number;
  readonly body?: unknown;
  readonly pause?: boolean;
}

function authenticateAndroidSession(
  userId: string,
  orgId: string,
  options: {
    sessionId?: string;
    status?: "active" | "revoked";
    member?: boolean;
  } = {},
) {
  const sessionId = options.sessionId ?? `sess_${userId}`;
  context.mocks.clerk.authenticateRequest.mockResolvedValue({
    isAuthenticated: true,
    toAuth: () => {
      return { userId, orgId, orgRole: "org:admin", sessionId };
    },
  });
  context.mocks.clerk.sessions.getSession.mockResolvedValue({
    id: sessionId,
    userId,
    status: options.status ?? "active",
    expireAt: now() + 86_400_000,
  });
  context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
    {
      data: options.member === false ? [] : [{ publicUserData: { userId } }],
    },
  );
  return sessionId;
}

async function registerAndroidDevice(
  actor: { readonly userId: string; readonly orgId: string },
  options: {
    installationId?: string;
    revision?: number;
    fcmToken?: string;
    applicationId?: "ai.okou.android" | "ai.okou.android.debug";
    sessionId?: string;
  } = {},
) {
  authenticateAndroidSession(actor.userId, actor.orgId, {
    sessionId: options.sessionId,
  });
  const binding = {
    installationId: options.installationId ?? randomUUID(),
    revision: options.revision ?? 1,
    fcmToken: options.fcmToken ?? `fcm-token-${randomUUID()}`,
    applicationId: options.applicationId ?? ("ai.okou.android" as const),
  };
  await accept(pushRoutes.register({ headers, body: binding }), [204]);
  return binding;
}

function setupGoogleFcmMocks(options: { includeLlm?: boolean } = {}) {
  const project = "android-fcm-test";
  const llmAccount = `llm-dev@${project}.iam.gserviceaccount.com`;
  const fcmAccount = `fcm-dev@${project}.iam.gserviceaccount.com`;
  mockOptionalEnv("GCP_LLM_PROJECT_ID", project);
  mockOptionalEnv("GCP_LLM_WORKLOAD_IDENTITY_PROVIDER", GOOGLE_VOICE_PROVIDER);
  mockOptionalEnv(
    "GCP_LLM_SERVICE_ACCOUNT_EMAIL",
    options.includeLlm ? llmAccount : undefined,
  );
  mockOptionalEnv("GCP_FCM_SERVICE_ACCOUNT_EMAIL", fcmAccount);
  mockOptionalEnv("VAPID_PUBLIC_KEY", undefined);
  mockOptionalEnv("VAPID_PRIVATE_KEY", undefined);
  stubTestVercelRuntimeToken("synthetic-vercel-oidc-token");
  onTestFinished(() => {
    stubTestVercelRuntimeToken(undefined);
  });

  const stsScopes: (string | null)[] = [];
  const impersonations: {
    readonly url: string;
    readonly authorization: string | null;
    readonly body: unknown;
  }[] = [];
  const vertexAuthHeaders: (string | null)[] = [];
  const fcmRequests: FcmMessageRequest[] = [];
  const tokenResponses = new Map<string, FcmMockResponse[]>();
  const pendingReplies: (() => void)[] = [];
  const arrivalResolvers = new Map<string, () => void>();

  onTestFinished(() => {
    for (const release of pendingReplies.splice(0)) {
      release();
    }
  });

  server.use(
    http.post(GOOGLE_STS_URL, async ({ request }) => {
      const form = new URLSearchParams(await request.text());
      stsScopes.push(form.get("scope"));
      return HttpResponse.json({
        access_token: "synthetic-sts-token",
        token_type: "Bearer",
        issued_token_type: "urn:ietf:params:oauth:token-type:access_token",
        expires_in: 3600,
      });
    }),
    http.post(GOOGLE_IMPERSONATION_URL, async ({ request }) => {
      const body = (await request.json()) as {
        readonly scope?: readonly string[];
      };
      impersonations.push({
        url: request.url,
        authorization: request.headers.get("authorization"),
        body,
      });
      const isFcm = request.url.includes(fcmAccount);
      return HttpResponse.json({
        accessToken: isFcm ? "synthetic-fcm-token" : "synthetic-llm-token",
        expireTime: new Date(now() + 3_599_000).toISOString(),
      });
    }),
    http.post(VERTEX_VOICE_URL, ({ request }) => {
      vertexAuthHeaders.push(request.headers.get("authorization"));
      return vertexVoiceResponse("Synthetic polished text.");
    }),
    http.post(
      `https://fcm.googleapis.com/v1/projects/${project}/messages:send`,
      async ({ request }) => {
        const body = (await request.json()) as FcmMessageRequest["body"];
        fcmRequests.push({
          authorization: request.headers.get("authorization"),
          body,
        });
        const queue = tokenResponses.get(body.message.token);
        const next = queue?.shift() ?? { status: 200, body: { name: "msg/1" } };
        const onArrived = arrivalResolvers.get(body.message.token);
        if (onArrived) {
          arrivalResolvers.delete(body.message.token);
          onArrived();
        }
        if (next.pause) {
          const deferred = createDeferredPromise<void>(context.signal);
          pendingReplies.push(() => {
            deferred.resolve();
          });
          await deferred.promise;
        }
        return HttpResponse.json(next.body ?? {}, { status: next.status });
      },
    ),
  );

  return {
    project,
    llmAccount,
    fcmAccount,
    stsScopes,
    impersonations,
    vertexAuthHeaders,
    fcmRequests,
    enqueueResponse(token: string, response: FcmMockResponse) {
      const existing = tokenResponses.get(token) ?? [];
      existing.push(response);
      tokenResponses.set(token, existing);
    },
    waitForToken(token: string): Promise<void> {
      const deferred = createDeferredPromise<void>(context.signal);
      arrivalResolvers.set(token, () => {
        deferred.resolve();
      });
      return deferred.promise;
    },
    releasePaused() {
      const release = pendingReplies.shift();
      if (!release) {
        throw new Error("No paused FCM request");
      }
      release();
    },
  };
}

async function setupActor() {
  bdd.acceptStorageWrites();
  runs.acceptStorageDownloads();
  runs.acceptTelemetryIngest();
  context.mocks.ably.publish.mockResolvedValue(undefined);
  await runs.configureRunnerGroup();

  const user = bdd.user();
  if (!user.orgId) {
    throw new Error("Expected a Chat member with an organization");
  }
  const actor = { ...user, orgId: user.orgId };
  const owner = publicRunOwner(context, actor, {
    continueAcceptedOperations: true,
  });
  await owner.run(async () => {
    await runs.grantProEntitlement(actor);
    await runs.ensurePersonalSubscriptionModel(actor);
  });

  async function launchRun(prompt: string, threadId?: string) {
    const sent = await owner.run(() => {
      return chat.sendAndLaunch(actor, { prompt, threadId });
    });
    const execution = await owner.run(async () => {
      const input = await runs.executionInput(sent.runId);
      owner.rememberExecution(sent.runId, input.sandboxToken);
      return input;
    });
    return {
      runId: sent.runId,
      threadId: sent.threadId,
      execution,
      webhookHeaders: { authorization: `Bearer ${execution.sandboxToken}` },
    };
  }

  async function completeRun(
    run: Awaited<ReturnType<typeof launchRun>>,
    outcome: { readonly exitCode: 0 } | { readonly exitCode: 1; error: string },
  ) {
    await owner.run(async () => {
      await callbacks.requestAgentComplete(
        outcome.exitCode === 0
          ? {
              runId: run.runId,
              exitCode: 0,
              completion: {
                cliAgentType: run.execution.cliAgentType ?? "claude-code",
                cliAgentSessionId: run.execution.piSessionId ?? run.threadId,
                cliAgentSessionHistoryDisposition: "native_only",
              },
            }
          : {
              runId: run.runId,
              exitCode: 1,
              error: outcome.error,
            },
        run.webhookHeaders,
        [200],
      );
      await flushWaitUntilForTest();
    });
  }

  return { actor, launchRun, completeRun };
}

describe("Android FCM background push delivery", () => {
  it(
    "android-push-delivery-001 exchanges isolated WIF tokens for FCM and LLM and delivers completed/failed data messages even when Web is foregrounded",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fcm = setupGoogleFcmMocks({ includeLlm: true });
      const { actor, launchRun, completeRun } = await setupActor();
      const device = await registerAndroidDevice(actor, {
        fcmToken: "android-fcm-token-primary",
      });

      // Simulate active Web presence; native Android push must not be suppressed.
      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [{ clientId: actor.userId }],
      });

      // Exercise LLM WIF path twice to confirm separate caching from FCM.
      authenticateAndroidSession(actor.userId, actor.orgId);
      await accept(
        voicePolish.post({ headers, body: { segments: ["First pass."] } }),
        [200],
      );
      await accept(
        voicePolish.post({ headers, body: { segments: ["Second pass."] } }),
        [200],
      );
      expect(fcm.vertexAuthHeaders).toStrictEqual([
        "Bearer synthetic-llm-token",
        "Bearer synthetic-llm-token",
      ]);

      const promptPrefix = "Summarize the Android rollout ".padEnd(59, "x");
      const first = await launchRun(`${promptPrefix}🚀`);
      authenticateAndroidSession(actor.userId, actor.orgId);
      await completeRun(first, { exitCode: 0 });

      const second = await launchRun("Run release check", first.threadId);
      authenticateAndroidSession(actor.userId, actor.orgId);
      await completeRun(second, { exitCode: 1, error: "Build step failed" });

      expect(fcm.stsScopes).toStrictEqual([
        "https://www.googleapis.com/auth/cloud-platform",
        "https://www.googleapis.com/auth/cloud-platform",
      ]);
      expect(fcm.impersonations).toStrictEqual([
        {
          url: `https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/${fcm.llmAccount}:generateAccessToken`,
          authorization: "Bearer synthetic-sts-token",
          body: {
            scope: ["https://www.googleapis.com/auth/cloud-platform"],
            lifetime: "3600s",
          },
        },
        {
          url: `https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/${fcm.fcmAccount}:generateAccessToken`,
          authorization: "Bearer synthetic-sts-token",
          body: {
            scope: ["https://www.googleapis.com/auth/firebase.messaging"],
            lifetime: "3600s",
          },
        },
      ]);
      expect(new Set(fcm.vertexAuthHeaders)).toStrictEqual(
        new Set(["Bearer synthetic-llm-token"]),
      );

      expect(fcm.fcmRequests).toHaveLength(2);
      const [completedReq, failedReq] = fcm.fcmRequests;
      expect(completedReq?.authorization).toBe("Bearer synthetic-fcm-token");
      expect(completedReq?.body.message.token).toBe(device.fcmToken);
      expect(completedReq?.body.message.android).toStrictEqual({
        priority: "HIGH",
        ttl: "3600s",
      });
      expect(
        JSON.parse(completedReq?.body.message.data.okou ?? "{}"),
      ).toMatchObject({
        version: 1,
        userId: actor.userId,
        workspaceId: actor.orgId,
        threadId: first.threadId,
        runId: first.runId,
        status: "completed",
        notificationId: `${first.runId}:completed`,
        title: promptPrefix,
        body: "Your task is complete",
      });

      expect(failedReq?.authorization).toBe("Bearer synthetic-fcm-token");
      expect(
        JSON.parse(failedReq?.body.message.data.okou ?? "{}"),
      ).toMatchObject({
        version: 1,
        userId: actor.userId,
        workspaceId: actor.orgId,
        threadId: second.threadId,
        runId: second.runId,
        status: "failed",
        notificationId: `${second.runId}:failed`,
        title: "Run release check",
        body: "Task failed: Oops, something went wrong. Please try again later.",
      });
      expect(context.mocks.webpush.sendNotification).not.toHaveBeenCalled();
    },
  );

  it(
    "android-push-delivery-002 gates muted threads, revoked sessions, removed org members, and in-flight sign-outs without disabling multi-workspace registrations",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fcm = setupGoogleFcmMocks();
      const { actor, launchRun, completeRun } = await setupActor();
      const activeSessionId = `sess_active_${actor.userId}`;
      const revokedSessionId = `sess_revoked_${actor.userId}`;
      const signingOutSessionId = `sess_signing_out_${actor.userId}`;
      const device = await registerAndroidDevice(actor, {
        fcmToken: "android-fcm-token-active-session",
        sessionId: activeSessionId,
      });
      await registerAndroidDevice(actor, {
        fcmToken: "android-fcm-token-revoked-session",
        sessionId: revokedSessionId,
      });
      const signingOutDevice = await registerAndroidDevice(actor, {
        fcmToken: "android-fcm-token-signing-out",
        sessionId: signingOutSessionId,
      });

      let pauseSigningOutLookup = false;
      const signingOutLookupStarted = createDeferredPromise<void>(
        context.signal,
      );
      const releaseSigningOutLookup = createDeferredPromise<void>(
        context.signal,
      );
      onTestFinished(() => {
        if (!releaseSigningOutLookup.settled()) {
          releaseSigningOutLookup.resolve();
        }
      });

      const configureSessionLookup = (member: boolean) => {
        context.mocks.clerk.sessions.getSession.mockImplementation(
          async (sessionId: unknown) => {
            const id = typeof sessionId === "string" ? sessionId : "";
            if (pauseSigningOutLookup && id === signingOutSessionId) {
              if (!signingOutLookupStarted.settled()) {
                signingOutLookupStarted.resolve();
              }
              await releaseSigningOutLookup.promise;
            }
            return {
              id,
              userId: actor.userId,
              status: id === revokedSessionId ? "revoked" : "active",
              expireAt: now() + 86_400_000,
            };
          },
        );
        context.mocks.clerk.organizations.getOrganizationMembershipList.mockResolvedValue(
          {
            data: member ? [{ publicUserData: { userId: actor.userId } }] : [],
          },
        );
      };

      // Muted thread must not dispatch FCM.
      const mutedRun = await launchRun("Muted thread prompt");
      await chat.requestSetThreadMuted(actor, mutedRun.threadId, true, [204]);
      configureSessionLookup(true);
      await completeRun(mutedRun, { exitCode: 0 });
      expect(fcm.fcmRequests).toHaveLength(0);

      // Missing workspace membership skips send without disabling the device for other workspaces.
      const removedMemberRun = await launchRun("Removed workspace prompt");
      configureSessionLookup(false);
      await completeRun(removedMemberRun, { exitCode: 0 });
      expect(fcm.fcmRequests).toHaveLength(0);

      // Active membership delivers only to the active session, skipping revoked sessions
      // and bindings disabled while Clerk session validation is in flight.
      const activeRun = await launchRun("Active workspace prompt");
      pauseSigningOutLookup = true;
      configureSessionLookup(true);
      const completeActive = callbacks.requestAgentComplete(
        {
          runId: activeRun.runId,
          exitCode: 0,
          completion: {
            cliAgentType: activeRun.execution.cliAgentType ?? "claude-code",
            cliAgentSessionId:
              activeRun.execution.piSessionId ?? activeRun.threadId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        activeRun.webhookHeaders,
        [200],
      );
      await completeActive;
      await signingOutLookupStarted.promise;
      context.mocks.clerk.authenticateRequest.mockResolvedValue({
        isAuthenticated: true,
        toAuth: () => {
          return {
            userId: actor.userId,
            orgId: actor.orgId,
            orgRole: "org:admin",
            sessionId: signingOutSessionId,
          };
        },
      });
      await accept(
        pushRoutes.unregister({
          headers,
          body: {
            installationId: signingOutDevice.installationId,
            revision: 2,
          },
        }),
        [204],
      );
      releaseSigningOutLookup.resolve();
      await flushWaitUntilForTest();
      expect(fcm.fcmRequests).toHaveLength(1);
      expect(fcm.fcmRequests[0]?.body.message.token).toBe(device.fcmToken);
    },
  );

  it(
    "android-push-delivery-003 disables only the matching revision on permanent FCM invalid-token errors and preserves registrations on transient or non-token errors",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fcm = setupGoogleFcmMocks();
      const { actor, launchRun, completeRun } = await setupActor();
      const deviceA = await registerAndroidDevice(actor, {
        fcmToken: "token-a-rev-1",
      });
      const deviceB = await registerAndroidDevice(actor, {
        fcmToken: "token-b-rev-1",
      });
      const deviceC = await registerAndroidDevice(actor, {
        fcmToken: "token-c-rev-1",
      });
      const deviceD = await registerAndroidDevice(actor, {
        fcmToken: "token-d-rev-1",
      });

      // Run 1:
      // - Device A receives paused 404 UNREGISTERED while client re-registers rev 2.
      // - Device B receives 400 INVALID_ARGUMENT targeting message.token -> disabled.
      // - Device C receives 429 QUOTA_EXCEEDED -> preserved.
      // - Device D receives 404 NOT_FOUND without UNREGISTERED -> preserved.
      fcm.enqueueResponse(deviceA.fcmToken, {
        status: 404,
        pause: true,
        body: {
          error: {
            code: 404,
            status: "NOT_FOUND",
            message: "Requested entity was not found.",
            details: [
              {
                "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError",
                errorCode: "UNREGISTERED",
              },
            ],
          },
        },
      });
      fcm.enqueueResponse(deviceB.fcmToken, {
        status: 400,
        body: {
          error: {
            code: 400,
            status: "INVALID_ARGUMENT",
            message: "Invalid registration token",
            details: [
              {
                "@type": "type.googleapis.com/google.rpc.BadRequest",
                fieldViolations: [
                  {
                    field: "message.token",
                    description: "Invalid registration token",
                  },
                ],
              },
            ],
          },
        },
      });
      fcm.enqueueResponse(deviceC.fcmToken, {
        status: 429,
        body: {
          error: {
            code: 429,
            status: "RESOURCE_EXHAUSTED",
            details: [{ errorCode: "QUOTA_EXCEEDED" }],
          },
        },
      });
      fcm.enqueueResponse(deviceD.fcmToken, {
        status: 404,
        body: {
          error: {
            code: 404,
            status: "NOT_FOUND",
            message: "Project not found.",
          },
        },
      });

      const first = await launchRun("Run 1 error classification");
      const tokenAArrived = fcm.waitForToken(deviceA.fcmToken);
      authenticateAndroidSession(actor.userId, actor.orgId);
      const completeFirst = callbacks.requestAgentComplete(
        {
          runId: first.runId,
          exitCode: 0,
          completion: {
            cliAgentType: first.execution.cliAgentType ?? "claude-code",
            cliAgentSessionId: first.execution.piSessionId ?? first.threadId,
            cliAgentSessionHistoryDisposition: "native_only",
          },
        },
        first.webhookHeaders,
        [200],
      );
      await tokenAArrived;
      const tokenARev2 = "token-a-rev-2";
      await registerAndroidDevice(actor, {
        installationId: deviceA.installationId,
        revision: 2,
        fcmToken: tokenARev2,
      });
      fcm.releasePaused();
      await completeFirst;
      await flushWaitUntilForTest();

      // Run 2:
      // - Device A rev 2 is still enabled and now gets 404 UNREGISTERED -> disabled.
      // - Device B is skipped (disabled in Run 1).
      // - Device C gets 503 UNAVAILABLE -> preserved.
      // - Device D gets non-token 400 INVALID_ARGUMENT -> preserved.
      fcm.enqueueResponse(tokenARev2, {
        status: 404,
        body: {
          error: {
            code: 404,
            status: "NOT_FOUND",
            details: [{ errorCode: "UNREGISTERED" }],
          },
        },
      });
      fcm.enqueueResponse(deviceC.fcmToken, {
        status: 503,
        body: { error: { code: 503, status: "UNAVAILABLE" } },
      });
      fcm.enqueueResponse(deviceD.fcmToken, {
        status: 400,
        body: {
          error: {
            code: 400,
            status: "INVALID_ARGUMENT",
            message: "Payload exceeds maximum size",
          },
        },
      });

      fcm.fcmRequests.length = 0;
      const second = await launchRun("Run 2 post-error check");
      authenticateAndroidSession(actor.userId, actor.orgId);
      await completeRun(second, { exitCode: 0 });
      expect(
        fcm.fcmRequests
          .map((request) => {
            return request.body.message.token;
          })
          .sort(),
      ).toStrictEqual([tokenARev2, deviceC.fcmToken, deviceD.fcmToken].sort());

      // Run 3: Only Device C and Device D remain enabled.
      fcm.fcmRequests.length = 0;
      const third = await launchRun("Run 3 survivors");
      authenticateAndroidSession(actor.userId, actor.orgId);
      await completeRun(third, { exitCode: 0 });
      expect(
        fcm.fcmRequests
          .map((request) => {
            return request.body.message.token;
          })
          .sort(),
      ).toStrictEqual([deviceC.fcmToken, deviceD.fcmToken].sort());
    },
  );

  it(
    "android-push-delivery-004 skips Android FCM delivery without disabling the device when Clerk session verification is unavailable",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
        options?.signal?.throwIfAborted();
        return Promise.resolve();
      });
      const fcm = setupGoogleFcmMocks();
      const { actor, launchRun, completeRun } = await setupActor();
      const device = await registerAndroidDevice(actor, {
        fcmToken: "android-fcm-clerk-outage-token",
      });

      const duringOutage = await launchRun("Run during Clerk outage");
      context.mocks.clerk.sessions.getSession.mockReset();
      context.mocks.clerk.sessions.getSession.mockRejectedValue(
        new ClerkTransportTestError(502, []),
      );
      await completeRun(duringOutage, { exitCode: 0 });
      expect(fcm.fcmRequests).toHaveLength(0);
      expect(context.mocks.clerk.sessions.getSession).toHaveBeenCalledTimes(3);

      const afterRecovery = await launchRun("Run after Clerk recovery");
      authenticateAndroidSession(actor.userId, actor.orgId);
      await completeRun(afterRecovery, { exitCode: 0 });
      expect(fcm.fcmRequests).toHaveLength(1);
      expect(fcm.fcmRequests[0]?.body.message.token).toBe(device.fcmToken);
    },
  );
});
