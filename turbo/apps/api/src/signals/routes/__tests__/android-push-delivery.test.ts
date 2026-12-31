import { randomUUID } from "node:crypto";
import { androidPushRegistrationsContract } from "@okouai/api-contracts/contracts/android-push-registrations";
import { http, type HttpHandler, HttpResponse } from "msw";
import { beforeEach, describe, expect, it, onTestFinished } from "vitest";
import {
  captureCompletionPushes,
  workerHost,
} from "../../../__tests__/worker-host";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import {
  TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
  TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE,
} from "../../../__tests__/test-timeouts";
import { mockOptionalEnv } from "../../../lib/env";
import { mockNow, now } from "../../../lib/time";
import { server } from "../../../mocks/server";
import { createDeferredPromise } from "../../utils";
import { androidPushRegistrationsRoutes } from "../android-push-registrations";
import { createWebhookCallbackApi } from "./helpers/api-bdd-webhooks";
import { captureNotificationSummaries } from "./helpers/openrouter";
import { createWebPushProvider } from "./helpers/web-push";
import {
  createChatEventsFixture,
  type EntitledChatActor,
} from "./helpers/chat-events-fixture";
import { ClerkTransportTestError } from "./helpers/clerk-transport-error";
import { createApnsFixture, registerIosPush } from "./helpers/ios-push";
import { publicRunOwner } from "./helpers/public-run-owner";

const GOOGLE_IMPERSONATION_URL =
  /^https:\/\/iamcredentials\.googleapis\.com\/v1\/projects\/-\/serviceAccounts\/[^/]+:generateAccessToken$/u;
const GOOGLE_FCM_PROVIDER =
  "projects/123456789/locations/global/workloadIdentityPools/api-workers/providers/mtls";

const context = testContext();
const fixture = createChatEventsFixture(context);
const { chat } = fixture;
const pushRoutes = setupApp({
  context,
  routes: androidPushRegistrationsRoutes,
})(androidPushRegistrationsContract);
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

function setupGoogleFcmMocks(apnsProvider?: HttpHandler) {
  const project = "android-fcm-test";
  // The stored access token is keyed by service account.
  const fcmAccount = `fcm-${randomUUID().slice(0, 8)}@${project}.iam.gserviceaccount.com`;
  mockOptionalEnv("GCP_LLM_PROJECT_ID", project);
  mockOptionalEnv("GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER", GOOGLE_FCM_PROVIDER);
  mockOptionalEnv("GCP_FCM_SERVICE_ACCOUNT_EMAIL", fcmAccount);
  mockOptionalEnv("VAPID_PUBLIC_KEY", undefined);
  mockOptionalEnv("VAPID_PRIVATE_KEY", undefined);
  const certificateChain = ["Y2VydC1sZWFm", "Y2VydC1yb290"];
  mockOptionalEnv(
    "GCP_MTLS_CERTIFICATE_CHAIN",
    JSON.stringify(certificateChain),
  );

  const stsRequests: unknown[] = [];
  const impersonations: {
    readonly url: string;
    readonly authorization: string | null;
    readonly body: unknown;
  }[] = [];
  const fcmRequests: FcmMessageRequest[] = [];
  const tokenResponses = new Map<string, FcmMockResponse[]>();
  const pendingReplies: (() => void)[] = [];
  const arrivalResolvers = new Map<string, (signal: AbortSignal) => void>();

  onTestFinished(() => {
    for (const release of pendingReplies.splice(0)) {
      release();
    }
  });

  const host = workerHost({
    apnsProvider,
    gcpMtls: {
      async fetch(url, init) {
        expect(url).toBe("https://sts.mtls.googleapis.com/v1/token");
        stsRequests.push(await new Request(url, init).json());
        return HttpResponse.json({
          access_token: "synthetic-sts-token",
          token_type: "Bearer",
          issued_token_type: "urn:ietf:params:oauth:token-type:access_token",
          expires_in: 3600,
        });
      },
    },
  });

  server.use(
    http.post(GOOGLE_IMPERSONATION_URL, async ({ request }) => {
      const body = (await request.json()) as {
        readonly scope?: readonly string[];
      };
      impersonations.push({
        url: request.url,
        authorization: request.headers.get("authorization"),
        body,
      });
      return HttpResponse.json({
        accessToken: "synthetic-fcm-token",
        expireTime: new Date(now() + 3_599_000).toISOString(),
      });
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
          onArrived(request.signal);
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
    host,
    project,
    certificateChain,
    fcmAccount,
    stsRequests,
    impersonations,
    fcmRequests,
    enqueueResponse(token: string, response: FcmMockResponse) {
      const existing = tokenResponses.get(token) ?? [];
      existing.push(response);
      tokenResponses.set(token, existing);
    },
    waitForToken(token: string): Promise<AbortSignal> {
      const deferred = createDeferredPromise<AbortSignal>(context.signal);
      arrivalResolvers.set(token, deferred.resolve);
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

function setupActor(
  { actor: user }: EntitledChatActor,
  host: ReturnType<typeof workerHost>,
) {
  if (!user.orgId) {
    throw new Error("Expected a Chat member with an organization");
  }
  const actor = { ...user, orgId: user.orgId };
  const owner = publicRunOwner(context, actor, {
    continueAcceptedOperations: true,
  });

  async function launchRun(prompt: string, threadId?: string) {
    const sent = await owner.run(() => {
      return chat.sendAndLaunch(actor, { prompt, threadId });
    });
    const execution = await owner.run(() => {
      return owner.executionInput(sent.runId);
    });
    return {
      runId: sent.runId,
      threadId: sent.threadId,
      webhookHeaders: { authorization: `Bearer ${execution.sandboxToken}` },
    };
  }

  const trace = captureCompletionPushes();
  function deliver() {
    return host.tail([trace]);
  }

  async function requestCompletion(
    run: Awaited<ReturnType<typeof launchRun>>,
    outcome:
      | { readonly exitCode: 0; readonly lastEventSequence?: number }
      | { readonly exitCode: 1; error: string },
  ) {
    const response = await host.request("/api/webhooks/run/complete", {
      method: "POST",
      headers: { ...run.webhookHeaders, "content-type": "application/json" },
      body: JSON.stringify({
        runId: run.runId,
        ...outcome,
        ...(outcome.exitCode === 0 ? { completion: {} } : {}),
      }),
    });
    expect(response.status).toBe(200);
    return response;
  }

  async function completeRun(
    run: Awaited<ReturnType<typeof launchRun>>,
    outcome: { readonly exitCode: 0 } | { readonly exitCode: 1; error: string },
  ) {
    await owner.run(async () => {
      const response = await requestCompletion(run, outcome);
      await response.text();
      if (outcome.exitCode === 0) {
        await deliver();
      }
    });
  }

  return { actor, launchRun, completeRun, requestCompletion, deliver };
}

describe("Android FCM push delivery", () => {
  let member: EntitledChatActor;
  beforeEach(async () => {
    context.mocks.ably.publish.mockResolvedValue(undefined);
    member = await fixture.entitledChatActor();
  });

  it(
    "android-push-delivery-001 delivers a completed notification with Worker mTLS after the completion response, even with Web in the foreground",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fcm = setupGoogleFcmMocks();
      const { actor, launchRun, requestCompletion, deliver } = setupActor(
        member,
        fcm.host,
      );
      authenticateAndroidSession(actor.userId, actor.orgId);
      const registration = await fcm.host.request(
        "/api/android-push-registrations",
        {
          method: "POST",
          headers: { ...headers, "content-type": "application/json" },
          body: JSON.stringify({
            installationId: randomUUID(),
            revision: 1,
            fcmToken: "android-fcm-token-primary",
            applicationId: "ai.okou.android",
          }),
        },
      );
      expect(registration.status).toBe(204);
      await registration.text();

      // Simulate active Web presence; native Android push must not be suppressed.
      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [{ clientId: actor.userId }],
      });

      const promptPrefix = "Summarize the Android rollout ".padEnd(59, "x");
      const first = await launchRun(`${promptPrefix}🚀`);
      authenticateAndroidSession(actor.userId, actor.orgId);
      const response = await requestCompletion(first, { exitCode: 0 });

      expect(fcm.fcmRequests).toHaveLength(0);
      await expect(response.json()).resolves.toMatchObject({
        success: true,
        status: "completed",
      });
      await Promise.all([deliver(), deliver()]);
      expect(fcm.fcmRequests).toHaveLength(1);
      expect(fcm.stsRequests).toStrictEqual([
        {
          grant_type: "urn:ietf:params:oauth:grant-type:token-exchange",
          audience: `//iam.googleapis.com/${GOOGLE_FCM_PROVIDER}`,
          scope: "https://www.googleapis.com/auth/cloud-platform",
          requested_token_type: "urn:ietf:params:oauth:token-type:access_token",
          subject_token_type: "urn:ietf:params:oauth:token-type:mtls",
          subject_token: JSON.stringify(fcm.certificateChain),
        },
      ]);
      expect(fcm.impersonations).toStrictEqual([
        {
          url: `https://iamcredentials.googleapis.com/v1/projects/-/serviceAccounts/${fcm.fcmAccount}:generateAccessToken`,
          authorization: "Bearer synthetic-sts-token",
          body: {
            scope: ["https://www.googleapis.com/auth/firebase.messaging"],
            lifetime: "3600s",
          },
        },
      ]);
      const [completedReq] = fcm.fcmRequests;
      expect(completedReq?.authorization).toBe("Bearer synthetic-fcm-token");
      expect(completedReq?.body.message.token).toBe(
        "android-fcm-token-primary",
      );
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
    },
  );

  it("skips an installation unregistered during FCM authorization", async () => {
    const fcm = setupGoogleFcmMocks();
    const { actor, launchRun, requestCompletion, deliver } = setupActor(
      member,
      fcm.host,
    );
    const device = await registerAndroidDevice(actor);
    const run = await launchRun("Sign out while preparing delivery");
    await requestCompletion(run, { exitCode: 0 });

    const requested = createDeferredPromise<void>(context.signal);
    const resume = createDeferredPromise<void>(context.signal);
    server.use(
      http.post(GOOGLE_IMPERSONATION_URL, async () => {
        requested.resolve();
        await resume.promise;
        // Let the normal token handler return a valid credential.
      }),
    );
    const delivery = deliver();
    await requested.promise;
    authenticateAndroidSession(actor.userId, actor.orgId);
    await accept(
      pushRoutes.unregister({
        headers,
        body: {
          installationId: device.installationId,
          revision: device.revision + 1,
        },
      }),
      [204],
    );
    resume.resolve();
    await delivery;
    expect(fcm.impersonations).toHaveLength(1);
    expect(fcm.fcmRequests).toHaveLength(0);
  });

  it("includes the first Android and iOS registrations added during the summary with Web in the foreground", async () => {
    const apns = createApnsFixture(context);
    const fcm = setupGoogleFcmMocks(apns.handler);
    const { actor, launchRun, requestCompletion, deliver } = setupActor(
      member,
      fcm.host,
    );
    const web = await createWebPushProvider(context);
    const browser = await web.subscribe(actor);
    context.mocks.ably.presenceGet.mockResolvedValue({
      items: [{ clientId: actor.userId }],
    });
    const started = createDeferredPromise<void>(context.signal);
    const resume = createDeferredPromise<void>(context.signal);
    const summaries = captureNotificationSummaries(() => {
      started.resolve();
      return resume.promise;
    });
    const run = await launchRun("Prepare a report");
    await createWebhookCallbackApi(context).requestAgentEvents(
      {
        runId: run.runId,
        events: [
          {
            type: "assistant",
            sequenceNumber: 0,
            message: { content: [{ type: "text", text: "Report" }] },
          },
        ],
      },
      run.webhookHeaders,
      [200],
    );
    await requestCompletion(run, { exitCode: 0, lastEventSequence: 0 });

    const delivery = deliver();
    await started.promise;
    const android = await registerAndroidDevice(actor);
    const ios = await registerIosPush(context, actor);
    resume.resolve();
    await delivery;
    await deliver();
    expect(summaries).toHaveLength(1);
    expect(browser.readPushUrls()).toStrictEqual([]);
    expect(fcm.fcmRequests).toMatchObject([
      { body: { message: { token: android.fcmToken } } },
    ]);
    expect(
      JSON.parse(fcm.fcmRequests[0]?.body.message.data.okou ?? "{}"),
    ).toMatchObject({ runId: run.runId, body: "Original report ready" });
    expect(apns.requests).toMatchObject([
      {
        path: `/3/device/${ios.deviceToken}`,
        payload: {
          aps: { alert: { body: "Original report ready" } },
          okou: { runId: run.runId },
        },
      },
    ]);
  });

  it("skips only the device whose session expires during the membership check", async () => {
    const fcm = setupGoogleFcmMocks();
    const { actor, launchRun, requestCompletion, deliver } = setupActor(
      member,
      fcm.host,
    );
    const expiring = `sess_expiring_${actor.userId}`;
    await registerAndroidDevice(actor, { sessionId: expiring });
    const current = await registerAndroidDevice(actor);
    const run = await launchRun("Notify active devices");
    await requestCompletion(run, { exitCode: 0 });

    mockNow(now());
    context.mocks.clerk.sessions.getSession.mockImplementation((id) => {
      return Promise.resolve({
        id,
        userId: actor.userId,
        status: "active",
        expireAt: now() + (id === expiring ? 1000 : 86_400_000),
      });
    });
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
      () => {
        mockNow(now() + 1000);
        return Promise.resolve({
          data: [{ publicUserData: { userId: actor.userId } }],
        });
      },
    );
    await deliver();
    expect(fcm.fcmRequests).toMatchObject([
      { body: { message: { token: current.fcmToken } } },
    ]);
  });

  it("sends only a cleared iOS badge when the thread is muted during the membership check", async () => {
    const apns = createApnsFixture(context);
    const fcm = setupGoogleFcmMocks(apns.handler);
    const { actor, launchRun, requestCompletion, deliver } = setupActor(
      member,
      fcm.host,
    );
    const web = await createWebPushProvider(context);
    const browser = await web.subscribe(actor);
    await registerAndroidDevice(actor);
    await registerIosPush(context, actor);
    const run = await launchRun("Mute while verifying access");
    authenticateAndroidSession(actor.userId, actor.orgId);
    await requestCompletion(run, { exitCode: 0 });

    const checking = createDeferredPromise<void>(context.signal);
    const resume = createDeferredPromise<void>(context.signal);
    context.mocks.clerk.organizations.getOrganizationMembershipList.mockImplementation(
      async () => {
        if (!checking.settled()) {
          checking.resolve();
        }
        await resume.promise;
        return { data: [{ publicUserData: { userId: actor.userId } }] };
      },
    );
    const delivery = deliver();
    await checking.promise;
    await chat.requestSetThreadMuted(actor, run.threadId, true, [204]);
    resume.resolve();
    await delivery;
    expect({
      android: fcm.fcmRequests.length,
      ios: apns.requests.map((request) => {
        return request.payload;
      }),
      web: browser.readPushUrls().length,
    }).toStrictEqual({ android: 0, ios: [{ aps: { badge: 0 } }], web: 0 });
  });

  it(
    "android-push-delivery-002 gates muted threads, revoked sessions, removed org members, and in-flight sign-outs without disabling multi-workspace registrations",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fcm = setupGoogleFcmMocks();
      const { actor, launchRun, completeRun, requestCompletion, deliver } =
        setupActor(member, fcm.host);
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
      configureSessionLookup(true);
      await requestCompletion(mutedRun, { exitCode: 0 });
      await chat.requestSetThreadMuted(actor, mutedRun.threadId, true, [204]);
      await deliver();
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
      await requestCompletion(activeRun, { exitCode: 0 });
      const activePush = deliver();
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
      await activePush;
      expect(fcm.fcmRequests).toHaveLength(1);
      expect(fcm.fcmRequests[0]?.body.message.token).toBe(device.fcmToken);
    },
  );

  it(
    "android-push-delivery-003 disables only the matching revision on permanent FCM invalid-token errors and preserves registrations on transient or non-token errors",
    { timeout: TEST_WITH_TRIPLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      const fcm = setupGoogleFcmMocks();
      const { actor, launchRun, completeRun, requestCompletion, deliver } =
        setupActor(member, fcm.host);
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
      const deviceE = await registerAndroidDevice(actor, {
        fcmToken: "token-e-rev-1",
      });

      // Run 1:
      // - Device A receives paused 404 UNREGISTERED while client re-registers rev 2.
      // - Device B receives 400 INVALID_ARGUMENT targeting message.token -> disabled.
      // - Device C receives 429 QUOTA_EXCEEDED -> preserved.
      // - Device D receives 404 NOT_FOUND without UNREGISTERED -> preserved.
      // - Device E has a package error that mentions the token -> preserved.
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
      fcm.enqueueResponse(deviceE.fcmToken, {
        status: 400,
        body: {
          error: {
            code: 400,
            status: "INVALID_ARGUMENT",
            message: "Invalid package name for this registration token",
            details: [
              {
                "@type": "type.googleapis.com/google.rpc.BadRequest",
                fieldViolations: [
                  { field: "message.android.restricted_package_name" },
                ],
              },
            ],
          },
        },
      });

      const first = await launchRun("Run 1 error classification");
      const tokenAArrived = fcm.waitForToken(deviceA.fcmToken);
      authenticateAndroidSession(actor.userId, actor.orgId);
      const response = await requestCompletion(first, { exitCode: 0 });
      await expect(response.json()).resolves.toMatchObject({
        success: true,
        status: "completed",
      });
      const firstPush = deliver();
      const delivery = await tokenAArrived;
      expect(delivery.aborted).toBeFalsy();
      const tokenARev2 = "token-a-rev-2";
      await registerAndroidDevice(actor, {
        installationId: deviceA.installationId,
        revision: 2,
        fcmToken: tokenARev2,
      });
      fcm.releasePaused();
      await firstPush;

      // Run 2:
      // - Device A rev 2 is still enabled and now gets 404 UNREGISTERED -> disabled.
      // - Device B is skipped (disabled in Run 1).
      // - Device C gets 503 UNAVAILABLE -> preserved.
      // - Device D gets non-token 400 INVALID_ARGUMENT -> preserved.
      // - Device E gets Firebase's invalid-token response without a field violation -> disabled.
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
            details: [
              {
                "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError",
                errorCode: "INVALID_ARGUMENT",
              },
            ],
          },
        },
      });
      fcm.enqueueResponse(deviceE.fcmToken, {
        status: 400,
        body: {
          error: {
            code: 400,
            status: "INVALID_ARGUMENT",
            message:
              "The registration token is not a valid FCM registration token",
            details: [
              {
                "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError",
                errorCode: "INVALID_ARGUMENT",
              },
            ],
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
      ).toStrictEqual(
        [
          tokenARev2,
          deviceC.fcmToken,
          deviceD.fcmToken,
          deviceE.fcmToken,
        ].sort(),
      );

      // Run 3: Only Device C and Device D remain enabled.
      fcm.fcmRequests.length = 0;
      const third = await launchRun("Run 3 survivors");
      authenticateAndroidSession(actor.userId, actor.orgId);
      await completeRun(third, { exitCode: 0 });
      // Device errors must not invalidate the cached service-account token.
      expect(fcm.stsRequests).toHaveLength(1);
      expect(fcm.impersonations).toHaveLength(1);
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
    "android-push-delivery-004 skips delivery during a Clerk outage and delivers the next failed Run after recovery",
    { timeout: TEST_WITH_DOUBLE_RUN_LEGACY_TIMEOUT_DO_NOT_INCREASE },
    async () => {
      context.mocks.signalTimers.delay.mockImplementation((_ms, options) => {
        options?.signal?.throwIfAborted();
        return Promise.resolve();
      });
      const fcm = setupGoogleFcmMocks();
      const { actor, launchRun, completeRun } = setupActor(member, fcm.host);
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

      context.mocks.ably.presenceGet.mockResolvedValue({
        items: [{ clientId: actor.userId }],
      });
      const afterRecovery = await launchRun(
        "Run release check",
        duringOutage.threadId,
      );
      authenticateAndroidSession(actor.userId, actor.orgId);
      await completeRun(afterRecovery, {
        exitCode: 1,
        error: "Build step failed",
      });
      expect(fcm.fcmRequests).toHaveLength(1);
      const [failedReq] = fcm.fcmRequests;
      expect(failedReq?.body.message.token).toBe(device.fcmToken);
      expect(failedReq?.authorization).toBe("Bearer synthetic-fcm-token");
      expect(
        JSON.parse(failedReq?.body.message.data.okou ?? "{}"),
      ).toMatchObject({
        version: 1,
        userId: actor.userId,
        workspaceId: actor.orgId,
        threadId: afterRecovery.threadId,
        runId: afterRecovery.runId,
        status: "failed",
        notificationId: `${afterRecovery.runId}:failed`,
        title: "Run release check",
        body: "Task failed: Oops, something went wrong. Please try again later.",
      });
    },
  );
});
